package app.commonplace.engine

import android.content.Context
import com.google.ai.edge.litertlm.Backend as LiteBackend
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.google.ai.edge.litertlm.Channel
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ResponseCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.Session
import com.google.ai.edge.litertlm.SessionConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import uniffi.commonplace_ffi.CpException
import uniffi.commonplace_ffi.ForeignLlm
import uniffi.commonplace_ffi.GenStatsRecord
import uniffi.commonplace_ffi.TokenSink
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * LiteRT-LM for Gemma packs. The file name picks the accelerator: a file compiled for the Tensor NPU
 * (`_Google_Tensor_`) runs on the NPU, a `-gpu` file on the GPU, any other file on LiteRT's CPU backend.
 * [initialize] throws when the accelerator is unavailable; the caller then uses llama.cpp.
 * The Rust orchestrator calls [generate] on its own worker thread and blocks on it.
 * LiteRT-LM has no GBNF; for JSON calls the orchestrator parses the output tolerantly.
 */
@OptIn(ExperimentalApi::class)
class LiteRtBackend(private val context: Context, private val modelPath: String, private val speculative: Boolean) : ForeignLlm {
    private var engine: Engine? = null
    private val lock = Any() // one generate at a time; close() waits for it so the engine never closes under a conversation
    @Volatile private var running: Conversation? = null
    @Volatile private var runningSession: Session? = null
    /** A cancelled generate may end with any error. It is a stop, not a failure. */
    @Volatile private var cancelRequested = false

    /** A session whose prompt start runs through the NPU while the Rust core searches ([prepare]). */
    private class Prepared(val system: String, val prefix: String, val thread: Thread) {
        @Volatile var session: Session? = null
        @Volatile var error: Throwable? = null
        @Volatile var prefillMs = 0.0
    }
    @Volatile private var prepared: Prepared? = null

    private data class PrefixKey(val system: String, val temperature: Float, val topP: Float)
    private val cacheLock = Any()
    private val sessionPrefixes = LinkedHashMap<PrefixKey, Session>()
    private val conversationPrefixes = LinkedHashMap<PrefixKey, Conversation>()
    @Volatile private var sessionCloneSupported = true
    @Volatile private var convCloneSupported = true

    // Gemma's chat template around the system and user text, rendered by LiteRT itself in [initialize].
    private var systemStart = ""
    private var systemEnd = ""
    private var userStart = ""
    private var userEnd = ""
    private val name = File(modelPath).name
    private val backendName = when {
        name.contains("_Google_Tensor_") -> "npu"
        name.contains("-gpu") -> "gpu"
        else -> "cpu"
    }

    private fun speculativeConfig() = SpeculativeDecodingConfig(
        mode = if (speculative && backendName == "npu") SpeculativeDecodingMode.ON else SpeculativeDecodingMode.OFF,
    )

    private fun samplerConfig(temperature: Float, topP: Float) = SamplerConfig(
        topK = 40,
        topP = topP.toDouble(),
        temperature = temperature.toDouble().coerceAtLeast(0.01),
    )

    fun initialize() {
        if (engine != null) return
        // Process-wide flag, read when the engine is created. The benchmark gives the real token counts.
        ExperimentalFlags.enableBenchmark = true
        val backend = when (backendName) {
            "npu" -> LiteBackend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
            "gpu" -> LiteBackend.GPU()
            else -> LiteBackend.CPU()
        }
        val e = Engine(
            EngineConfig(
                modelPath = modelPath,
                backend = backend,
                cacheDir = context.cacheDir.path,
                // The NPU files carry the draft model: decode 19 → 27–31 tok/s on a Pixel 10 (docs/BENCHMARKS.md).
                speculativeDecodingConfig = speculativeConfig(),
            ),
        )
        try {
            e.initialize()
        } catch (t: Throwable) {
            e.close()
            throw t
        }
        engine = e
        e.createConversation(ConversationConfig(systemInstruction = Contents.of(MARK))).use { c ->
            val preface = c.renderPrefaceIntoString()
            // The first message renders as the whole prompt: preface, user turn and the model turn's start.
            val user = c.renderMessageIntoString(Message.user(USER_MARK), emptyMap()).substringAfter(preface)
            systemStart = preface.substringBefore(MARK)
            systemEnd = preface.substringAfter(MARK)
            userStart = user.substringBefore(USER_MARK)
            userEnd = user.substringAfter(USER_MARK)
            Log.i(TAG, "template: ${listOf(systemStart, systemEnd, userStart, userEnd).joinToString(" | ") { it.replace("\n", "\\n") }}")
        }
    }

