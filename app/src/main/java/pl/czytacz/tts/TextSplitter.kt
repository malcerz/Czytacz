package pl.czytacz.tts

/** A piece of chapter text to be spoken: [start, end) in the chapter's text. */
data class Chunk(val start: Int, val end: Int, val text: String)

/** A word of a chunk, [start, end) relative to the chunk text. */
data class WordSpan(val start: Int, val end: Int)

object TextSplitter {
    private val sentenceEnd = setOf('.', '!', '?', '…', ';')
    private val closers = setOf('"', '”', '»', '\'', ')', ']', '’')

    /**
     * Splits [text] from [from] into sentence-sized chunks of at most [maxLen] characters,
     * never crossing a paragraph break.
     */
    fun split(text: String, from: Int, maxLen: Int): List<Chunk> {
        require(maxLen > 0)
        val out = ArrayList<Chunk>()
        var i = from.coerceIn(0, text.length)
        if (i == text.length) return out
        // Start at the beginning of the word containing `from`.
        while (i > 0 && !text[i - 1].isWhitespace()) i--
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            var j = i
            var lastSoft = -1   // after , : – —
            var lastSpace = -1
            var end = -1
            while (j < text.length) {
                val c = text[j]
                if (c == '\n') { end = j; break }
                if (c in sentenceEnd) {
                    var k = j + 1
                    while (k < text.length && (text[k] in sentenceEnd || text[k] in closers)) k++
                    if (k >= text.length || text[k].isWhitespace()) {
                        // Abbreviations like "np." or initials "J." are not sentence ends when followed by lowercase.
                        val nextWordStart = (k until text.length).firstOrNull { !text[it].isWhitespace() }
                        val lowerNext = nextWordStart != null && text[nextWordStart].isLowerCase() && c == '.'
                        if (!lowerNext && j - i >= 2) { end = k; break }
                    }
                }
                if (c == ',' || c == ':' || c == '–' || c == '—') lastSoft = j + 1
                if (c == ' ') lastSpace = j
                if (j - i >= maxLen) {
                    end = when {
                        lastSoft > i + maxLen / 3 -> lastSoft
                        lastSpace > i -> lastSpace
                        else -> j
                    }
                    break
                }
                j++
            }
            if (end < 0) end = text.length
            val piece = text.substring(i, end).trim()
            if (piece.any { it.isLetterOrDigit() }) out += Chunk(i, i + text.substring(i, end).trimEnd().length, piece)
            i = end
        }
        return out
    }

    /** Words of [text]: runs of non-whitespace. */
    fun words(text: String): List<WordSpan> {
        val out = ArrayList<WordSpan>()
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            val s = i
            while (i < text.length && !text[i].isWhitespace()) i++
            out += WordSpan(s, i)
        }
        return out
    }
}
