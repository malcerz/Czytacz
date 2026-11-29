package pl.czytacz.book

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.util.zip.ZipInputStream

object EpubParser {

    fun looksLikeEpub(bytes: ByteArray): Boolean =
        String(bytes, 0, minOf(bytes.size, 128), Charsets.ISO_8859_1).contains("application/epub+zip")

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val files = HashMap<String, ByteArray>()
        var remaining = 128 * 1024 * 1024
        var entries = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                require(++entries <= 20_000) { "Za dużo wpisów EPUB" }
                if (!e.isDirectory) {
                    val entry = BookParser.readBounded(zip, remaining)
                    remaining -= entry.size
                    files[e.name.trimStart('/')] = entry
                }
            }
        }
        return files
    }

    private fun parser(bytes: ByteArray): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        setInput(ByteArrayInputStream(bytes), null)
    }

    private fun resolve(base: String, href: String): String {
        val clean = URLDecoder.decode(href.substringBefore('#'), "UTF-8")
        val parts = (if (base.isEmpty()) clean else "$base/$clean").split('/').toMutableList()
        val out = ArrayList<String>()
        for (p in parts) when (p) {
            "", "." -> {}
            ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
            else -> out += p
        }
        return out.joinToString("/")
    }

    private fun XmlPullParser.local(): String = name.substringAfter(':')

    fun parse(bytes: ByteArray, fileName: String): Book {
        val files = unzip(bytes)
        fun find(path: String): ByteArray? = files[path] ?: files.entries.firstOrNull { it.key.equals(path, true) }?.value

        // META-INF/container.xml -> the package document.
        var opfPath = files.keys.firstOrNull { it.endsWith(".opf") } ?: error("Brak pliku OPF w EPUB")
        find("META-INF/container.xml")?.let { c ->
            val p = parser(c)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.local() == "rootfile") {
                    p.getAttributeValue(null, "full-path")?.let { opfPath = it }
                    break
                }
            }
        }
        val opfDir = opfPath.substringBeforeLast('/', "")
        var title = fileName.substringBeforeLast('.')
        var author = ""
        var language = "pl"
        val manifest = HashMap<String, Pair<String, String>>() // id -> (path, media type)
        var navPath: String? = null
        var ncxId: String? = null
        val spine = ArrayList<String>()
        run {
            val p = parser(find(opfPath) ?: error("Brak $opfPath"))
            var field: String? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (p.local()) {
                        "title", "creator", "language" -> field = p.local()
                        "item" -> {
                            val id = p.getAttributeValue(null, "id") ?: continue
                            val href = p.getAttributeValue(null, "href") ?: continue
                            val type = p.getAttributeValue(null, "media-type") ?: ""
                            manifest[id] = resolve(opfDir, href) to type
                            if (p.getAttributeValue(null, "properties")?.contains("nav") == true) navPath = resolve(opfDir, href)
                        }
                        "spine" -> ncxId = p.getAttributeValue(null, "toc")
                        "itemref" -> {
                            if (p.getAttributeValue(null, "linear") != "no") p.getAttributeValue(null, "idref")?.let { spine += it }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val t = p.text.trim()
                        if (t.isNotEmpty()) when (field) {
                            "title" -> if (title == fileName.substringBeforeLast('.')) title = t
                            "creator" -> if (author.isEmpty()) author = t
                            "language" -> language = t.take(2).lowercase()
                        }
                    }
                    XmlPullParser.END_TAG -> field = null
                }
            }
        }

        // Table of contents: file path -> (title, level), first entry per file wins.
        val toc = LinkedHashMap<String, Pair<String, Int>>()
        navPath?.let { path -> find(path)?.let { readNav(it, path.substringBeforeLast('/', ""), toc) } }
        if (toc.isEmpty()) {
            val ncx = ncxId?.let { manifest[it]?.first } ?: manifest.values.firstOrNull { it.second.contains("ncx") }?.first
            ncx?.let { path -> find(path)?.let { readNcx(it, path.substringBeforeLast('/', ""), toc) } }
        }

        val chapters = ArrayList<Chapter>()
        for ((index, id) in spine.withIndex()) {
            val (path, type) = manifest[id] ?: continue
            if (!type.contains("html") && !path.endsWith("htm") && !path.endsWith("html")) continue
            val data = find(path) ?: continue
            val html = String(data, Charsets.UTF_8)
            val entry = toc[path]
            val chapter = HtmlText.toChapter(html, "Rozdział ${index + 1}", entry?.first, entry?.second ?: 0)
            if (chapter.text.isBlank()) continue
            chapters += chapter
        }
        if (chapters.isEmpty()) error("EPUB nie zawiera tekstu")
        return Book(title, author, chapters, language)
    }

    private fun readNav(bytes: ByteArray, dir: String, toc: MutableMap<String, Pair<String, Int>>) {
        val p = parser(bytes)
        var inToc = false
        var navDepth = 0
        var olDepth = 0
        var href: String? = null
        val label = StringBuilder()
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.local()) {
                    "nav" -> {
                        navDepth++
                        val type = p.getAttributeValue(null, "epub:type") ?: p.getAttributeValue(null, "type")
                        if (type == null || type.contains("toc")) inToc = toc.isEmpty()
                    }
                    "ol" -> olDepth++
                    "a" -> if (inToc) { href = p.getAttributeValue(null, "href"); label.setLength(0) }
                }
                XmlPullParser.TEXT -> if (href != null) label.append(p.text)
                XmlPullParser.END_TAG -> when (p.local()) {
                    "a" -> {
                        val h = href
                        if (h != null) {
                            val path = resolve(dir, h)
                            val t = label.toString().replace(Regex("\\s+"), " ").trim()
                            if (t.isNotEmpty() && path !in toc) toc[path] = t to (olDepth - 1).coerceAtLeast(0)
                        }
                        href = null
                    }
                    "ol" -> olDepth--
                    "nav" -> { navDepth--; if (navDepth == 0) inToc = false }
                }
            }
        }
    }

    private fun readNcx(bytes: ByteArray, dir: String, toc: MutableMap<String, Pair<String, Int>>) {
        val p = parser(bytes)
        var depth = 0
        var inLabel = false
        var label = ""
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.local()) {
                    "navPoint" -> { depth++; label = "" }
                    "text" -> inLabel = true
                    "content" -> p.getAttributeValue(null, "src")?.let {
                        val path = resolve(dir, it)
                        if (label.isNotBlank() && path !in toc) toc[path] = label.trim() to (depth - 1)
                    }
                }
                XmlPullParser.TEXT -> if (inLabel) label += p.text
                XmlPullParser.END_TAG -> when (p.local()) {
                    "navPoint" -> depth--
                    "text" -> inLabel = false
                }
            }
        }
    }
}
