package app.commonplace.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.commonplace.CommonplaceApp
import app.commonplace.engine.Catalog
import app.commonplace.engine.CatalogPack
import app.commonplace.engine.DocumentText
import app.commonplace.engine.FolderSync
import app.commonplace.engine.ModelState
import app.commonplace.engine.SyncOutcome
import app.commonplace.engine.answers
import app.commonplace.engine.Prefs
import app.commonplace.engine.SelectedFile
import app.commonplace.engine.availableBundles
import app.commonplace.engine.availablePacks
import app.commonplace.engine.updates
import app.commonplace.engine.loadCatalog
import app.commonplace.engine.planImport
import app.commonplace.engine.suitsPhone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.commonplace_ffi.CpException
import uniffi.commonplace_ffi.ImportListener
import uniffi.commonplace_ffi.ImportPart
import uniffi.commonplace_ffi.LibraryInfo
import uniffi.commonplace_ffi.ModelKind

class ImportState {
    var running by mutableStateOf(false)
    var done by mutableStateOf(0L)
    var total by mutableStateOf(1L)
    var message by mutableStateOf("")
    val finishedParts = mutableStateListOf<String>()

    /** A document is being indexed: `done` and `total` count passages, not bytes. `total` is 0 until the first count. */
    var passages by mutableStateOf(false)
}

/** One import at a time per process; its progress survives leaving and reopening Library. */
private val importState = ImportState()

private const val WIKIDATA = "wikidata-facts"
private const val NOT_FROM_CATALOG = "not from the app's catalog"
private val DOCUMENT_TYPES = arrayOf(
    "application/pdf",
    "application/epub+zip",
    "text/html",
    "application/xhtml+xml",
    "text/plain",
    "text/markdown",
)
// A browser saves a second download of `x.tar` as `x (1).tar`; the catalog knows only `x.tar`.
private val BROWSER_COPY = Regex("""\s?\(\d+\)(?=\.tar$|\.pack\.json$)""")
private const val PDF_NEEDS_ANDROID_15 = "PDF import needs Android 15 or later. EPUB, HTML, text and Markdown files still work."

/** Room to leave free, so that the phone and the app's own saves still work after an install. */
private const val STORAGE_MARGIN = 500_000_000L

/** The message of a core error without the UniFFI "msg=" wrapper. */
private fun reason(t: Throwable): String {
    val msg = (t as? CpException.Failed)?.msg ?: t.message ?: t.toString()
    return if ("os error 28" in msg || "ENOSPC" in msg) "The phone is out of storage. Free up space, then try again." else msg
}

