package pl.czytacz.book

/** Rebuild the primary KF8 XHTML flow using the INDX/TAGX skeleton and fragment tables.
 * Offsets are byte offsets, not character offsets (important for UTF-8 Polish text).
 */
internal object Kf8Text {
    private const val MAX = 64 * 1024 * 1024
    private data class Tag(val id: Int, val width: Int, val mask: Int, val next: Boolean)
    internal data class Row(val name: String, val values: Map<Int, List<Int>>)
    private fun ByteArray.byte(p: Int): Int {
        require(p in indices) { "Uszkodzony indeks KF8" }
        return this[p].toInt() and 255
    }
    private fun ByteArray.u16(p: Int) = (byte(p) shl 8) or byte(p + 1)
    private fun ByteArray.u32(p: Int): Int = (u16(p) shl 16) or u16(p + 2)
    private fun ByteArray.magic(p: Int, s: String): Boolean =
        p >= 0 && p <= size - s.length && s.indices.all { this[p + it].toInt() == s[it].code }
    private fun pointer(header: ByteArray, p: Int): Int =
        if (header.size >= p + 4 && header.u32(20) >= p + 4 - 16) header.u32(p) else -1

    fun mainFlow(raw: ByteArray, header: ByteArray, count: Int, record: (Int) -> ByteArray): ByteArray {
        val n = pointer(header, 0xc4)
        if (n <= 1) return raw
        val index = pointer(header, 0xc0)
        require(index in 1 until count) { "Brak rekordu FDST" }
        val fdst = record(index)
        require(fdst.magic(0, "FDST") && fdst.u32(8) in 1..((fdst.size - 12) / 8)) { "Uszkodzony FDST" }
        val start = fdst.u32(12)
        val end = fdst.u32(16)
        require(start == 0 && end in 1..raw.size) { "Nieprawidłowy główny strumień KF8" }
        return raw.copyOfRange(start, end)
    }

    fun reconstruct(raw: ByteArray, header: ByteArray, count: Int, record: (Int) -> ByteArray): List<ByteArray>? {
        val skeletonIndex = pointer(header, 0xfc)
        val fragmentIndex = pointer(header, 0xf8)
        if (skeletonIndex == -1) return null
        require(skeletonIndex in 1 until count) { "Brak indeksu szkieletów KF8" }
        val skeletons = readIndex(skeletonIndex, count, record)
        if (skeletons.isEmpty()) return null
        val fragments = if (fragmentIndex == -1) emptyList() else {
            require(fragmentIndex in 1 until count) { "Brak indeksu fragmentów KF8" }
            readIndex(fragmentIndex, count, record)
        }
        return assemble(mainFlow(raw, header, count, record), skeletons, fragments)
    }

    internal fun assemble(raw: ByteArray, skeletons: List<Row>, fragments: List<Row>): List<ByteArray> {
        var next = 0
        var total = 0L
        return skeletons.mapIndexed { file, row ->
            val n = row.values[1]?.firstOrNull() ?: error("Brak liczby fragmentów KF8")
            val range = row.values[6] ?: error("Brak zakresu KF8")
            require(range.size >= 2 && n in 0..(fragments.size - next)) { "Niepełny indeks KF8" }
            val start = range[0]
            val length = range[1]
            require(start in 0..raw.size && length in 0..(raw.size - start)) { "Nieprawidłowy szkielet KF8" }
            var cursor = start + length
            var body = raw.copyOfRange(start, cursor)
            repeat(n) {
                val frag = fragments[next++]
                val pos = frag.name.toIntOrNull() ?: error("Nieprawidłowa pozycja fragmentu KF8")
                val fragRange = frag.values[6] ?: error("Brak długości fragmentu KF8")
                require(fragRange.size >= 2 && frag.values[3]?.firstOrNull() == file) { "Nieprawidłowy rozdział fragmentu KF8" }
                val len = fragRange[1]
                val offset = pos - start
                require(len in 0..(raw.size - cursor) && offset in 0..body.size && len <= MAX - body.size) { "Nieprawidłowy zakres fragmentu KF8" }
                val merged = ByteArray(body.size + len)
                body.copyInto(merged, 0, 0, offset)
                raw.copyInto(merged, offset, cursor, cursor + len)
                body.copyInto(merged, offset + len, offset)
                cursor += len
                body = merged
            }
            total += body.size
            require(total <= MAX) { "Tekst KF8 jest zbyt duży" }
            body
        }.also { require(next == fragments.size) { "Nieprzypisane fragmenty KF8" } }
    }

