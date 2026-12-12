package app.commonplace.engine

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import uniffi.commonplace_ffi.CommonplaceEngine
import uniffi.commonplace_ffi.FolderDoc
import uniffi.commonplace_ffi.ImportListener
import java.io.File
import java.security.MessageDigest

data class FileStamp(val modified: Long, val size: Long)

data class WatchedFolder(
    val packId: String,
    val treeUri: String,
    val name: String,
    val lastSyncedMs: Long = 0L,
    val files: Map<String, FileStamp> = emptyMap(),
)

sealed interface SyncOutcome {
    data class UpToDate(val fileCount: Int) : SyncOutcome
    data class Synced(val indexed: Int, val skipped: Int, val added: Int, val updated: Int, val removed: Int) : SyncOutcome
}

private data class ScannedFile(
    val relativePath: String,
    val uri: Uri,
    val name: String,
    val mimeType: String?,
    val modified: Long,
    val size: Long,
)

/** Linked SAF folders ("My documents"): persists tree URIs, detects file changes, and builds folder packs. */
object FolderSync {
    private const val STORE_NAME = "watched_folders.json"
    private const val MAX_DEPTH = 16
    private const val MAX_FILES = 500

    private val CHILD_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_SIZE,
    )

    fun load(context: Context): List<WatchedFolder> {
        val file = File(context.filesDir, STORE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val filesObj = o.optJSONObject("files")
                val files = LinkedHashMap<String, FileStamp>()
                if (filesObj != null) {
                    val keys = filesObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val st = filesObj.getJSONObject(k)
                        files[k] = FileStamp(st.optLong("m", 0L), st.optLong("s", 0L))
                    }
                }
                WatchedFolder(
                    packId = o.getString("packId"),
                    treeUri = o.getString("treeUri"),
                    name = o.getString("name"),
                    lastSyncedMs = o.optLong("lastSyncedMs", 0L),
                    files = files,
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(context: Context, folders: List<WatchedFolder>) {
        val arr = JSONArray()
        for (f in folders) {
            val filesObj = JSONObject()
            for ((path, st) in f.files) {
                filesObj.put(path, JSONObject().put("m", st.modified).put("s", st.size))
            }
            arr.put(
                JSONObject()
                    .put("packId", f.packId)
                    .put("treeUri", f.treeUri)
                    .put("name", f.name)
                    .put("lastSyncedMs", f.lastSyncedMs)
                    .put("files", filesObj),
            )
        }
        val target = File(context.filesDir, STORE_NAME)
        val tmp = File(context.filesDir, "$STORE_NAME.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(target)) {
            target.writeText(arr.toString())
            tmp.delete()
        }
    }

    fun register(context: Context, treeUri: Uri): WatchedFolder {
        try {
            context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        val uriStr = treeUri.toString()
        val packId = "folder-" + sha256Hex(uriStr).take(10)
        val name = folderDisplayName(context.contentResolver, treeUri)
        val existing = load(context).toMutableList()
        val old = existing.firstOrNull { it.packId == packId }
        val entry = WatchedFolder(
            packId = packId,
            treeUri = uriStr,
            name = name,
            lastSyncedMs = old?.lastSyncedMs ?: 0L,
            files = old?.files.orEmpty(),
        )
        existing.removeAll { it.packId == packId }
        existing.add(entry)
        save(context, existing)
        return entry
    }

    fun unregister(context: Context, packId: String) {
        val existing = load(context)
        val target = existing.firstOrNull { it.packId == packId } ?: return
        try {
            context.contentResolver.releasePersistableUriPermission(Uri.parse(target.treeUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        save(context, existing.filterNot { it.packId == packId })
    }

    /**
     * Scans `folder` for supported files. If `packExists` and no file's timestamp or size changed, returns
     * `UpToDate` without re-indexing. Otherwise extracts text and atomically replaces the folder pack.
     */
    fun sync(
        context: Context,
        engine: CommonplaceEngine,
        folder: WatchedFolder,
        packExists: Boolean,
        onReading: (done: Int, total: Int, path: String) -> Unit,
        listener: ImportListener,
    ): SyncOutcome {
        val cr = context.contentResolver
        val treeUri = Uri.parse(folder.treeUri)
        val scanned = scanTree(cr, treeUri)
        val currentStamps = LinkedHashMap<String, FileStamp>(scanned.size)
        for (f in scanned) currentStamps[f.relativePath] = FileStamp(f.modified, f.size)

        if (packExists && currentStamps == folder.files) {
            return SyncOutcome.UpToDate(currentStamps.size)
        }

        val added = currentStamps.keys.count { it !in folder.files }
        val removed = folder.files.keys.count { it !in currentStamps }
        val updated = currentStamps.entries.count { (k, v) -> folder.files[k]?.let { it != v } == true }

        val docs = ArrayList<FolderDoc>(scanned.size)
        var skipped = 0
        scanned.forEachIndexed { idx, f ->
            onReading(idx + 1, scanned.size, f.relativePath)
            if (f.size > DocumentText.MAX_BYTES) {
                skipped++
                return@forEachIndexed
            }
            val pages = runCatching { DocumentText.extractPages(cr, f.uri, f.name, f.mimeType) }.getOrNull()
            if (pages.isNullOrEmpty() || pages.all { it.isBlank() }) {
                skipped++
                return@forEachIndexed
            }
            val title = f.relativePath.substringBeforeLast('.').ifBlank { f.relativePath }
            docs.add(FolderDoc(title = title, pages = pages))
        }

        require(docs.isNotEmpty()) {
            if (scanned.isEmpty()) "No supported files (.pdf, .epub, .html, .md, .txt) found in ${folder.name}."
            else "No readable text found in ${folder.name}."
        }

        engine.syncFolder(folder.packId, folder.name, docs, listener)

        val updatedFolder = folder.copy(lastSyncedMs = System.currentTimeMillis(), files = currentStamps)
        val all = load(context).toMutableList()
        all.removeAll { it.packId == folder.packId }
        all.add(updatedFolder)
        save(context, all)

        return SyncOutcome.Synced(indexed = docs.size, skipped = skipped, added = added, updated = updated, removed = removed)
    }

    private fun folderDisplayName(cr: ContentResolver, treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return "Linked folder"
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val queried = runCatching {
            cr.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        return docId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Linked folder" }
    }

    private fun scanTree(cr: ContentResolver, treeUri: Uri): List<ScannedFile> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val out = ArrayList<ScannedFile>()

        fun walk(parentDocId: String, prefix: String, depth: Int) {
            if (depth > MAX_DEPTH || out.size >= MAX_FILES) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val dirs = ArrayList<Pair<String, String>>()
            cr.query(childrenUri, CHILD_PROJECTION, null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < MAX_FILES) {
                    val docId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith('.')) continue
                    val mime = c.getString(2)
                    val modified = if (c.isNull(3)) 0L else c.getLong(3)
                    val size = if (c.isNull(4)) 0L else c.getLong(4)
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        dirs.add(docId to rel)
                    } else if (DocumentText.isSupportedFile(name, mime)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out.add(ScannedFile(rel, docUri, name, mime, modified, size))
                    }
                }
            }
            for ((dirId, dirRel) in dirs) {
                walk(dirId, dirRel, depth + 1)
            }
        }

        walk(rootId, "", 0)
        out.sortBy { it.relativePath.lowercase() }
        return out
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