    override fun prepare(system: String, userPrefix: String, temperature: Float, topP: Float) {
        val e = engine ?: return
        if (backendName != "npu") return
        // This call has no error result, so an exception would panic in the core. Without it, generate only takes longer.
        try {
            discardPrepared()
            lateinit var p: Prepared
            val thread = Thread {
                val t = System.nanoTime()
                runCatching {
                    val (session, cached) = acquireSessionPrefix(e, system, temperature, topP)
                    p.session = session
                    val tail = userStart + userPrefix
                    session.runPrefill(listOf(InputData.Text(tail)))
                    p.prefillMs = (System.nanoTime() - t) / 1e6
                    Log.i(TAG, "prepare: prefilled ${tail.length} suffix chars (prefix cached=$cached) in ${p.prefillMs.toInt()} ms")
                }.onFailure {
                    p.error = it
                    p.prefillMs = (System.nanoTime() - t) / 1e6
                }
            }
            p = Prepared(system, userPrefix, thread)
            prepared = p
            thread.start()
        } catch (t: Throwable) {
            Log.w(TAG, "prepare failed", t)
        }
    }

    private fun acquireSessionPrefix(e: Engine, system: String, temperature: Float, topP: Float): Pair<Session, Boolean> {
        val key = PrefixKey(system, temperature, topP)
        if (sessionCloneSupported) {
            synchronized(cacheLock) {
                val base = sessionPrefixes[key]
                if (base != null && base.isAlive) {
                    val cloned = runCatching { base.clone() }.getOrElse { t ->
                        Log.w(TAG, "Session.clone failed; falling back to fresh prefill", t)
                        sessionCloneSupported = false
                        null
                    }
                    if (cloned != null) return cloned to true
                }
            }
        }
        val base = e.createSession(sessionConfig(temperature, topP))
        try {
            base.runPrefill(listOf(InputData.Text(systemStart + system.trim() + systemEnd)))
            if (sessionCloneSupported) {
                val work = runCatching { base.clone() }.getOrElse { t ->
                    Log.w(TAG, "Session.clone unsupported; disabling session prefix cache", t)
                    sessionCloneSupported = false
                    null
                }
                if (work != null) {
                    synchronized(cacheLock) {
                        putBounded(sessionPrefixes, key, base) { it.close() }
                    }
                    return work to false
                }
            }
            return base to false
        } catch (t: Throwable) {
            runCatching { base.close() }
            throw t
        }
    }

    private fun acquireConversation(e: Engine, system: String, temperature: Float, topP: Float, jsonOnly: Boolean): Conversation {
        val key = PrefixKey(system, temperature, topP)
        if (!jsonOnly && convCloneSupported) {
            synchronized(cacheLock) {
                val base = conversationPrefixes[key]
                if (base != null && base.isAlive) {
                    val cloned = runCatching { base.clone() }.getOrElse { t ->
                        Log.w(TAG, "Conversation.clone failed; falling back to fresh conversation", t)
                        convCloneSupported = false
                        null
                    }
                    if (cloned != null) return cloned
                }
            }
            val base = e.createConversation(conversationConfig(system, temperature, topP, prefillPrefaceOnInit = true))
            try {
                val work = runCatching { base.clone() }.getOrElse { t ->
                    Log.w(TAG, "Conversation.clone unsupported; disabling conversation prefix cache", t)
                    convCloneSupported = false
                    null
                }
                if (work != null) {
                    synchronized(cacheLock) {
                        putBounded(conversationPrefixes, key, base) { it.close() }
                    }
                    return work
                }
                return base
            } catch (t: Throwable) {
                runCatching { base.close() }
                throw t
            }
        }
        return e.createConversation(conversationConfig(system, temperature, topP, prefillPrefaceOnInit = false))
    }

