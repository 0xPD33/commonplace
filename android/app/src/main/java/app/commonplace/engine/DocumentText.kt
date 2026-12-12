package app.commonplace.engine

import android.content.ContentResolver
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import android.util.Xml
import androidx.annotation.RequiresApi
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipInputStream

/** Text of a document the user adds to "My documents", one string per page or chapter. */
object DocumentText {
    /** Larger files (or uncompressed EPUB text) are refused before they are read. */
    const val MAX_BYTES = 50L * 1024 * 1024
    private const val TOO_LARGE = "The file is larger than 50 MB."

    private val DROP_BLOCKS = Regex(
        "<(head|script|style|noscript|svg)\\b[^>]*>[\\s\\S]*?</\\1>|<!--[\\s\\S]*?-->",
        RegexOption.IGNORE_CASE,
    )
    private val BLOCK_TAGS = Regex(
        "</?(?:p|div|section|article|main|aside|header|footer|blockquote|pre|h[1-6]|li|tr|dt|dd|hr|table|ul|ol)\\b[^>]*>",
        RegexOption.IGNORE_CASE,
    )
    private val BR_TAG = Regex("<br\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val ANY_TAG = Regex("<[^>]+>")
    private val ENTITY = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
    private val HORIZ_SPACE = Regex("[ \\t\\r\\u00A0]+")
    private val MULTI_BLANK = Regex("\\n{3,}")

    /** The platform PDF text API: Android 15, or Android 12 to 14 with SDK extension 13. */
    val pdfSupported: Boolean
        get() = Build.VERSION.SDK_INT >= 35 || (Build.VERSION.SDK_INT >= 31 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13)

    fun isPdf(name: String, mimeType: String?): Boolean =
        mimeType == "application/pdf" || name.endsWith(".pdf", ignoreCase = true)

    fun isEpub(name: String, mimeType: String?): Boolean =
        mimeType == "application/epub+zip" || name.endsWith(".epub", ignoreCase = true)

    fun isHtml(name: String, mimeType: String?): Boolean =
        mimeType == "text/html" || mimeType == "application/xhtml+xml" ||
            name.endsWith(".html", ignoreCase = true) || name.endsWith(".htm", ignoreCase = true) || name.endsWith(".xhtml", ignoreCase = true)

    fun isPlainText(name: String, mimeType: String?): Boolean =
        mimeType == "text/plain" || mimeType == "text/markdown" ||
            name.endsWith(".txt", ignoreCase = true) || name.endsWith(".md", ignoreCase = true) || name.endsWith(".markdown", ignoreCase = true)

    fun isSupportedFile(name: String, mimeType: String?): Boolean =
        (isPdf(name, mimeType) && pdfSupported) || isEpub(name, mimeType) || isHtml(name, mimeType) || isPlainText(name, mimeType)

    /** Extract pages from any supported document URI. */
    fun extractPages(cr: ContentResolver, uri: Uri, name: String, mimeType: String? = cr.getType(uri)): List<String> = when {
        isPdf(name, mimeType) -> {
            require(pdfSupported) { "PDF import needs Android 15 or later." }
            val fd = cr.openFileDescriptor(uri, "r") ?: error("Could not open $name.")
            fd.use { pdfPages(it) }
        }
        isEpub(name, mimeType) -> {
            val input = cr.openInputStream(uri) ?: error("Could not open $name.")
            input.use { epubPages(it) }
        }
        isHtml(name, mimeType) -> {
            val input = cr.openInputStream(uri) ?: error("Could not open $name.")
            input.use { htmlPages(it) }
        }
        else -> {
            val input = cr.openInputStream(uri) ?: error("Could not open $name.")
            input.use { textPages(it) }
        }
    }

    /** Pages of a PDF with a text layer. A page without text gives an empty string. */
    fun pdfPages(fd: ParcelFileDescriptor): List<String> {
        require(fd.statSize <= MAX_BYTES) { TOO_LARGE }
        check(pdfSupported) { "PDF import needs Android 15 or later" }
        return if (Build.VERSION.SDK_INT >= 35) renderer(fd) else preVRenderer(fd)
    }

    @RequiresApi(35)
    private fun renderer(fd: ParcelFileDescriptor): List<String> = PdfRenderer(fd).use { r ->
        List(r.pageCount) { i -> r.openPage(i).use { p -> p.textContents.joinToString("\n") { it.text } } }
    }

    // The pre-V class has the same shape as PdfRenderer but no shared interface.
    @RequiresApi(31)
    private fun preVRenderer(fd: ParcelFileDescriptor): List<String> = PdfRendererPreV(fd).use { r ->
        List(r.pageCount) { i -> r.openPage(i).use { p -> p.textContents.joinToString("\n") { it.text } } }
    }

    /** UTF-8 text. A form feed starts a new page; without one the file is a single page. */
    fun textPages(input: InputStream): List<String> = readLimited(input).toString(Charsets.UTF_8.name()).split('\u000C')

    /** HTML or XHTML document converted to clean paragraphs. */
    fun htmlPages(input: InputStream): List<String> {
        val text = htmlToText(readLimited(input).toString(Charsets.UTF_8.name()))
        return if (text.isBlank()) emptyList() else listOf(text)
    }

    /** Chapters of an EPUB in spine order, one string per non-empty chapter. */
    fun epubPages(input: InputStream): List<String> {
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        val buf = ByteArray(32 * 1024)
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.replace('\\', '/').trimStart('/')
                if (!entry.isDirectory && isEpubTextEntry(name)) {
                    val out = ByteArrayOutputStream()
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BYTES) { TOO_LARGE }
                        out.write(buf, 0, n)
                    }
                    entries[name] = out.toByteArray()
                }
                zip.closeEntry()
            }
        }
        if (entries.isEmpty()) return emptyList()

        val spinePaths = parseEpubSpine(entries)
        val ordered = if (spinePaths.isNotEmpty()) {
            spinePaths.mapNotNull { entries[it] }
        } else {
            entries.entries
                .filter { (k, _) -> k.endsWith(".xhtml", true) || k.endsWith(".html", true) || k.endsWith(".htm", true) }
                .sortedBy { it.key }
                .map { it.value }
        }
        return ordered.mapNotNull { bytes ->
            htmlToText(bytes.toString(Charsets.UTF_8)).takeIf { it.isNotBlank() }
        }
    }

    private fun isEpubTextEntry(path: String): Boolean {
        val lower = path.lowercase()
        return lower == "meta-inf/container.xml" ||
            lower.endsWith(".opf") ||
            lower.endsWith(".xhtml") ||
            lower.endsWith(".html") ||
            lower.endsWith(".htm")
    }

    private fun parseEpubSpine(entries: Map<String, ByteArray>): List<String> {
        val container = entries["META-INF/container.xml"] ?: entries.entries.firstOrNull { it.key.equals("meta-inf/container.xml", true) }?.value
        val opfPath = container?.let(::parseContainerOpfPath)
            ?: entries.keys.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
            ?: return emptyList()
        val opfBytes = entries[opfPath] ?: return emptyList()
        val opfDir = opfPath.substringBeforeLast('/', "")

        val manifest = HashMap<String, String>()
        val spine = ArrayList<String>()
        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(ByteArrayInputStream(opfBytes), "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val tag = parser.name.substringAfterLast(':')
                    if (tag == "item") {
                        val id = parser.getAttributeValue(null, "id")
                        val href = parser.getAttributeValue(null, "href")
                        if (!id.isNullOrBlank() && !href.isNullOrBlank()) {
                            manifest[id] = resolveZipPath(opfDir, href)
                        }
                    } else if (tag == "itemref") {
                        val idref = parser.getAttributeValue(null, "idref")
                        if (!idref.isNullOrBlank()) manifest[idref]?.let(spine::add)
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
        }
        return spine
    }

    private fun parseContainerOpfPath(bytes: ByteArray): String? = runCatching {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name.substringAfterLast(':') == "rootfile") {
                val path = parser.getAttributeValue(null, "full-path")
                if (!path.isNullOrBlank()) return@runCatching path.trimStart('/')
            }
            event = parser.next()
        }
        null
    }.getOrNull()

    private fun resolveZipPath(baseDir: String, href: String): String {
        val cleanHref = runCatching { URLDecoder.decode(href.substringBefore('#'), "UTF-8") }.getOrDefault(href.substringBefore('#'))
        val combined = if (baseDir.isEmpty()) cleanHref else "$baseDir/$cleanHref"
        val parts = ArrayList<String>()
        for (seg in combined.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    internal fun htmlToText(html: String): String {
        var s = DROP_BLOCKS.replace(html, " ")
        s = BR_TAG.replace(s, "\n")
        s = BLOCK_TAGS.replace(s, "\n\n")
        s = ANY_TAG.replace(s, "")
        s = decodeEntities(s)
        val cleaned = s.lines().joinToString("\n") { line -> HORIZ_SPACE.replace(line, " ").trim() }
        return MULTI_BLANK.replace(cleaned, "\n\n").trim()
    }

    private fun decodeEntities(text: String): String = ENTITY.replace(text) { m ->
        val code = m.groupValues[1]
        when {
            code.startsWith("#x", ignoreCase = true) ->
                code.drop(2).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
            code.startsWith("#") ->
                code.drop(1).toIntOrNull()?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
            else -> when (code) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                "ndash" -> "–"
                "mdash" -> "—"
                "hellip" -> "…"
                "lsquo" -> "‘"
                "rsquo" -> "’"
                "ldquo" -> "“"
                "rdquo" -> "”"
                else -> m.value
            }
        }
    }

    private fun readLimited(input: InputStream): ByteArrayOutputStream {
        // A sender's provider need not report a size, so the limit holds while reading too.
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            require(out.size() <= MAX_BYTES) { TOO_LARGE }
        }
        return out
    }
}
