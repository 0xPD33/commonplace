package app.commonplace.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TextButton
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.LocalLibrary
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import app.commonplace.CommonplaceApp
import app.commonplace.engine.Backend
import app.commonplace.engine.Conversations
import app.commonplace.engine.EngineState
import app.commonplace.engine.ModelState
import app.commonplace.engine.answers
import app.commonplace.engine.Prefs
import app.commonplace.engine.SHELF_BUNDLE
import app.commonplace.engine.availableBundles
import app.commonplace.engine.availablePacks
import app.commonplace.engine.loadCatalog
import app.commonplace.engine.suitsPhone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.commonplace_ffi.LibraryInfo
import uniffi.commonplace_ffi.ModelKind

private val EXAMPLES = listOf(
    "How does a refrigerator work?",
    "Compare the Nile and the Amazon",
    "How do vaccines work?",
    "When did the Berlin Wall fall and why?",
    "Population density of Malta",
    "26 miles in km",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AskScreen(
    onDetails: (OpenSource) -> Unit,
    onArticle: (String, UInt, UInt) -> Unit,
    onLibrary: () -> Unit,
    onSettings: () -> Unit,
    onHistory: () -> Unit,
    vm: AskViewModel = viewModel(),
    packs: LibraryViewModel = viewModel(),
    onMorePacks: () -> Unit = {},
) {
    val app = LocalContext.current.applicationContext as CommonplaceApp
    val holder = app.engine
    val engineState by holder.state.collectAsState()
    val library by holder.library.collectAsState()
    val model by holder.model.collectAsState()
    var showOffline by rememberSaveable { mutableStateOf(false) }
    var peek by remember { mutableStateOf<OpenSource?>(null) }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(packs.snackbar) { packs.snackbar?.let { snack.showSnackbar(it); packs.snackbar = null } }
    val catalog = remember { loadCatalog(app) }
    val picker = rememberLauncherForActivityResult(PickFromDownloads()) { packs.importUris(it, catalog) }
    // The bar leaves while the user scrolls down an answer and comes back on a scroll up.
    val scroll = TopAppBarDefaults.enterAlwaysScrollBehavior()
    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.toggleVoice() else vm.micDenied()
    }
    val context = LocalContext.current
    val onMic = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted || vm.listening) vm.toggleVoice() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }
    // A removed or switched-off document cannot be searched: drop the scope instead of answering from nothing.
    val scopeGone = vm.scope?.let { s -> library?.packs?.none { it.packId == s.packId && it.enabled } == true } == true
    LaunchedEffect(scopeGone) { if (scopeGone) vm.clearScope() }
    // The mic and the voice reading an answer must not outlive the screen, in the background or behind a source page.
    DisposableEffect(Unit) { onDispose { vm.stopVoice(); vm.stopSpeaking() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.stopVoice(); vm.stopSpeaking() }

    LaunchedEffect(vm.saveFailed) {
        if (vm.saveFailed) snack.showSnackbar("Could not save this conversation. The phone's storage may be full.")
    }

    val barShown = engineState is EngineState.Ready && library?.packs?.isNotEmpty() == true
    // A draft from another app: on a cold start it waits until the question box exists.
    LaunchedEffect(vm.draftWaiting, barShown) {
        if (vm.draftWaiting && barShown) {
            delay(120)
            runCatching { inputFocus.requestFocus() }
            vm.draftWaiting = false
        }
    }
    val morePacks = remember(catalog, library) {
        library?.let(::installedIds)?.let { have -> availablePacks(catalog, have).isNotEmpty() || availableBundles(catalog, have).isNotEmpty() } == true
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snack) },
        topBar = { Column {
            TopAppBar(
                scrollBehavior = scroll,
                colors = TopAppBarDefaults.topAppBarColors(scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer),
                title = {
                    Column {
                        Text("Commonplace", style = MaterialTheme.typography.titleLarge, fontStyle = FontStyle.Italic)
                        val answerModels = library?.models?.filter { it.answers }.orEmpty()
                        // A low-RAM phone does not load the fast model by itself (see EngineHolder.ensureModel).
                        val onlyFast = holder.prefs.lowRam && answerModels.isNotEmpty() && answerModels.all { it.kind == ModelKind.FAST } && holder.prefs.modelKind != ModelKind.FAST
                        // After a model stopped the app, another model answers: name it, so the user knows the choice is not in use.
                        val crashed = holder.prefs.crashedModel?.takeIf { c -> answerModels.any { it.filePath == c } }
                        val fallback = crashed?.let { model as? ModelState.Loaded }?.let { m ->
                            answerModels.firstOrNull { it.kind == m.kind && it.filePath.endsWith(".litertlm") == (m.backend == Backend.Tpu) }?.title
                        }
                        ModelStatusLine(model, installed = answerModels.isNotEmpty(), known = library != null, onlyFast = onlyFast, fallback = fallback)
                    }
                },
                actions = {
                    if (vm.turns.isNotEmpty()) {
                        IconButton(onClick = vm::newTopic, enabled = !vm.busy, modifier = Modifier.testTag("new_topic")) {
                            Icon(Icons.Outlined.AddComment, "New topic")
                        }
                    }
                    IconButton(onClick = onHistory, enabled = !vm.busy, modifier = Modifier.testTag("open_history")) { Icon(Icons.Outlined.History, "History") }
                    IconButton(onClick = onLibrary, modifier = Modifier.testTag("open_library")) { Icon(Icons.Outlined.LocalLibrary, "Library") }
                    IconButton(onClick = onSettings, modifier = Modifier.testTag("open_settings")) { Icon(Icons.Outlined.Settings, "Settings") }
                },
            )
            // An answer that waits for this load shows its own rule, where the user is looking.
            // Zero height: the page must not jump when a load starts or ends.
            if (vm.turns.lastOrNull()?.loadingModel != true) {
                Box(Modifier.height(0.dp).wrapContentHeight(Alignment.Top, unbounded = true)) { ModelLoadRule(Modifier.padding(horizontal = 16.dp)) }
            }
        } },
        bottomBar = {
            if (barShown) {
                AskBar(
                    value = vm.input,
                    onValue = { vm.input = it },
                    busy = vm.busy,
                    onSend = {
                        keyboard?.hide()
                        focusManager.clearFocus()
                        vm.ask()
                    },
                    onStop = vm::stop,
                    thinking = vm.thinking,
                    onToggleThink = vm::toggleThinking,
                    listening = vm.listening,
                    voiceError = vm.voiceError,
                    onMic = if (library != null && vm.voiceAvailable) onMic else null, // `library` changes when a pack is installed or removed
                    focus = inputFocus,
                    scope = vm.scope,
                    onClearScope = vm::clearScope,
                )
            }
        },
    ) { pad ->
        when (val s = engineState) {
            EngineState.Starting -> Opening(pad)
            is EngineState.Failed -> Centered(pad) {
                ErrorNote("The engine could not start: ${s.message}")
                Spacer(Modifier.height(12.dp))
                Button(onClick = holder::retryStart, modifier = Modifier.testTag("retry_start")) { Text("Try again") }
            }
            is EngineState.Ready -> {
                val lib = library
                if (lib == null || lib.packs.isEmpty()) {
                    EmptyLibrary(pad, packs, onInstall = { picker.launch(arrayOf("*/*")) }, onLibrary, onOffline = { showOffline = true })
                } else if (vm.turns.isEmpty()) {
                    Welcome(pad, lib, packs.import, vm::recent, onAsk = { vm.ask(it) }, onOpen = vm::open, onHistory = onHistory, onOffline = { showOffline = true })
                } else {
                    Conversation(pad, vm, holder.prefs.showTimings, { peek = it }, onMorePacks.takeIf { morePacks }, onDraft = { d ->
                        vm.input = d
                        inputFocus.requestFocus()
                    })
                }
            }
        }
    }
    if (showOffline) OfflineSheet(onDismiss = { showOffline = false })
    peek?.let { open ->
        SourceSheet(
            open,
            onDismiss = { peek = null },
            onDetails = { peek = null; onDetails(open) },
            onArticle = { pack, article, focus -> peek = null; onArticle(pack, article, focus) },
        )
    }
    DeleteDownloadsDialog(packs)
}

