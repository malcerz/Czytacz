package pl.czytacz.book

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object TxtParser {

    /** UTF-8 (with or without BOM), UTF-16 by BOM, else the Polish code page that fits better. */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, Charsets.UTF_16LE).drop(1)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, Charsets.UTF_16BE).drop(1)
        try {
            return Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
        }
        val candidates = listOf("windows-1250", "ISO-8859-2", "IBM852")
        return candidates.map { String(bytes, Charset.forName(it)) }
            .maxBy { s -> s.count { it in "ąćęłńóśźżĄĆĘŁŃÓŚŹŻ" } }
    }

    private val chapterHeading = Regex(
        """^\s*(rozdział|rozdzial|chapter|część|czesc|księga|ksiega|prolog|epilog)(?=\s|$|[.:]).{0,60}$""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(bytes: ByteArray, name: String): Book {
        val text = decode(bytes).replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.split('\n')
        // Paragraphs: blank-line separated when the file uses blank lines, else one per line.
        val blankSeparated = lines.count { it.isBlank() } > lines.size / 5
        val chapters = mutableListOf<Chapter>()
        var current = ChapterBuilder()
        var index = 1
        fun flush() {
            if (!current.isEmpty()) chapters += current.build("Część $index")
            index++
            current = ChapterBuilder()
        }
        for (raw in lines) {
            val line = raw.trimEnd()
            if (line.isBlank()) {
                current.endParagraph(); continue
            }
            if (chapterHeading.matches(line)) {
                flush()
                current.title = line.trim()
                continue
            }
            if (!blankSeparated || raw.startsWith("  ") || raw.startsWith("\t")) current.endParagraph()
            current.text(line); current.text(" ")
        }
        flush()
        // Very long single chapters are split so that pagination stays quick.
        val split = chapters.flatMap { splitLong(it) }
        return Book(name.substringBeforeLast('.'), "", split.ifEmpty { listOf(Chapter(name, "", false)) })
    }

    private fun splitLong(ch: Chapter, max: Int = 60_000): List<Chapter> {
        if (ch.text.length <= max) return listOf(ch)
        val out = mutableListOf<Chapter>()
        var start = 0
        var part = 1
        while (start < ch.text.length) {
            var end = minOf(ch.text.length, start + max)
            if (end < ch.text.length) {
                val nl = ch.text.lastIndexOf('\n', end)
                if (nl > start) end = nl
            }
            val body = ch.text.substring(start, end).trim('\n')
            out += Chapter(if (part == 1) ch.title else "${ch.title} ($part)", body, ch.hasTitle && part == 1, ch.level)
            start = end
            part++
        }
        return out
    }
}
