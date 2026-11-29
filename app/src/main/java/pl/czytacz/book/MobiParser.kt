package pl.czytacz.book

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * MOBI / AZW / AZW3 (KF8) and plain PalmDOC books, written from the public format description
 * (MobileRead wiki). Supports PalmDOC LZ77 and HUFF/CDIC compression; DRM-protected books are refused.
 * Chapters are split at MOBI page breaks, or at the HTML files of a KF8 book.
 */
object MobiParser {

    fun looksLikeMobi(bytes: ByteArray): Boolean {
        if (bytes.size < 78) return false
        val type = String(bytes, 60, 8, Charsets.ISO_8859_1)
        return type == "BOOKMOBI" || type == "TEXtREAd"
    }

    private class Pdb(val data: ByteArray) {
        val offsets: IntArray
        init {
            require(data.size >= 78) { "Uszkodzony nagłówek MOBI" }
            val n = u16(data, 76)
            require(n > 0 && 78 + n * 8 <= data.size) { "Uszkodzona tabela rekordów MOBI" }
            offsets = IntArray(n) { u32(data, 78 + it * 8).toInt() }
            require(offsets.withIndex().all { (i, off) -> off in (78 + n * 8)..data.size && (i == 0 || off >= offsets[i - 1]) }) { "Nieprawidłowe położenie rekordów MOBI" }
        }
        val count get() = offsets.size
        fun record(i: Int): ByteArray {
            val start = offsets[i]
            val end = if (i + 1 < offsets.size) offsets[i + 1] else data.size
            return data.copyOfRange(start, end.coerceAtLeast(start))
        }
    }

    fun parse(bytes: ByteArray, fileName: String): Book {
        val pdb = Pdb(bytes)
        require(pdb.count > 1) { "Pusty plik MOBI" }
        val base = 0
        val r0 = pdb.record(0)
        var title = fileName.substringBeforeLast('.')
        var author = ""
        var language = "pl"

        fun header(rec: ByteArray): Map<Int, ByteArray> {
            val exth = HashMap<Int, ByteArray>()
            if (rec.size < 0x18 || String(rec, 16, 4, Charsets.ISO_8859_1) != "MOBI") return exth
            val headerLen = u32(rec, 20).toInt()
            if (rec.size >= 0x84 && (u32(rec, 0x80) and 0x40L) != 0L) {
                var p = 16 + headerLen
                if (p + 12 <= rec.size && String(rec, p, 4, Charsets.ISO_8859_1) == "EXTH") {
                    val n = u32(rec, p + 8).toInt()
                    p += 12
                    repeat(n) {
                        if (p + 8 > rec.size) return exth
                        val type = u32(rec, p).toInt()
                        val len = u32(rec, p + 4).toInt()
                        if (len < 8 || p + len > rec.size) return exth
                        exth.putIfAbsent(type, rec.copyOfRange(p + 8, p + len))
                        p += len
                    }
                }
            }
            return exth
        }

        val isMobi = r0.size >= 0x18 && String(r0, 16, 4, Charsets.ISO_8859_1) == "MOBI"
        val exth = header(r0)
        // A combined MOBI6 + KF8 file: the old part carries plain HTML with page breaks, so read
        // that; a KF8-only file has version 8 in its single header.
        val encoding = if (isMobi && u32(r0, 28) == 65001L) Charsets.UTF_8 else Charset.forName("windows-1252")
        fun str(b: ByteArray?) = b?.let { String(it, encoding).trim() }?.takeIf { it.isNotEmpty() }
        str(exth[100])?.let { author = it }
        str(exth[503])?.let { title = it } ?: run {
            if (isMobi && r0.size >= 0x5C) {
                val off = u32(r0, 0x54).toInt(); val len = u32(r0, 0x58).toInt()
                if (len > 0 && off + len <= r0.size) str(r0.copyOfRange(off, off + len))?.let { title = it }
            }
        }
        str(exth[524])?.let { language = it.take(2).lowercase() }

        require(r0.size >= 16) { "Niepełny nagłówek MOBI" }
        val compression = u16(r0, 0)
        val textRecords = u16(r0, 8)
        require(textRecords in 1 until pdb.count) { "Niepełne rekordy tekstowe MOBI" }
        if (u16(r0, 12) != 0) error("Książka jest zabezpieczona DRM i nie da się jej otworzyć")
        var extraFlags = 0
        if (isMobi) {
            val headerLen = u32(r0, 20).toInt()
            if (headerLen >= 0xE4 && r0.size >= 0xF4 && u32(r0, 0x68) >= 5) extraFlags = u16(r0, 0xF2)
            // Some writers omit the minimum-reader version while still supplying valid flags.
            if (headerLen >= 0xE4 && r0.size >= 0xF4 && u32(r0, 0x68) == 0L && u32(r0, 0x24) >= 5) extraFlags = u16(r0, 0xF2)
        }
        val version = if (isMobi) u32(r0, 0x24).toInt() else 0
        val huff = if (compression == 17480) {
            val first = u32(r0, 0x70).toInt(); val count = u32(r0, 0x74).toInt()
            require(first in 1 until pdb.count && count in 2..(pdb.count - first)) { "Nieprawidłowy słownik HUFF/CDIC" }
            HuffCdic(pdb.record(base + first), (1 until count).map { pdb.record(base + first + it) })
        } else null

        val declared = u32(r0, 4)
        require(declared <= MAX_TEXT) { "Tekst MOBI przekracza limit rozmiaru" }
        val out = ByteArrayOutputStream(declared.toInt().coerceAtMost(1024 * 1024))
        for (i in 1..textRecords) {
            if (base + i >= pdb.count) break
            var rec = pdb.record(base + i)
            rec = rec.copyOf(rec.size - trailingSize(rec, extraFlags))
            val plain = when (compression) {
                1 -> rec
                2 -> palmDoc(rec)
                17480 -> huff!!.unpack(rec)
                else -> error("Nieznana kompresja MOBI: $compression")
            }
            require(plain.size <= MAX_TEXT - out.size()) { "Tekst MOBI przekracza limit rozmiaru" }
            out.write(plain)
        }
        val raw = out.toByteArray()
        val content = if (declared in 1L..raw.size.toLong()) raw.copyOf(declared.toInt()) else raw
        val text = String(content, encoding)

        if (!isMobi) return TxtParser.parse(content, fileName).copy(title = title)

        val parts = if (version >= 8) {
            val reconstructed = Kf8Text.reconstruct(content, r0, pdb.count, pdb::record)
            reconstructed?.map { String(it, encoding) }
                ?: splitBefore(String(Kf8Text.mainFlow(content, r0, pdb.count, pdb::record), encoding), Regex("<html[\\s>]", RegexOption.IGNORE_CASE))
        } else {
            text.split(Regex("<(?:[a-zA-Z0-9_-]+:)?pagebreak\\b[^>]*>", RegexOption.IGNORE_CASE))
        }
        val chapters = ArrayList<Chapter>()
        for (part in parts) {
            val chapter = HtmlText.toChapter(part, "Część ${chapters.size + 1}")
            if (chapter.text.isNotBlank()) chapters += chapter
        }
        if (chapters.isEmpty()) error("Plik MOBI nie zawiera tekstu")
        return Book(title, author, chapters, language)
    }