@Composable
private fun ModelStatusLine(model: ModelState, installed: Boolean, known: Boolean, onlyFast: Boolean, fallback: String?) {
    val (text, color) = when {
        // Until the library is open, the app cannot tell whether a model is installed.
        !known -> "" to MaterialTheme.colorScheme.onSurfaceVariant
        onlyFast && model !is ModelState.Loaded -> "Search only · this phone needs the small model" to MaterialTheme.colorScheme.onSurfaceVariant
        fallback != null -> "Ready · using $fallback instead" to MaterialTheme.colorScheme.primary
        else -> modelStatus(model, installed)
    }
    Text(text, style = MaterialTheme.typography.labelSmall, color = color, modifier = Modifier.testTag("model_status"))
}

@Composable
private fun modelStatus(model: ModelState, installed: Boolean): Pair<String, Color> {
    return when (model) {
        // Android unloads the model in the background; the next question loads it again.
        ModelState.None -> (if (installed) "Model loads on your next question" else "Search only · no model installed") to MaterialTheme.colorScheme.onSurfaceVariant
        is ModelState.Loading -> "Loading model…" to MaterialTheme.colorScheme.secondary
        is ModelState.Loaded -> "Ready" +
            (if (model.backend == Backend.Cpu) "" else " · ${model.backend.name.uppercase()}") to MaterialTheme.colorScheme.primary
        is ModelState.Failed -> "Model failed to load" to MaterialTheme.colorScheme.error
    }
}

