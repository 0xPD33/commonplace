package app.commonplace.engine

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Applies the bundled soft-prompt weight patch (`gemma4_soft64_v2.patch`) in place to Google's
 * official Nov 5 Gemma 4 E2B Tensor G5 `.litertlm` bundle. The patch writes only the 64 trained
 * Private Use Area rows of the CPU embedder and per-layer embedder tables; the NPU blob stays
 * untouched and the file size does not change.
 */
internal object SoftPromptPatch {
    private const val TAG = "SoftPromptPatch"
    private const val ASSET_NAME = "gemma4_soft64_v2.patch"
    private val MAGIC = "CPPATCH1".toByteArray(Charsets.US_ASCII)

    private class Chunk(val offset: Long, val data: ByteArray)

    /**
     * Ensures [modelPath] carries the soft64 v2 rows and returns the 64-token PUA prefix string.
     * Returns `null` without modifying [modelPath] when the file is a different bundle or on error.
     */
    fun ensureApplied(context: Context, modelPath: String): String? {
        val file = File(modelPath)
        if (!file.isFile) return null
        return try {
            val t0 = System.nanoTime()
            val (expectedSize, preSha, postSha, prompt, chunks) = readPatch(context, file.length()) ?: return null
            if (file.length() != expectedSize) return null
            val maxLen = chunks.maxOfOrNull { it.data.size } ?: return null
            val buf = ByteArray(maxLen)

            val currentSha = RandomAccessFile(file, "r").use { raf -> hashChunks(raf, chunks, buf) }
            if (currentSha.contentEquals(postSha)) {
                Log.i(TAG, "soft64 v2 already applied (${(System.nanoTime() - t0) / 1_000_000} ms)")
                return prompt
            }
            if (!currentSha.contentEquals(preSha)) {
                Log.w(TAG, "model regions match neither original nor patched Nov 5 bundle; using stock prompt")
                return null
            }

            val verifiedSha = RandomAccessFile(file, "rw").use { raf ->
                for (c in chunks) {
                    raf.seek(c.offset)
                    raf.write(c.data)
                }
                raf.fd.sync()
                hashChunks(raf, chunks, buf)
            }
            if (!verifiedSha.contentEquals(postSha)) {
                Log.e(TAG, "post-patch SHA mismatch; falling back to stock prompt")
                return null
            }
            Log.i(TAG, "applied soft64 v2 patch (${chunks.size} chunks in ${(System.nanoTime() - t0) / 1_000_000} ms)")
            prompt
        } catch (t: Throwable) {
            Log.w(TAG, "soft64 v2 patch skipped", t)
            null
        }
    }

    private data class PatchData(
        val expectedSize: Long,
        val preSha: ByteArray,
        val postSha: ByteArray,
        val prompt: String,
        val chunks: List<Chunk>,
    )

    private fun readPatch(context: Context, actualFileSize: Long): PatchData? {
        context.assets.open(ASSET_NAME).use { raw ->
            val inp = DataInputStream(BufferedInputStream(raw, 65536))
            val magic = ByteArray(MAGIC.size)
            inp.readFully(magic)
            if (!magic.contentEquals(MAGIC)) return null
            val expectedSize = inp.readLong()
            if (actualFileSize != expectedSize) return null
            val preSha = ByteArray(32).also { inp.readFully(it) }
            val postSha = ByteArray(32).also { inp.readFully(it) }
            val promptLen = inp.readInt()
            val promptBytes = ByteArray(promptLen).also { inp.readFully(it) }
            val prompt = String(promptBytes, Charsets.UTF_8)
            val numChunks = inp.readInt()
            val chunks = ArrayList<Chunk>(numChunks)
            for (i in 0 until numChunks) {
                val offset = inp.readLong()
                val len = inp.readInt()
                val data = ByteArray(len).also { inp.readFully(it) }
                chunks.add(Chunk(offset, data))
            }
            return PatchData(expectedSize, preSha, postSha, prompt, chunks)
        }
    }

    private fun hashChunks(raf: RandomAccessFile, chunks: List<Chunk>, buf: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (c in chunks) {
            raf.seek(c.offset)
            raf.readFully(buf, 0, c.data.size)
            md.update(buf, 0, c.data.size)
        }
        return md.digest()
    }
}
