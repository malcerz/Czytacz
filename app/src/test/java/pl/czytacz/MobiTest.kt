package pl.czytacz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.czytacz.book.BookParser
import pl.czytacz.book.MobiParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class MobiTest {
    @Test
    fun palmDocBackReferenceAndSpacePairs() {
        // "abc" literals, then copy distance 3 length 6, then ' ' + 'A' as one byte.
        val src = byteArrayOf('a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 0x80.toByte(), 27, 0xC1.toByte())
        assertEquals("abcabcabc A", String(MobiParser.palmDoc(src), Charsets.ISO_8859_1))
    }

    /** PalmDOC "compression" using only literal runs (type 1..8 escapes for bytes >= 0x80). */
    private fun literalPalmDoc(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            if (b in 0x09..0x7F || b == 0) { out.write(b); i++ } else {
                val n = minOf(8, data.size - i)
                out.write(n); out.write(data, i, n); i += n
            }
        }
        return out.toByteArray()
    }

    private fun buildMobi(html: String, title: String): ByteArray {
        val text = html.toByteArray(Charsets.UTF_8)
        val chunks = text.toList().chunked(4096).map { it.toByteArray() }
        // Trailing multibyte entry (flag bit 0): one byte saying 0 extra bytes.
        val records = chunks.map { literalPalmDoc(it) + byteArrayOf(0) }
        val exthTitle = title.toByteArray(Charsets.UTF_8)
        val exth = ByteBuffer.allocate(12 + 8 + exthTitle.size).apply {
            put("EXTH".toByteArray()); putInt(12 + 8 + exthTitle.size); putInt(1)
            putInt(503); putInt(8 + exthTitle.size); put(exthTitle)
        }.array()
        val headerLen = 0xE8
        val r0 = ByteBuffer.allocate(16 + headerLen + exth.size).apply {
            putShort(0, 2); putInt(4, text.size); putShort(8, records.size.toShort()); putShort(10, 4096); putShort(12, 0)
            put(16, "MOBI".toByteArray()); putInt(20, headerLen); putInt(24, 2); putInt(28, 65001); putInt(0x24, 6)
            putInt(0x80, 0x40); putShort(0xF2, 1)
            put(16 + headerLen, exth)
        }.array()
        val all = listOf(r0) + records
        val headerSize = 78 + all.size * 8 + 2
        val out = ByteBuffer.allocate(headerSize + all.sumOf { it.size })
        out.put("test".toByteArray()); out.position(60); out.put("BOOKMOBI".toByteArray())
        out.position(76); out.putShort(all.size.toShort())
        var off = headerSize
        all.forEachIndexed { i, r -> out.putInt(off); out.putInt(i); off += r.size }
        out.position(headerSize)
        all.forEach { out.put(it) }
        return out.array()
    }

    @Test
    fun parsesMobiChaptersAndPolishText() {
        val body = (1..400).joinToString("") { "<p>Zażółć gęślą jaźń, akapit $it.</p>" }
        val html = "<html><head><guide></guide></head><body><h1>Rozdział pierwszy</h1>$body" +
            "<mbp:pagebreak/><h2>Rozdział drugi</h2><p>Koniec &amp; kropka.</p></body></html>"
        val book = BookParser.parse("ksiazka.mobi", buildMobi(html, "Tytuł próbny"))
        assertEquals("Tytuł próbny", book.title)
        assertEquals(2, book.chapters.size)
        assertEquals("Rozdział pierwszy", book.chapters[0].title)
        assertTrue(book.chapters[0].text.contains("Zażółć gęślą jaźń, akapit 400."))
        assertEquals("Rozdział drugi\nKoniec & kropka.", book.chapters[1].text)
    }
}