@Composable
private fun Centered(pad: PaddingValues, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(pad).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

@Composable
private fun Welcome(
    pad: PaddingValues,
    lib: LibraryInfo,
    import: ImportState,
    readRecent: () -> List<Conversations.Summary>,
    onAsk: (String) -> Unit,
    onOpen: (Long) -> Unit,
    onHistory: () -> Unit,
    onOffline: () -> Unit,
) {
    // Null until read: showing the examples first would swap the list under a finger when Recent arrives.
    var loaded by remember { mutableStateOf<List<Conversations.Summary>?>(null) }
    LaunchedEffect(Unit) { loaded = withContext(Dispatchers.IO) { readRecent() } }
    Column(
        Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp).testTag("welcome"),
    ) {
        WelcomeHead()
        Spacer(Modifier.height(12.dp))
        OfflineBadge(onOffline, Modifier.riseIn("welcome_badge", delayMs = 140))
        Spacer(Modifier.height(12.dp))
        AnimatedVisibility(import.running) {
            Column {
                ImportProgress(import)
                Spacer(Modifier.height(12.dp))
            }
        }
        val passages = lib.packs.sumOf { it.passages.toLong() }.toULong()
        Text(
            "${if (lib.packs.size == 1) "1 pack" else "${lib.packs.size} packs"} · ${count(passages)} passages · snapshot ${lib.snapshotDate}${if (lib.hasWikidata) " · Wikidata facts" else ""}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.riseIn("welcome_library", delayMs = 210),
        )
        val recent = loaded ?: return@Column
        if (recent.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            Column(Modifier.riseIn("welcome_recent", delayMs = 280)) {
                SectionLabel("Recent")
                Spacer(Modifier.height(4.dp))
                QuestionRows(recent.map { c -> c.title to { onOpen(c.id) } }, Icons.Outlined.History, Modifier.testTag("recent"))
                ClickableRow(onClick = onHistory, modifier = Modifier.testTag("recent_all")) {
                    Text("All conversations", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 13.dp))
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        Column(Modifier.riseIn("welcome_examples", delayMs = 350)) {
            SectionLabel("Try asking")
            Spacer(Modifier.height(4.dp))
            // Recent shows 5 questions and there are 6 examples, so at least one example is always left.
            QuestionRows((EXAMPLES - recent.map { it.title }.toSet()).map { q -> q to { onAsk(q) } }, null, Modifier.testTag("examples"))
        }
    }
}

/** Questions as rows with rules between them, like the entries of an index. */
@Composable
private fun QuestionRows(rows: List<Pair<String, () -> Unit>>, icon: ImageVector?, modifier: Modifier = Modifier) {
    Column(modifier) {
        for ((q, onClick) in rows) {
            ClickableRow(onClick = onClick) {
                Row(Modifier.padding(vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (icon != null) {
                        Icon(icon, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(q, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/** The heading of the welcome page. It also shows while the library opens, so it rises in only once. */
@Composable
private fun WelcomeHead() {
    Spacer(Modifier.height(8.dp))
    Text("What would you like to know?", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.riseIn("welcome_title"))
}

/** The first seconds of a cold start: the welcome heading at once, and a note while the packs open. */
@Composable
private fun Opening(pad: PaddingValues) {
    Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 24.dp, vertical = 16.dp).testTag("opening")) {
        WelcomeHead()
        Spacer(Modifier.height(28.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.riseIn("opening_note", delayMs = 140)) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text("Opening your library…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun EmptyLibrary(pad: PaddingValues, vm: LibraryViewModel, onInstall: () -> Unit, onLibrary: () -> Unit, onOffline: () -> Unit) {
    val ctx = LocalContext.current
    // The file names the user sent to the browser; saved, because the browser can push this process out of memory.
    var started by rememberSaveable { mutableStateOf(emptyList<String>()) }
    Column(
        Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(24.dp).testTag("empty_library"),
        horizontalAlignment = Alignment.Start,
    ) {
        Spacer(Modifier.height(24.dp))
        Text("Add your first library", style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "Commonplace answers from knowledge packs stored on this phone. It never goes online, so your browser downloads them.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        OfflineBadge(onOffline)
        Spacer(Modifier.height(24.dp))
        // The starter bundle is one file. A catalog without bundles lists the starter packs instead.
        val lowRam = remember { Prefs(ctx).lowRam }
        val starters = remember {
            loadCatalog(ctx).let { c ->
                val set = c.bundles.filter { it.recommended }.ifEmpty { c.packs.filter { it.recommended } }
                // One starter bundle per phone class: the fast model does not fit a low-RAM phone.
                set.filter { it.members.isEmpty() || suitsPhone(it, lowRam) }.ifEmpty { set } +
                    // A phone with the chip of a model pack gets it too: it becomes the answer model.
                    c.packs.filter { it.chip != null && it.chip == android.os.Build.SOC_MODEL } +
                    c.bundles.filter { it.packId == SHELF_BUNDLE }
            }
        }
        val files = starters.flatMap { it.files }
        val anyStarted = started.isNotEmpty()
        Step(1, "Download", done = files.isNotEmpty() && files.all { it.name in started }, modifier = Modifier.testTag("get_started")) {
            for (p in starters) {
                Column(Modifier.padding(top = 8.dp)) {
                    Text(p.title, style = MaterialTheme.typography.titleSmall)
                    Text(p.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for (f in p.files) {
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(bytes(f.bytes), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            val download = {
                                started = started + f.name
                                vm.openDownload(f.url)
                            }
                            // The first file not yet sent to the browser is the next step.
                            if (f.name !in started && files.firstOrNull { it.name !in started } == f) {
                                Button(onClick = download, modifier = Modifier.testTag("starter_download")) { Text("Download") }
                            } else {
                                OutlinedButton(onClick = download, modifier = Modifier.testTag("starter_download")) { Text(if (f.name in started) "Download again" else "Download") }
                            }
                        }
                    }
                }
            }
            if (lowRam) {
                StepNote("This phone has less than 10 GB of memory, so it gets the starter set with the small model. The fast model needs a 12 GB phone.")
            }
            starters.firstOrNull { it.chip != null }?.let { p ->
                StepNote("This phone has a ${p.chip} chip, so ${p.title} answers about three times faster than the model in the starter set.")
            }
        }
        Step(2, "Install", done = false) {
            Text(
                "When the browser finishes, select the files in Downloads. Commonplace checks every byte. You need about twice the file size in free space.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            when {
                vm.import.running -> ImportProgress(vm.import)
                anyStarted -> Button(onClick = onInstall, modifier = Modifier.fillMaxWidth().height(52.dp).testTag("starter_install")) { Text("Install from Downloads") }
                else -> OutlinedButton(onClick = onInstall, modifier = Modifier.fillMaxWidth().height(52.dp).testTag("starter_install")) { Text("Install from Downloads") }
            }
            if (vm.problems.isNotEmpty() && !vm.import.running) {
                Spacer(Modifier.height(10.dp))
                ErrorNote("Not installed:\n" + vm.problems.joinToString("\n") { "• $it" })
            }
        }
        Step(3, "Ask", done = false) {
            Text("Search works at once. A model pack adds written answers with citations.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onLibrary, modifier = Modifier.testTag("go_import")) { Text("See every pack in Library") }
    }
}

@Composable
private fun StepNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
}

@Composable
private fun Step(n: Int, title: String, done: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(modifier.padding(vertical = 10.dp)) {
        AnimatedContent(done, transitionSpec = { (fadeIn(tween(220)) + scaleIn(tween(220), initialScale = 0.6f)) togetherWith fadeOut(tween(120)) }, label = "step_disc", modifier = Modifier.padding(top = 2.dp)) { finished ->
            if (finished) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Check, "Sent to the browser", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(14.dp))
                }
            } else {
                NumberDisc(n.toUInt())
            }
        }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Conversation(
    pad: PaddingValues,
    vm: AskViewModel,
    showTimings: Boolean,
    onOpen: (OpenSource) -> Unit,
    onMorePacks: (() -> Unit)?,
    onDraft: (String) -> Unit,
) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // Follow the streaming answer while the user stays at the bottom; a scroll up pauses it.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        // The end of a scroll decides whether to follow. Then each growth of a streaming answer pins the list to its end.
        var wasScrolling = true
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, more) ->
            if (wasScrolling && !scrolling) follow = !more
            else if (!scrolling && more && follow && vm.busy) list.scrollToItem(vm.turns.lastIndex, Int.MAX_VALUE / 2)
            wasScrolling = scrolling
        }
    }
    LaunchedEffect(vm.turns.lastOrNull()?.id) {
        if (vm.turns.isNotEmpty()) {
            follow = true
            list.animateScrollToItem(vm.turns.size - 1)
        }
    }
    val haptic = LocalHapticFeedback.current
    val last = vm.turns.lastOrNull()
    var wasAnswering by remember { mutableStateOf(false) }
    LaunchedEffect(last?.id, last?.answering) {
        if (last == null) return@LaunchedEffect
        val finished = wasAnswering && !last.answering
        wasAnswering = last.answering
        if (!finished || last.stopped) return@LaunchedEffect
        haptic.performHapticFeedback(if (last.error != null) HapticFeedbackType.Reject else HapticFeedbackType.Confirm)
        // The copy, share and follow-up row appears after the last token; wait for it to grow in, then show it.
        delay(450)
        val info = list.layoutInfo
        val end = info.visibleItemsInfo.lastOrNull()?.takeIf { it.index == vm.turns.lastIndex } ?: return@LaunchedEffect
        val hidden = end.offset + end.size - (info.viewportEndOffset - info.afterContentPadding)
        if (follow && hidden > 0) list.animateScrollBy(hidden.toFloat())
    }
    Box(Modifier.fillMaxSize().padding(pad)) {
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize().testTag("conversation"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            itemsIndexed(vm.turns, key = { _, t -> t.id }) { i, t ->
                Column {
                    if (i > 0) Ornament(Modifier.padding(bottom = 28.dp), key = if (t.restored) null else "ornament-${t.id}")
                    val latest = i == vm.turns.lastIndex && !vm.busy
                    TurnView(
                        t, showTimings, onOpen,
                        onThinkThrough = if (latest) ({ vm.thinkThrough(t) }) else null,
                        onRetry = if (latest) ({ vm.retry(t) }) else null,
                        // A reformat rewrites the latest answer, so only the latest answer offers one.
                        onAsk = if (latest) ({ q -> vm.ask(q) }) else null,
                        onDraft = if (latest) onDraft else null,
                        speaking = vm.speaking == t.id,
                        speakError = vm.speakError?.takeIf { it.first == t.id }?.second,
                        onSpeak = { vm.toggleSpeak(t) },
                        onMorePacks = onMorePacks,
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = list.canScrollForward && !follow,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp),
        ) {
            SmallFloatingActionButton(
                onClick = {
                    follow = true
                    scope.launch { list.scrollToItem(vm.turns.lastIndex.coerceAtLeast(0), Int.MAX_VALUE / 2) }
                },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.testTag("scroll_bottom"),
            ) { Icon(Icons.Outlined.KeyboardArrowDown, "Scroll to the end") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AskBar(
    value: String,
    onValue: (String) -> Unit,
    busy: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    thinking: Boolean,
    onToggleThink: () -> Unit,
    listening: Boolean,
    voiceError: String?,
    onMic: (() -> Unit)?,
    focus: FocusRequester,
    scope: AskScope?,
    onClearScope: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    // A short note after each switch of Think says what it changes, then goes away.
    var hint by remember { mutableStateOf("") }
    var hintCount by remember { mutableIntStateOf(0) }
    var showHint by remember { mutableStateOf(false) }
    LaunchedEffect(hintCount) {
        if (hintCount == 0) return@LaunchedEffect
        showHint = true
        delay(3500)
        showHint = false
    }
    Surface(color = MaterialTheme.colorScheme.surface) { Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AnimatedVisibility(visible = showHint, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp).testTag("think_hint"),
            )
        }
        if (scope != null) {
            InputChip(
                selected = true,
                onClick = onClearScope,
                label = { Text("Searching: ${scope.title}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingIcon = { Icon(Icons.Outlined.Close, "Remove, search the whole library", Modifier.size(InputChipDefaults.AvatarSize)) },
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp).testTag("scope_chip"),
            )
        }
        val tooLong = value.trim().length > MAX_QUESTION_CHARS
        if (tooLong) {
            Text(
                "This question is too long: ${value.trim().length} characters. The limit is $MAX_QUESTION_CHARS.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp).testTag("too_long"),
            )
        }
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A draft set from outside (a chip, the voice transcript) puts the cursor after it.
            var field by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
            if (field.text != value) field = TextFieldValue(value, TextRange(value.length))
            // The Material field cannot go below 56 dp, so the same decoration goes on a plain field with less padding.
            val inputStyle = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp)
            val interaction = remember { MutableInteractionSource() }
            BasicTextField(
                value = field,
                onValueChange = {
                    field = it
                    onValue(it.text)
                },
                readOnly = listening, // the transcript rewrites the field until the user taps stop
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(focus).testTag("ask_input"),
                textStyle = inputStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSend() }),
                interactionSource = interaction,
            ) { inner ->
                TextFieldDefaults.DecorationBox(
                    value = field.text,
                    innerTextField = inner,
                    enabled = true,
                    singleLine = false,
                    visualTransformation = VisualTransformation.None,
                    interactionSource = interaction,
                    placeholder = {
                        Text(
                            when {
                                listening -> "Listening…"
                                voiceError != null -> "Voice input failed: $voiceError"
                                else -> "Ask a question…"
                            },
                            style = inputStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    // Think and the mic live inside the box, so the bar has one height: the field's and the send button's.
                    leadingIcon = {
                        ThinkToggle(thinking) {
                            haptic.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                            hint = if (it) "Think is on: the model reasons before it answers. Slower, often better for why and how questions." else "Think is off: quick answers."
                            hintCount++
                            onToggleThink()
                        }
                    },
                    trailingIcon = if (onMic != null && !busy) {
                        {
                            IconToggleButton(checked = listening, onCheckedChange = { onMic() }, modifier = Modifier.testTag("mic_toggle")) {
                                Icon(
                                    if (listening) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                                    if (listening) "Stop listening" else "Speak your question",
                                    tint = if (listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    } else null,
                    shape = RoundedCornerShape(24.dp),
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                    contentPadding = TextFieldDefaults.contentPaddingWithoutLabel(top = 12.dp, bottom = 12.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            // 48 dp: the one-line field, a 24 sp line plus 12 dp above and below.
            AnimatedContent(
                busy,
                transitionSpec = { (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.8f)) togetherWith (fadeOut(tween(90)) + scaleOut(tween(90), targetScale = 0.8f)) },
                label = "send_stop",
            ) { working ->
                if (working) {
                    FilledIconButton(onClick = onStop, modifier = Modifier.size(48.dp).testTag("ask_stop")) { Icon(Icons.Outlined.Stop, "Stop") }
                } else {
                    FilledIconButton(onClick = onSend, enabled = value.isNotBlank() && !listening && !tooLong, modifier = Modifier.size(48.dp).testTag("ask_send")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward, "Ask")
                    }
                }
            }
        }
    } }
}

/** The Think switch in the question box: a filled disc while on. On, the model reasons before each answer. */
@Composable
private fun ThinkToggle(on: Boolean, onToggle: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val bg by animateColorAsState(if (on) c.primaryContainer else Color.Transparent, tween(220), label = "think_bg")
    val fg by animateColorAsState(if (on) c.onPrimaryContainer else c.onSurfaceVariant, tween(220), label = "think_fg")
    Surface(
        checked = on,
        onCheckedChange = onToggle,
        shape = CircleShape,
        color = bg,
        contentColor = fg,
        modifier = Modifier.padding(start = 8.dp).size(40.dp).semantics { stateDescription = if (on) "On" else "Off" }.testTag("think_toggle"),
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Psychology, "Think first") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OfflineSheet(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag("offline_sheet")) {
        ClearSheetNavBar()
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text("Private by construction", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            for (line in listOf(
                "Commonplace does not have the Internet permission. Android itself blocks it from opening any network connection.",
                "Your questions, the library and the language model all stay on this phone.",
                "It does not use Google Play Services, accounts or analytics.",
                "You can check this in the app's system settings: the Permissions list has no network access.",
            )) {
                Row(Modifier.padding(vertical = 6.dp)) {
                    Text("•", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.width(18.dp))
                    Text(line, style = MaterialTheme.typography.bodyLarge)
                }
            }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Open app permissions") }
            Spacer(Modifier.height(8.dp))
            Text(
                "Knowledge packs are plain files you download yourself and import. The app checks their SHA-256 hashes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Start,
            )
        }
    }
}