    internal fun readIndex(index: Int, count: Int, record: (Int) -> ByteArray): List<Row> {
        val root = record(index)
        require(root.magic(0, "INDX")) { "Nieprawidłowy indeks KF8" }
        val tagStart = root.u32(4)
        val sections = root.u32(24)
        require(sections in 0..(count - index - 1) && root.magic(tagStart, "TAGX")) { "Brak TAGX w KF8" }
        val tagLength = root.u32(tagStart + 4)
        val controls = root.u32(tagStart + 8)
        require(tagLength in 12..(root.size - tagStart) && (tagLength - 12) % 4 == 0 && controls in 1..32) { "Nieprawidłowy TAGX" }
        val tags = (tagStart + 12 until tagStart + tagLength step 4).map {
            Tag(root.byte(it), root.byte(it + 1), root.byte(it + 2), root.byte(it + 3) == 1)
        }
        val rows = ArrayList<Row>()
        for (r in 1..sections) {
            val data = record(index + r)
            require(data.magic(0, "INDX")) { "Brak sekcji INDX" }
            val idxt = data.u32(20)
            val entries = data.u32(24)
            require(data.magic(idxt, "IDXT") && entries in 0..((data.size - idxt - 4) / 2)) { "Nieprawidłowy IDXT" }
            require(entries <= 100_000 - rows.size) { "Za dużo wpisów KF8" }
            for (i in 0 until entries) {
                val start = data.u16(idxt + 4 + 2 * i)
                val end = if (i + 1 == entries) idxt else data.u16(idxt + 6 + 2 * i)
                require(start in 0 until end && end <= idxt) { "Uszkodzony wpis KF8" }
                val nameLength = data.byte(start)
                val controlStart = start + 1 + nameLength
                require(controlStart <= end - controls) { "Niepełny wpis KF8" }
                val name = String(data, start + 1, nameLength, Charsets.US_ASCII)
                var cursor = controlStart + controls
                fun readNumber(): Int {
                    var value = 0L
                    repeat(5) {
                        require(cursor < end) { "Niepełna liczba KF8" }
                        val x = data.byte(cursor++)
                        value = (value shl 7) or (x and 127).toLong()
                        require(value <= Int.MAX_VALUE) { "Za duża liczba KF8" }
                        if (x and 128 != 0) return value.toInt()
                    }
                    error("Uszkodzona liczba KF8")
                }
                data class Span(val tag: Tag, val amount: Int, val bytes: Boolean)
                val spans = ArrayList<Span>()
                var control = 0
                for (tag in tags) {
                    if (tag.next) { control++; continue }
                    require(control < controls && tag.mask != 0 && tag.width in 1..32) { "Nieprawidłowy opis TAGX" }
                    val masked = data.byte(controlStart + control) and tag.mask
                    if (masked == 0) continue
                    val extended = masked == tag.mask && Integer.bitCount(tag.mask) > 1
                    val amount = if (extended) readNumber() else masked ushr Integer.numberOfTrailingZeros(tag.mask)
                    spans += Span(tag, amount, extended)
                }
                val values = HashMap<Int, List<Int>>()
                for (span in spans) {
                    val list = ArrayList<Int>()
                    if (span.bytes) {
                        require(span.amount <= end - cursor) { "Niepełne dane TAGX" }
                        val limit = cursor + span.amount
                        while (cursor < limit) list += readNumber()
                        require(cursor == limit) { "Nieprawidłowa długość TAGX" }
                    } else {
                        require(span.amount <= (end - cursor) / span.tag.width) { "Niepełne wartości TAGX" }
                        repeat(span.amount * span.tag.width) { list += readNumber() }
                    }
                    values[span.tag.id] = list
                }
                rows += Row(name, values)
            }
        }
        return rows
    }
}