    private fun splitBefore(text: String, re: Regex): List<String> {
        val starts = re.findAll(text).map { it.range.first }.toMutableList()
        if (starts.isEmpty() || starts[0] != 0) starts.add(0, 0)
        return starts.mapIndexed { i, s -> text.substring(s, if (i + 1 < starts.size) starts[i + 1] else text.length) }
    }

    /** Bytes appended to a text record (multibyte overlap and indexing data) that are not text. */
    internal fun trailingSize(rec: ByteArray, flags: Int): Int {
        var num = 0
        var f = flags shr 1
        while (f != 0) {
            if (f and 1 != 0) {
                val end = rec.size - num
                var v = 0
                for (j in maxOf(0, end - 4) until end) {
                    val b = rec[j].toInt() and 0xFF
                    if (b and 0x80 != 0) v = 0
                    v = (v shl 7) or (b and 0x7F)
                }
                num += v
            }
            f = f shr 1
        }
        if (flags and 1 != 0 && rec.size - num - 1 >= 0) num += (rec[rec.size - num - 1].toInt() and 3) + 1
        return num.coerceIn(0, rec.size)
    }

    /** PalmDOC LZ77. */
    internal fun palmDoc(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var buf = ByteArray((src.size.toLong() * 3 + 16).coerceAtMost(65536).toInt())
        var o = 0
        fun put(b: Int) {
            require(o < MAX_TEXT) { "Rekord MOBI jest zbyt duży" }
            if (o == buf.size) buf = buf.copyOf((buf.size * 2).coerceAtMost(MAX_TEXT))
            buf[o++] = b.toByte()
        }
        var i = 0
        while (i < src.size) {
            val c = src[i++].toInt() and 0xFF
            when {
                c in 1..8 -> { require(c <= src.size - i) { "Niepełny rekord PalmDOC" }; repeat(c) { put(src[i++].toInt()) } }
                c < 0x80 -> put(c)
                c >= 0xC0 -> { put(' '.code); put(c xor 0x80) }
                else -> {
                    require(i < src.size) { "Niepełny rekord PalmDOC" }
                    val v = (c shl 8) or (src[i++].toInt() and 0xFF)
                    val dist = (v shr 3) and 0x7FF
                    val len = (v and 7) + 3
                    require(dist in 1..o) { "Nieprawidłowe odwołanie PalmDOC" }
                    repeat(len) { put(buf[o - dist].toInt()) }
                }
            }
        }
        out.write(buf, 0, o)
        return out.toByteArray()
    }