    private fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, close: (V) -> Unit) {
        map.remove(key)?.let { runCatching { close(it) } }
        while (map.size >= MAX_CACHED_PREFIXES) {
            val oldest = map.entries.iterator().next()
            map.remove(oldest.key)
            runCatching { close(oldest.value) }
        }
        map[key] = value
    }

    private fun clearPrefixCaches() {
        synchronized(cacheLock) {
            sessionPrefixes.values.forEach { runCatching { it.close() } }
            sessionPrefixes.clear()
            conversationPrefixes.values.forEach { runCatching { it.close() } }
            conversationPrefixes.clear()
        }
    }

    private fun discardPrepared() {
        val p = prepared ?: return
        prepared = null
        p.thread.join()
        p.session?.close()
    }

    private fun sessionConfig(temperature: Float, topP: Float) = SessionConfig(
        samplerConfig = samplerConfig(temperature, topP),
        speculativeDecodingConfig = speculativeConfig(),
    )

    private fun conversationConfig(system: String, temperature: Float, topP: Float, prefillPrefaceOnInit: Boolean) = ConversationConfig(
        systemInstruction = Contents.of(system),
        samplerConfig = samplerConfig(temperature, topP),
        // Gemma 4 writes its reasoning as <|channel>thought … <channel|>; LiteRT moves it into Message.channels.
        channels = listOf(Channel("thought", "<|channel>thought", "<channel|>")),
        prefillPrefaceOnInit = prefillPrefaceOnInit,
        speculativeDecodingConfig = speculativeConfig(),
    )

    /** Stop the running generate. It may have closed its conversation in this moment, so a failure here means nothing. */
    fun cancelRunning() {
        cancelRequested = true
        runCatching { running?.cancelProcess() }
        runCatching { runningSession?.cancelProcess() }
    }

    fun close() {
        cancelRunning()
        synchronized(lock) {
            runCatching {
                discardPrepared()
                clearPrefixCaches()
                engine?.close()
            }.onFailure { Log.w(TAG, "close failed", it) }
            engine = null
        }
    }

    override fun id(): String = "$name (LiteRT-LM, $backendName${if (backendName == "npu" && speculative) ", speculative" else ""})"

    override fun generate(
        system: String,
        user: String,
        maxTokens: UInt,
        temperature: Float,
        topP: Float,
        jsonOnly: Boolean,
        thinkBudget: UInt?,
        sink: TokenSink,
    ): GenStatsRecord = synchronized(lock) {
        val e = engine ?: throw CpException.Failed("LiteRT-LM engine is not initialized")
        cancelRequested = false
        val p = prepared
        if (p != null) {
            prepared = null
            p.thread.join()
            val preparedSession = p.session
            if (preparedSession != null && p.error == null && thinkBudget == null && !jsonOnly && p.system == system && user.startsWith(p.prefix)) {
                return@synchronized resume(p, preparedSession, user.substring(p.prefix.length), maxTokens, sink)
            }
            p.error?.let { Log.w(TAG, "prepare failed", it) }
            preparedSession?.close()
        }
        val start = System.nanoTime()
        var first = 0L
        var tokens = 0u
        var error: Throwable? = null
        var bench: BenchmarkInfo? = null
        var thinking = false
        var sawVisible = false
        var emptyTail = 0
        var stoppedTail = false
        var truncated = false
        // Reasoning tokens do not count against the answer's limit, as with llama.cpp.
        val limit = maxTokens + (thinkBudget ?: 0u)
        val thinkCfg = thinkBudget?.let { ThinkingConfig(enableThinking = true, thinkingTokenBudget = it.toInt()) }
            ?: ThinkingConfig(enableThinking = false)
        val done = CountDownLatch(1)
        acquireConversation(e, system, temperature, topP, jsonOnly).use { conv ->
            running = conv
            try {
                conv.sendMessageAsync(
                    user,
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            tokens++
                            // The reasoning arrives in a channel; the engine reads it between <think> and </think>.
                            val thought = message.channels.values.joinToString("")
                            val text = message.toString()
                            if (thinkBudget == null && thought.isNotEmpty()) {
                                if (sawVisible) {
                                    // Gemma sometimes re-opens a hidden thought channel after the answer ends.
                                    stoppedTail = true
                                    Log.i(TAG, "conversation: stopped hidden thought tail after $tokens chunks")
                                    conv.cancelProcess()
                                }
                                return
                            }
                            val out = buildString {
                                if (thought.isNotEmpty()) {
                                    if (!thinking) append("<think>")
                                    thinking = true
                                    append(thought)
                                }
                                if (text.isNotEmpty()) {
                                    if (thinking) append("</think>")
                                    thinking = false
                                    append(text)
                                }
                            }
                            if (text.isNotBlank()) sawVisible = true
                            if (out.isEmpty()) {
                                if (sawVisible && ++emptyTail >= MAX_EMPTY_TAIL_CHUNKS) {
                                    stoppedTail = true
                                    Log.i(TAG, "conversation: stopped $emptyTail empty tail chunks after $tokens chunks")
                                    conv.cancelProcess()
                                    return
                                }
                            } else {
                                emptyTail = 0
                                if (first == 0L) first = System.nanoTime()
                            }
                            val more = out.isEmpty() || sink.onToken(out)
                            truncated = tokens >= limit
                            if (!more || truncated) conv.cancelProcess()
                        }

                        override fun onDone() = done.countDown()

                        override fun onError(throwable: Throwable) {
                            error = throwable
                            done.countDown()
                        }
                    },
                    thinkingConfig = thinkCfg,
                )
                done.await()
                bench = runCatching { conv.getBenchmarkInfo() }.getOrNull()
            } finally {
                running = null
            }
        }
        error?.let { if (!cancelRequested && !truncated && !stoppedTail && it !is java.util.concurrent.CancellationException) throw CpException.Failed(it.message ?: it.toString()) }
        val end = System.nanoTime()
        val firstAt = if (first == 0L) end else first
        GenStatsRecord(
            // Without the benchmark, estimate the prompt from characters and count one token per message.
            promptTokens = bench?.lastPrefillTokenCount?.toUInt() ?: ((system.length + user.length) / 4).toUInt(),
            genTokens = bench?.lastDecodeTokenCount?.toUInt() ?: tokens,
            prefillMs = (firstAt - start) / 1e6,
            decodeMs = (end - firstAt) / 1e6,
            truncated = truncated,
        )
    }

    /** The rest of the user turn on top of a [prepare]d session, then the answer. */
    private fun resume(p: Prepared, s: Session, rest: String, maxTokens: UInt, sink: TokenSink): GenStatsRecord = s.use { session ->
        val text = rest + userEnd
        val start = System.nanoTime()
        var first = 0L
        var tokens = 0u
        var error: Throwable? = null
        var sawVisible = false
        var inLeadingThought = false
        var emptyTail = 0
        var stoppedTail = false
        var truncated = false
        val pending = StringBuilder()
        val done = CountDownLatch(1)
        runningSession = session

        fun emit(chunk: String): Boolean {
            if (chunk.isEmpty()) return true
            if (chunk.isNotBlank()) sawVisible = true
            if (first == 0L) first = System.nanoTime()
            return sink.onToken(chunk)
        }

        try {
            session.generateContentStream(
                listOf(InputData.Text(text)),
                object : ResponseCallback {
                    override fun onNext(response: String) {
                        tokens++
                        if (response.isEmpty()) {
                            if (sawVisible && ++emptyTail >= MAX_EMPTY_TAIL_CHUNKS) {
                                stoppedTail = true
                                Log.i(TAG, "resume: stopped $emptyTail empty tail chunks after $tokens chunks")
                                session.cancelProcess()
                            }
                            return
                        }
                        emptyTail = 0
                        pending.append(response)
                        // Strip an initial thought block if the session API emits <|channel>thought … <channel|> before the answer.
                        if (!sawVisible) {
                            if (!inLeadingThought) {
                                val trimmedStart = pending.indexOfFirst { !it.isWhitespace() }
                                if (trimmedStart >= 0) {
                                    val restBuf = pending.substring(trimmedStart)
                                    if (restBuf.startsWith(THOUGHT_OPEN)) {
                                        pending.delete(0, trimmedStart + THOUGHT_OPEN.length)
                                        inLeadingThought = true
                                    } else if (THOUGHT_OPEN.startsWith(restBuf)) {
                                        return
                                    }
                                }
                            }
                            if (inLeadingThought) {
                                val closeAt = pending.indexOf(THOUGHT_CLOSE)
                                if (closeAt < 0) {
                                    if (tokens >= maxTokens) {
                                        truncated = true
                                        session.cancelProcess()
                                    }
                                    return
                                }
                                pending.delete(0, closeAt + THOUGHT_CLOSE.length)
                                inLeadingThought = false
                            }
                        }
                        val markerAt = findTailMarker(pending)
                        if (markerAt >= 0) {
                            val before = pending.substring(0, markerAt)
                            pending.clear()
                            emit(before)
                            stoppedTail = true
                            Log.i(TAG, "resume: stopped hidden tail marker after $tokens chunks")
                            session.cancelProcess()
                            return
                        }
                        val keep = tailPrefixLen(pending)
                        val flushLen = pending.length - keep
                        val more = if (flushLen > 0) {
                            val out = pending.substring(0, flushLen)
                            pending.delete(0, flushLen)
                            emit(out)
                        } else {
                            true
                        }
                        truncated = tokens >= maxTokens
                        if (!more || truncated) session.cancelProcess()
                    }

                    override fun onDone() {
                        if (!stoppedTail && !inLeadingThought && pending.isNotEmpty()) {
                            emit(pending.toString())
                            pending.clear()
                        }
                        done.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        error = throwable
                        done.countDown()
                    }
                },
            )
            done.await()
        } finally {
            runningSession = null
        }
        error?.let { if (!cancelRequested && !truncated && !stoppedTail && it !is java.util.concurrent.CancellationException) throw CpException.Failed(it.message ?: it.toString()) }
        val end = System.nanoTime()
        val firstAt = if (first == 0L) end else first
        Log.i(TAG, "resume: prepared prefill ${p.prefillMs.toInt()} ms, rest to first token ${((firstAt - start) / 1e6).toInt()} ms, $tokens chunks")
        GenStatsRecord(
            // The session API has no benchmark counter: estimate the prompt from characters, one token per chunk.
            promptTokens = ((p.system.length + p.prefix.length + rest.length) / 4).toUInt(),
            genTokens = tokens,
            prefillMs = (firstAt - start) / 1e6,
            decodeMs = (end - firstAt) / 1e6,
            truncated = truncated,
        )
    }

    private companion object {
        const val TAG = "LiteRtBackend"
        const val MARK = "@@COMMONPLACE@@"
        const val USER_MARK = "@@COMMONPLACE_USER@@"
        const val MAX_CACHED_PREFIXES = 2
        const val MAX_EMPTY_TAIL_CHUNKS = 8
        const val THOUGHT_OPEN = "<|channel>thought"
        const val THOUGHT_CLOSE = "<channel|>"
        val TAIL_MARKERS = listOf("<turn|>", "<|turn>", "<|channel>", "<end_of_turn>", "<eos>", "<think>")

        fun findTailMarker(buf: CharSequence): Int {
            var best = -1
            for (m in TAIL_MARKERS) {
                val i = buf.indexOf(m)
                if (i >= 0 && (best < 0 || i < best)) best = i
            }
            return best
        }

        /** Longest suffix of [buf] that could start a marker in [TAIL_MARKERS]. */
        fun tailPrefixLen(buf: CharSequence): Int {
            val max = minOf(buf.length, TAIL_MARKERS.maxOf { it.length } - 1)
            for (len in max downTo 1) {
                val start = buf.length - len
                for (m in TAIL_MARKERS) {
                    if (len < m.length && buf.regionMatches(start, m, 0, len)) return len
                }
            }
            return 0
        }
    }
}
