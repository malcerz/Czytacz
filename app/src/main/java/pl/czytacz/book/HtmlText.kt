package pl.czytacz.book

/**
 * Turns (X)HTML into chapter text: block elements end paragraphs, scripts and styles are dropped,
 * entities are decoded. A small hand-written scanner, tolerant of the sloppy markup common in e-books.
 */
object HtmlText {
    private val blockTags = setOf(
        "p", "div", "br", "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr", "blockquote", "section",
        "article", "header", "footer", "hr", "dt", "dd", "pre", "table", "ul", "ol", "figure", "figcaption",
    )
    private val skipTags = setOf("script", "style", "head", "title", "svg", "math", "nav", "guide")

    fun toChapter(html: String, fallbackTitle: String, titleHint: String? = null, level: Int = 0): Chapter {
        val b = ChapterBuilder()
        var heading: StringBuilder? = null
        var skipDepth = 0
        var skipName = ""
        var i = 0
        val n = html.length
        val text = StringBuilder()
        fun flushText() {
            if (text.isEmpty()) return
            val s = decodeEntities(text.toString())
            text.setLength(0)
            if (skipDepth > 0) return
            heading?.append(s)
            b.text(s)
        }
        while (i < n) {
            val c = html[i]
            if (c == '<') {
                if (html.startsWith("<!--", i)) {
                    val end = html.indexOf("-->", i + 4)
                    i = if (end < 0) n else end + 3
                    continue
                }
                var end = i + 1
                var quote: Char? = null
                while (end < n) {
                    val ch = html[end]
                    if (quote != null) { if (ch == quote) quote = null }
                    else if (ch == '\'' || ch == '"') quote = ch
                    else if (ch == '>') break
                    end++
                }
                if (end == n) { text.append(html.substring(i)); break }
                flushText()
                val raw = html.substring(i + 1, end).trim()
                i = end + 1
                if (raw.startsWith("!") || raw.startsWith("?")) continue
                val closing = raw.startsWith("/")
                val name = raw.removePrefix("/").takeWhile { !it.isWhitespace() && it != '/' && it != '>' }
                    .substringAfter(':').lowercase()
                if (name in skipTags) {
                    if (!closing && !raw.endsWith("/")) {
                        if (skipDepth == 0) skipName = name
                        if (name == skipName) skipDepth++
                    } else if (closing && name == skipName && skipDepth > 0) skipDepth--
                    continue
                }
                if (skipDepth > 0) continue
                if (name.length == 2 && name[0] == 'h' && name[1].isDigit()) {
                    if (!closing) {
                        b.endParagraph(); heading = StringBuilder()
                    } else {
                        val h = heading?.toString()?.trim().orEmpty()
                        if (b.title == null && h.isNotEmpty() && b.isEmptyBesides(h)) {
                            b.title = h
                            b.resetPending()
                        } else b.endParagraph()
                        heading = null
                    }
                    continue
                }
                if (name in blockTags) b.endParagraph()
                if (name == "img" && !closing) {
                    val alt = Regex("""alt\s*=\s*["']([^"']*)["']""").find(raw)?.groupValues?.get(1)
                    if (!alt.isNullOrBlank()) { b.endParagraph(); b.text("[$alt]"); b.endParagraph() }
                }
            } else {
                text.append(c)
                i++
            }
        }
        flushText()
        return b.build(titleHint ?: fallbackTitle, level)
    }

    private val named = mapOf(
        "nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "mdash" to "—", "ndash" to "–", "hellip" to "…", "laquo" to "«", "raquo" to "»", "bdquo" to "„",
        "rdquo" to "”", "ldquo" to "“", "lsquo" to "‘", "rsquo" to "’", "shy" to "", "copy" to "©",
        "aogon" to "ą", "Aogon" to "Ą", "cacute" to "ć", "Cacute" to "Ć",
        "eogon" to "ę", "Eogon" to "Ę", "lstrok" to "ł", "Lstrok" to "Ł",
        "nacute" to "ń", "Nacute" to "Ń", "sacute" to "ś", "Sacute" to "Ś",
        "zacute" to "ź", "Zacute" to "Ź", "zdot" to "ż", "Zdot" to "Ż",
        "oacute" to "ó", "Oacute" to "Ó", "middot" to "·", "bull" to "•", "deg" to "°", "times" to "×",
    )

    fun decodeEntities(s: String): String {
        if (s.indexOf('&') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '&') {
                val semi = s.indexOf(';', i + 1)
                if (semi in (i + 2)..(i + 10)) {
                    val ent = s.substring(i + 1, semi)
                    val rep = when {
                        ent.startsWith("#x") || ent.startsWith("#X") -> ent.substring(2).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) && it !in 0xD800..0xDFFF }?.let { String(Character.toChars(it)) }
                        ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.takeIf { Character.isValidCodePoint(it) && it !in 0xD800..0xDFFF }?.let { String(Character.toChars(it)) }
                        else -> named[ent]
                    }
                    if (rep != null) { sb.append(rep); i = semi + 1; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }
}

/** Helpers used while scanning headings. */
internal fun ChapterBuilder.isEmptyBesides(@Suppress("UNUSED_PARAMETER") pending: String): Boolean = isBodyEmpty()