    /** Mobipocket HUFF/CDIC decompression. */
    private class HuffCdic(huff: ByteArray, cdics: List<ByteArray>) {
        private val d1Len = IntArray(256)
        private val d1Term = BooleanArray(256)
        private val d1Max = LongArray(256)
        private val minCode = LongArray(33)
        private val maxCode = LongArray(33)
        private val dict = ArrayList<ByteArray?>()
        private val done = ArrayList<Boolean>()

        init {
            require(String(huff, 0, 4, Charsets.ISO_8859_1) == "HUFF") { "Uszkodzony rekord HUFF" }
            val off1 = u32(huff, 8).toInt(); val off2 = u32(huff, 12).toInt()
            for (k in 0 until 256) {
                val v = u32(huff, off1 + k * 4)
                val len = (v and 0x1F).toInt()
                d1Len[k] = len
                d1Term[k] = v and 0x80L != 0L
                d1Max[k] = (((v ushr 8) + 1) shl (32 - len)) - 1
            }
            for (len in 1..32) {
                minCode[len] = u32(huff, off2 + (len - 1) * 8) shl (32 - len)
                maxCode[len] = ((u32(huff, off2 + (len - 1) * 8 + 4) + 1) shl (32 - len)) - 1
            }
            for (cdic in cdics) {
                val phrases = u32(cdic, 8).toInt(); val bits = u32(cdic, 12).toInt()
                require(cdic.size >= 16 && String(cdic, 0, 4, Charsets.ISO_8859_1) == "CDIC" && bits in 1..16 && phrases in dict.size..1_000_000) { "Uszkodzony słownik CDIC" }
                val n = minOf(1 shl bits, phrases - dict.size)
                for (k in 0 until n) {
                    val off = u16(cdic, 16 + k * 2)
                    val blen = u16(cdic, 16 + off)
                    dict += cdic.copyOfRange(18 + off, 18 + off + (blen and 0x7FFF))
                    done += blen and 0x8000 != 0
                }
            }
        }

        fun unpack(src: ByteArray, depth: Int = 0): ByteArray {
            require(depth < 32) { "Uszkodzony słownik CDIC" }
            val data = src.copyOf(src.size + 8)
            var bitsLeft = src.size.toLong() * 8
            var pos = 0
            var x = u64(data, 0)
            var n = 32
            val out = ByteArrayOutputStream(src.size * 4)
            while (true) {
                if (n <= 0) {
                    pos += 4
                    if (pos + 8 > data.size) break
                    x = u64(data, pos)
                    n += 32
                }
                val code = (x ushr n) and 0xFFFFFFFFL
                val top = (code ushr 24).toInt()
                var len = d1Len[top]
                var max = d1Max[top]
                if (!d1Term[top]) {
                    while (len < 32 && code < minCode[len]) len++
                    max = maxCode[len]
                }
                n -= len
                bitsLeft -= len
                if (bitsLeft < 0 || len == 0) break
                val r = ((max - code) ushr (32 - len)).toInt()
                require(r in dict.indices) { "Uszkodzony indeks HUFF/CDIC" }
                var slice = requireNotNull(dict[r]) { "Cykliczny słownik CDIC" }
                if (!done[r]) {
                    dict[r] = null
                    slice = unpack(slice, depth + 1)
                    dict[r] = slice
                    done[r] = true
                }
                require(slice.size <= MAX_TEXT - out.size()) { "Rekord HUFF/CDIC jest zbyt duży" }
                out.write(slice)
            }
            return out.toByteArray()
        }
    }

    private const val MAX_TEXT = 64 * 1024 * 1024

    private fun u16(b: ByteArray, o: Int): Int =
        if (o < 0 || o > b.size - 2) 0 else ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, o: Int): Long =
        if (o < 0 || o > b.size - 4) 0 else ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun u64(b: ByteArray, o: Int): Long = (u32(b, o) shl 32) or u32(b, o + 4)
}