internal fun installedIds(l: LibraryInfo): Set<String> =
    (l.packs.map { it.packId } + l.models.map { it.packId } + listOfNotNull(WIKIDATA.takeIf { l.hasWikidata })).toSet()

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val holder = (app as CommonplaceApp).engine
    val import = importState
    var snackbar by mutableStateOf<String?>(null)

    /** Source files that were read and verified; offered for deletion afterwards. */
    var deletable by mutableStateOf<List<Pair<Uri, Long>>>(emptyList())

    /** What the last selection could not install: missing files and failed imports. */
    var problems by mutableStateOf(
        listOfNotNull(holder.takeInterruptedInstall()?.let { "$it: the app was closed before the install ended. Nothing was installed. Select the files again." }),
    )

    /** The state a switch was just set to, shown until the engine has reloaded the library. */
    val toggling = mutableStateMapOf<String, Boolean>()

    /** Linked SAF folders persisted in `watched_folders.json`. */
    var watchedFolders by mutableStateOf(FolderSync.load(app))
        private set

    /**
     * Ask Android for the room, which can also clear other apps' caches. On a phone with too little, this stops the
     * install before it copies anything.
     */
    private fun requireStorage(installed: Long) {
        val ctx = getApplication<Application>()
        val sm = ctx.getSystemService(StorageManager::class.java)
        val uuid = sm.getUuidForPath(ctx.filesDir)
        val need = installed + STORAGE_MARGIN
        val free = sm.getAllocatableBytes(uuid)
        check(free >= need) { "It needs ${bytes(need)} of free storage, and this phone has ${bytes(free)}. Free up space, then install again." }
        sm.allocateBytes(uuid, need)
    }

    /** Install every bundle or pack whose files are all among `uris`, one after the other. Unrelated files are ignored. */
    fun importUris(uris: List<Uri>, catalog: Catalog) {
        if (uris.isEmpty() || import.running) return
        import.running = true
        import.passages = false
        problems = emptyList()
        val cr = getApplication<Application>().contentResolver
        // The process scope, not viewModelScope: leaving Library must not skip the library refresh.
        holder.scope.launch {
            val selected = uris.map { uri ->
                var name = uri.lastPathSegment ?: "part"
                var size = 0L
                try {
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            name = c.getString(0) ?: name
                            size = c.getLong(1)
                        }
                    }
                } catch (_: Exception) {
                }
                SelectedFile(uri, name.replace(BROWSER_COPY, ""), size)
            }
            val plan = planImport(catalog, selected)
            val failed = plan.missing.toMutableList()
            if (plan.jobs.isEmpty() && failed.isEmpty()) failed += "None of the selected files belongs to a pack."
            val installed = mutableListOf<String>()
            val sources = mutableListOf<Pair<Uri, Long>>()
            plan.jobs.forEachIndexed { i, job ->
                val opened = mutableListOf<Pair<SelectedFile<Uri>, ParcelFileDescriptor>>()
                holder.installStarted(job.title)
                val result = runCatching {
                    val engine = holder.awaitEngine()
                    requireStorage(job.installedBytes)
                    for (f in job.files) cr.openFileDescriptor(f.handle, "r")?.let { opened += f to it }
                    val label = "Installing ${job.title}" + if (plan.jobs.size > 1) " (${i + 1} of ${plan.jobs.size})" else ""
                    withContext(Dispatchers.Main) {
                        import.done = 0
                        import.total = job.files.sumOf { it.size }.coerceAtLeast(1)
                        import.message = "$label…"
                        import.finishedParts.clear()
                    }
                    val listener = object : ImportListener {
                        override fun onProgress(bytesDone: ULong, bytesTotal: ULong) {
                            holder.scope.launch(Dispatchers.Main) { import.done = bytesDone.toLong() }
                        }

                        override fun onPartDone(name: String) {
                            holder.scope.launch(Dispatchers.Main) { import.finishedParts += name }
                        }

                        // A bundle holds several packs: the card names the one that is being read.
                        override fun onPack(packId: String) {
                            if (job.packIds.size > 1) {
                                holder.scope.launch(Dispatchers.Main) { import.message = "$label: ${catalog.titleOf(packId)} (${job.packIds.indexOf(packId) + 1} of ${job.packIds.size})…" }
                            }
                        }
                    }
                    // detachFd hands each descriptor to Rust, which closes it.
                    val parts = opened.map { (f, fd) -> ImportPart(f.name, fd.detachFd(), f.size.toULong(), job.sha256[f.name]) }
                    opened.clear()
                    engine.importPack(parts, job.packIds, listener)
                }
                holder.installEnded()
                opened.forEach { try { it.second.close() } catch (_: Exception) {} }
                result.onSuccess {
                    installed += it
                    sources += job.files.map { f -> f.handle to f.size }
                }.onFailure { failed += "${job.title}: import failed: ${reason(it)}" }
            }
            withContext(Dispatchers.Main) {
                import.running = false
                problems = failed
                if (installed.isNotEmpty()) snackbar = "Installed ${installed.joinToString(", ") { catalog.titleOf(it) }}"
                deletable = sources
            }
            holder.refreshLibrary()
            if (plan.jobs.isNotEmpty()) holder.ensureModel(null)
        }
    }

    /** The browser does the download; the app has no network access of its own. */
    fun openDownload(url: String) {
        try {
            getApplication<Application>().startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            snackbar = "No browser app found on this phone"
        }
    }

    fun deleteSources() {
        val cr = getApplication<Application>().contentResolver
        val files = deletable
        deletable = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            val ok = files.count { (uri, _) -> runCatching { DocumentsContract.deleteDocument(cr, uri) }.getOrDefault(false) }
            withContext(Dispatchers.Main) { snackbar = if (files.size == 1) "Deleted $ok of 1 downloaded file" else "Deleted $ok of ${files.size} downloaded files" }
        }
    }

    fun setEnabled(packId: String, title: String, enabled: Boolean) {
        toggling[packId] = enabled
        holder.scope.launch {
            val r = runCatching { holder.awaitEngine().setPackEnabled(packId, enabled) }
            try { holder.refreshLibrary() } catch (_: Exception) {}
            withContext(Dispatchers.Main) {
                if (toggling[packId] == enabled) toggling.remove(packId)
                r.onFailure { snackbar = "Could not switch $title: ${reason(it)}" }
            }
        }
    }

    fun displayName(uri: Uri): String = runCatching {
        getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: "this file"

    /** Extract the text of one or more supported files and index each as a pack on the phone. */
    fun addDocument(uri: Uri) = addDocuments(listOf(uri))

    fun addDocuments(uris: List<Uri>) {
        if (uris.isEmpty() || import.running) return
        import.running = true
        import.passages = true
        problems = emptyList()
        val cr = getApplication<Application>().contentResolver
        holder.scope.launch {
            val failed = mutableListOf<String>()
            var added = 0
            var lastTitle = ""
            for (uri in uris) {
                var name = uri.lastPathSegment ?: "document"
                var size = 0L
                try {
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            name = c.getString(0) ?: name
                            size = c.getLong(1)
                        }
                    }
                } catch (_: Exception) {
                }
                val title = name.substringBeforeLast('.').ifBlank { name }
                lastTitle = title
                withContext(Dispatchers.Main) {
                    import.done = 0
                    import.total = 0
                    import.message = "Indexing $title…"
                    import.finishedParts.clear()
                }
                val listener = object : ImportListener {
                    override fun onProgress(bytesDone: ULong, bytesTotal: ULong) {
                        holder.scope.launch(Dispatchers.Main) {
                            import.done = bytesDone.toLong()
                            import.total = bytesTotal.toLong()
                        }
                    }

                    override fun onPartDone(name: String) {}

                    override fun onPack(packId: String) {}
                }
                holder.installStarted(title)
                val result = runCatching {
                    require(size <= DocumentText.MAX_BYTES) { "$name is larger than 50 MB." }
                    val pages = DocumentText.extractPages(cr, uri, name)
                    holder.awaitEngine().addDocument(title, pages, listener)
                }
                holder.installEnded()
                result.exceptionOrNull()?.let { failed.add("$title: ${reason(it)}") } ?: run { added++ }
            }
            withContext(Dispatchers.Main) {
                import.running = false
                if (failed.isNotEmpty() && uris.size > 1) problems = failed
                snackbar = when {
                    uris.size == 1 && added == 1 -> "Added $lastTitle"
                    uris.size == 1 -> failed.firstOrNull()?.substringAfter(": ") ?: "Could not add $lastTitle"
                    added == 0 -> "No documents added"
                    failed.isEmpty() -> "Added $added documents"
                    else -> "Added $added of ${uris.size} documents"
                }
            }
            holder.refreshLibrary()
        }
    }

    /** Link a SAF folder and index its supported files into one multi-document pack. */
    fun linkFolder(treeUri: Uri) {
        if (import.running) return
        val ctx = getApplication<Application>()
        val folder = FolderSync.register(ctx, treeUri)
        watchedFolders = FolderSync.load(ctx)
        syncFolder(folder.packId)
    }

    /** Scan a linked folder and re-index it only if files were added, changed, or removed. */
    fun syncFolder(packId: String) {
        if (import.running) return
        val ctx = getApplication<Application>()
        val folder = FolderSync.load(ctx).firstOrNull { it.packId == packId } ?: return
        import.running = true
        import.passages = true
        problems = emptyList()
        holder.scope.launch {
            withContext(Dispatchers.Main) {
                import.done = 0
                import.total = 0
                import.message = "Scanning ${folder.name}…"
                import.finishedParts.clear()
            }
            val listener = object : ImportListener {
                override fun onProgress(bytesDone: ULong, bytesTotal: ULong) {
                    holder.scope.launch(Dispatchers.Main) {
                        import.done = bytesDone.toLong()
                        import.total = bytesTotal.toLong()
                    }
                }

                override fun onPartDone(name: String) {}

                override fun onPack(packId: String) {}
            }
            val packExists = holder.library.value?.packs?.any { it.packId == folder.packId } == true
            holder.installStarted(folder.name)
            val result = runCatching {
                val engine = holder.awaitEngine()
                FolderSync.sync(
                    context = ctx,
                    engine = engine,
                    folder = folder,
                    packExists = packExists,
                    onReading = { done, total, _ ->
                        holder.scope.launch(Dispatchers.Main) {
                            import.message = "Reading ${folder.name} ($done of $total)…"
                        }
                    },
                    listener = listener,
                )
            }
            holder.installEnded()
            val refreshedFolders = FolderSync.load(ctx)
            withContext(Dispatchers.Main) {
                watchedFolders = refreshedFolders
                import.running = false
                snackbar = result.fold(
                    onSuccess = { outcome ->
                        when (outcome) {
                            is SyncOutcome.UpToDate -> "${folder.name} is up to date (${outcome.fileCount} files)"
                            is SyncOutcome.Synced -> {
                                val skipNote = if (outcome.skipped > 0) ", ${outcome.skipped} skipped" else ""
                                "Synced ${folder.name}: ${outcome.indexed} ${if (outcome.indexed == 1) "file" else "files"}$skipNote"
                            }
                        }
                    },
                    onFailure = { reason(it) },
                )
            }
            holder.refreshLibrary()
        }
    }

    fun remove(packId: String, label: String = packId) = viewModelScope.launch(Dispatchers.IO) {
        val e = holder.engineOrNull ?: return@launch
        val r = runCatching { e.removePack(packId) }
        if (r.isSuccess && packId.startsWith("folder-")) {
            val ctx = getApplication<Application>()
            FolderSync.unregister(ctx, packId)
            val updated = FolderSync.load(ctx)
            withContext(Dispatchers.Main) { watchedFolders = updated }
        }
        holder.refreshLibrary()
        // Removing a model pack unloads that model in Rust; bring the Kotlin state and the fallback model in line.
        if (!e.modelStatus().loaded && holder.model.value is ModelState.Loaded) holder.reloadModel()
        withContext(Dispatchers.Main) { snackbar = r.fold({ "Removed $label" }, { "Could not remove: ${it.message}" }) }
    }

    fun verify(packId: String, title: String) = viewModelScope.launch(Dispatchers.IO) {
        withContext(Dispatchers.Main) { snackbar = "Checking $title…" }
        val r = runCatching { holder.awaitEngine().verifyPack(packId) }
        withContext(Dispatchers.Main) {
            snackbar = r.fold({ if (it.isEmpty()) "$title is intact" else "$title: ${it.size} files damaged" }, { "Check failed: ${it.message}" })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(onBack: () -> Unit, onNotice: (String) -> Unit, onAskDocuments: (List<String>, String) -> Unit, vm: LibraryViewModel = viewModel(), moreFirst: Boolean = false) {
    val ctx = LocalContext.current
    val holder = (ctx.applicationContext as CommonplaceApp).engine
    val lib by holder.library.collectAsState()
    val model by holder.model.collectAsState()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(vm.snackbar) { vm.snackbar?.let { snack.showSnackbar(it); vm.snackbar = null } }
    val catalog = remember { loadCatalog(ctx) }
    val picker = rememberLauncherForActivityResult(PickFromDownloads()) { vm.importUris(it, catalog) }
    val docPicker = rememberLauncherForActivityResult(PickDocument()) { uris -> if (uris.isNotEmpty()) vm.addDocuments(uris) }
    val folderPicker = rememberLauncherForActivityResult(PickFolder()) { uri -> if (uri != null) vm.linkFolder(uri) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<CatalogPack?>(null) }
    val installedIds = remember(lib) { lib?.let(::installedIds).orEmpty() }
    fun titleOf(id: String) = lib?.packs?.firstOrNull { it.packId == id }?.title
        ?: lib?.models?.firstOrNull { it.packId == id }?.title
        ?: if (id == WIKIDATA) "Wikidata facts" else catalog.titleOf(id)
    val available = remember(catalog, installedIds) { if (lib == null) emptyList() else availablePacks(catalog, installedIds) }
    val newer = remember(catalog, lib) { lib?.let { updates(catalog, it.buildDates) }.orEmpty() }
    val lowRam = remember { Prefs(ctx).lowRam }
    // The starter bundle for this phone comes first and carries the badge.
    val bundles = remember(catalog, installedIds) {
        if (lib == null) emptyList() else availableBundles(catalog, installedIds).sortedByDescending { (b, _) -> b.recommended && suitsPhone(b, lowRam) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Library") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            )
        },
        floatingActionButton = {
            if (!vm.import.running) {
                ExtendedFloatingActionButton(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    icon = { Icon(Icons.Outlined.Download, null) },
                    text = { Text("Install from Downloads") },
                    modifier = Modifier.testTag("import_pack"),
                )
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        val l = lib
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).testTag("library_list"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                if (l != null) StorageMeter(l.totalBytes.toLong(), l.capBytes.toLong(), Modifier.padding(vertical = 8.dp))
            }
            if (vm.import.running && !vm.import.passages) item { ImportProgress(vm.import) }
            if (vm.problems.isNotEmpty() && !vm.import.running) {
                item { ErrorNote("Not installed:\n" + vm.problems.joinToString("\n") { "• $it" }) }
            }
            if (newer.isNotEmpty()) {
                item { SectionLabel("Updates", Modifier.padding(top = 12.dp)) }
                item { InfoNote("This version of the app lists newer builds of packs you have. Download one and install it: it replaces the old packs.") }
                items(newer, key = { "update-" + it.packId }) { p -> AvailableRow(p, onClick = { detail = p }, badge = false) }
            }
            val getMore: LazyListScope.() -> Unit = {
                if (bundles.isNotEmpty() || available.isNotEmpty()) {
                    item { SectionLabel("Get more", Modifier.padding(top = 12.dp)) }
                    items(bundles, key = { "bundle-" + it.first.packId }) { (b, n) -> AvailableRow(b, onClick = { detail = b }, installed = n, badge = b.recommended && suitsPhone(b, lowRam)) }
                    if (bundles.isNotEmpty() && available.isNotEmpty()) {
                        item { Text("Individual packs", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    items(available, key = { "available-" + it.packId }) { p -> AvailableRow(p, onClick = { detail = p }) }
                }
            }
            // A new user needs the catalog first; someone with packs wants to see what they have.
            val firstRun = moreFirst || l?.packs.isNullOrEmpty()
            if (firstRun) getMore()
            item { SectionLabel("Knowledge", Modifier.padding(top = 12.dp)) }
            val knowledge = l?.packs?.filter { !it.userDocument }.orEmpty()
            val documents = l?.packs?.filter { it.userDocument }.orEmpty()
            if (knowledge.isEmpty()) {
                item {
                    InfoNote(
                        if (catalog.packs.isEmpty()) "No knowledge packs yet. Download a pack file (.tar) on any device, then tap Install from Downloads and select it."
                        else "No knowledge packs yet. Pick one under Get more, download it in your browser, then tap Install from Downloads.",
                    )
                }
            }
            items(knowledge, key = { it.packId }) { p ->
                PackRow(
                    modifier = Modifier.animateItem(),
                    title = p.title,
                    facts = "${count(p.passages)} passages · ${bytes(p.sizeBytes.toLong())}" + if (p.unverified) " · $NOT_FROM_CATALOG" else "",
                    details = listOf(
                        "${count(p.articles)} articles · snapshot ${p.snapshotDate}",
                        listOfNotNull("semantic search".takeIf { p.hasDense }, "fact cards".takeIf { p.hasCards }).joinToString(" · "),
                        p.license,
                    ),
                    enabled = vm.toggling[p.packId] ?: p.enabled,
                    onEnabled = { vm.setEnabled(p.packId, p.title, it) },
                    onVerify = { vm.verify(p.packId, p.title) },
                    onRemove = { confirmRemove = p.packId },
                    onNotice = { onNotice(p.packId) },
                )
            }
            if (l?.hasWikidata == true) {
                item {
                    PackRow("Wikidata facts", bytes(l.wikidataSizeBytes.toLong()) + " · numbers and dates", listOf("Numbers and dates for people, places and things", "CC0"),
                        enabled = vm.toggling[WIKIDATA] ?: l.wikidataEnabled, onEnabled = { vm.setEnabled(WIKIDATA, "Wikidata facts", it) },
                        onVerify = { vm.verify(WIKIDATA, "Wikidata facts") }, onRemove = { confirmRemove = WIKIDATA }, onNotice = { onNotice(WIKIDATA) })
                }
            }
            item {
                val enabledDocs = documents.filter { vm.toggling[it.packId] ?: it.enabled }
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SectionLabel("My documents", Modifier.weight(1f))
                    if (enabledDocs.size >= 2) {
                        TextButton(
                            onClick = { onAskDocuments(enabledDocs.map { it.packId }, "My documents") },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.testTag("ask_all_documents"),
                        ) { Text("Ask all") }
                    }
                }
            }
            if (documents.isEmpty()) {
                item { InfoNote("Add a PDF, EPUB, HTML, text or Markdown file, or link a folder such as an Obsidian vault. Everything stays on the phone.") }
            }
            if (!DocumentText.pdfSupported) item { InfoNote(PDF_NEEDS_ANDROID_15) }
            items(documents, key = { it.packId }) { p ->
                val isFolder = vm.watchedFolders.any { it.packId == p.packId }
                val facts = if (isFolder) {
                    "${count(p.articles)} ${if (p.articles == 1UL) "file" else "files"} · ${count(p.passages)} ${if (p.passages == 1UL) "passage" else "passages"} · ${bytes(p.sizeBytes.toLong())}"
                } else {
                    "${count(p.passages)} ${if (p.passages == 1UL) "passage" else "passages"} · ${bytes(p.sizeBytes.toLong())}"
                }
                PackRow(
                    modifier = Modifier.animateItem(),
                    title = p.title,
                    facts = facts,
                    details = listOf(if (isFolder) "linked folder · synced ${p.snapshotDate}" else "added ${p.snapshotDate}"),
                    enabled = vm.toggling[p.packId] ?: p.enabled,
                    onEnabled = { vm.setEnabled(p.packId, p.title, it) },
                    onVerify = { vm.verify(p.packId, p.title) },
                    onRemove = { confirmRemove = p.packId },
                    onAsk = { onAskDocuments(listOf(p.packId), p.title) },
                    askLabel = if (isFolder) "Ask this folder" else "Ask this document",
                    onSync = if (isFolder) ({ vm.syncFolder(p.packId) }) else null,
                )
            }
            item {
                // The progress of a document shows here, where the user tapped, not at the top of the list.
                if (vm.import.running && vm.import.passages) {
                    ImportProgress(vm.import)
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { docPicker.launch(DOCUMENT_TYPES) },
                            enabled = !vm.import.running,
                            modifier = Modifier.weight(1f).testTag("add_document"),
                        ) { Text("Add files") }
                        OutlinedButton(
                            onClick = { folderPicker.launch(null) },
                            enabled = !vm.import.running,
                            modifier = Modifier.weight(1f).testTag("link_folder"),
                        ) { Text("Link folder") }
                    }
                }
            }
            item { SectionLabel("Models", Modifier.padding(top = 12.dp)) }
            if (l == null || l.models.none { it.answers }) {
                item { InfoNote("No model pack installed. Search still works; a model adds written answers with citations.") }
            }
            items(l?.models ?: emptyList(), key = { it.packId }) { m ->
                val loaded = m.answers && (model as? ModelState.Loaded)?.kind == m.kind
                PackRow(
                    modifier = Modifier.animateItem(),
                    title = m.title,
                    facts = bytes(m.sizeBytes.toLong()) + " · " + when (m.kind) {
                        ModelKind.FAST -> "Fast model · default"
                        ModelKind.SMALL -> "Small model · for 8 GB phones"
                        ModelKind.VOICE -> "Voice input · speak your question"
                        ModelKind.READ_ALOUD -> "Read aloud · a voice for answers, English"
                        ModelKind.DRAFTER -> "Speed pack · the model writes faster"
                    } + (if (loaded) " · loaded" else "") + if (m.unverified) " · $NOT_FROM_CATALOG" else "",
                    details = listOf(m.license),
                    onVerify = { vm.verify(m.packId, m.title) },
                    onRemove = { confirmRemove = m.packId },
                    onNotice = { onNotice(m.packId) },
                )
            }
            if (!firstRun) getMore()
            l?.skipped?.takeIf { it.isNotEmpty() }?.let { sk ->
                item { SectionLabel("Not loaded", Modifier.padding(top = 12.dp)) }
                items(sk) { s ->
                    // A pack that does not load has no row, and only this button frees its storage.
                    Column(horizontalAlignment = Alignment.End) {
                        InfoNote("${catalog.titleOf(s.packId)}: ${s.reason}")
                        TextButton(onClick = { confirmRemove = s.packId }, modifier = Modifier.testTag("remove_skipped")) { Text("Remove") }
                    }
                }
            }
        }
    }

    detail?.let { p ->
        PackSheet(
            p,
            contents = p.members.map { id -> p.memberTitles[id] ?: id },
            onDismiss = { detail = null },
            onDownload = { url -> vm.openDownload(url) },
            onInstall = { detail = null; picker.launch(arrayOf("*/*")) },
        )
    }
    confirmRemove?.let { id ->
        val doc = lib?.packs?.firstOrNull { it.packId == id && it.userDocument }
        val isFolder = vm.watchedFolders.any { it.packId == id }
        val title = titleOf(id)
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text("Remove $title?") },
            text = {
                Text(
                    when {
                        isFolder -> "This removes the folder link and its search index from the phone. Your files in the folder are not changed."
                        doc != null -> "This deletes the document's search index from the phone. The original file is not changed. You can add it again later."
                        else -> "This deletes the pack from the phone. You can import it again later."
                    },
                )
            },
            confirmButton = { TextButton(onClick = { vm.remove(id, title); confirmRemove = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("Cancel") } },
        )
    }
    DeleteDownloadsDialog(vm)
}

/** Another app shared a file. It indexes only after the user agrees: any app on the phone can send this. */
@Composable
fun SharedDocumentDialog(uri: Uri, vm: LibraryViewModel, onDismiss: () -> Unit, onAdded: () -> Unit) {
    // The sender's provider answers this, and it can be slow.
    val name by produceState("this file", uri) { value = withContext(Dispatchers.IO) { vm.displayName(uri) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add $name to My documents?") },
        text = { Text(if (vm.import.running) "An install is running. Try again when it ends." else "The phone indexes it and searches it like any pack. The file stays on the phone.") },
        confirmButton = {
            if (!vm.import.running) {
                TextButton(onClick = { vm.addDocument(uri); onAdded() }, modifier = Modifier.testTag("shared_add")) { Text("Add") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** After an install: offer to delete the verified download. The empty-library screen installs too, so both show this. */
@Composable
fun DeleteDownloadsDialog(vm: LibraryViewModel) {
    if (vm.deletable.isEmpty()) return
    val size = vm.deletable.sumOf { it.second }
    val one = vm.deletable.size == 1
    AlertDialog(
        onDismissRequest = { vm.deletable = emptyList() },
        title = { Text(if (one) "Delete the downloaded file?" else "Delete the downloaded files?") },
        text = { Text(if (one) "Installed and verified. The downloaded file (${bytes(size)}) is no longer needed." else "Installed and verified. The ${vm.deletable.size} downloaded files (${bytes(size)}) are no longer needed.") },
        confirmButton = { TextButton(onClick = vm::deleteSources, modifier = Modifier.testTag("delete_sources")) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { vm.deletable = emptyList() }) { Text("Keep") } },
    )
}

@Composable
fun ImportProgress(s: ImportState) {
    val shown by animateFloatAsState((s.done.toDouble() / s.total.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f), tween(240, easing = LinearEasing), label = "import")
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth().testTag("import_progress")) {
        Column(Modifier.padding(16.dp)) {
            Text(s.message, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    !s.passages -> "${bytes(s.done)} of ${bytes(s.total)} · checking SHA-256 as it copies"
                    s.total == 0L -> "Reading the file…"
                    else -> "${s.done} of ${s.total} passages · indexing on this phone"
                },
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag("import_detail"),
            )
            for (p in s.finishedParts) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    Icon(Icons.Outlined.Verified, null, Modifier.size(14.dp), tint = LocalExtra.current.good)
                    Spacer(Modifier.width(6.dp))
                    Text(p, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun PackRow(
    title: String,
    /** The line under the title: what the user needs to pick a row. */
    facts: String,
    /** More about the pack, such as its license. They show at the top of the actions menu; blank lines are left out. */
    details: List<String>,
    onVerify: () -> Unit,
    onRemove: () -> Unit,
    /** `null` for rows that cannot be switched off (models). */
    enabled: Boolean? = null,
    onEnabled: (Boolean) -> Unit = {},
    /** Shows the pack's NOTICE.txt. `null` for documents, which have none. */
    onNotice: (() -> Unit)? = null,
    /** "Ask this document" / "Ask this folder": limits the next questions to this pack. */
    onAsk: (() -> Unit)? = null,
    askLabel: String = "Ask this document",
    /** Optional sync action for linked folders. */
    onSync: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val dim = Modifier.alpha(if (enabled == false) 0.5f else 1f)
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow, border = hairline(), modifier = modifier.fillMaxWidth().testTag("pack_row")) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Column(dim) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(facts, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (enabled == false) Text("Off: not searched", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if ((onAsk != null || onSync != null) && enabled != false) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (onAsk != null) {
                            TextButton(onClick = onAsk, contentPadding = PaddingValues(0.dp), modifier = Modifier.testTag("ask_document")) { Text(askLabel) }
                        }
                        if (onSync != null) {
                            TextButton(onClick = onSync, contentPadding = PaddingValues(0.dp), modifier = Modifier.testTag("sync_folder")) { Text("Sync") }
                        }
                    }
                }
            }
            if (enabled != null) {
                Switch(
                    checked = enabled,
                    onCheckedChange = onEnabled,
                    modifier = Modifier.padding(horizontal = 4.dp).semantics { contentDescription = "Search $title" }.testTag("pack_switch"),
                )
            }
            IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Actions") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                Column(Modifier.widthIn(max = 256.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    for (line in details) {
                        if (line.isNotBlank()) Text(line, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (onSync != null) DropdownMenuItem(text = { Text("Sync folder") }, onClick = { menu = false; onSync() })
                if (onNotice != null) DropdownMenuItem(text = { Text("View notice") }, onClick = { menu = false; onNotice() }, modifier = Modifier.testTag("view_notice"))
                DropdownMenuItem(text = { Text("Check integrity") }, onClick = { menu = false; onVerify() })
                DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; onRemove() })
            }
        }
    }
}

