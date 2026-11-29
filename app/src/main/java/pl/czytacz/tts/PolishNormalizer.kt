package pl.czytacz.tts

/**
 * A small Polish text normaliser for neural voices that expect words, not digits: numbers become
 * cardinal numerals, common abbreviations are expanded. Works token by token so every original
 * word keeps its own spoken form (used to map speech timing back to the page).
 */
object PolishNormalizer {
    private val ones = arrayOf("zero", "jeden", "dwa", "trzy", "cztery", "pięć", "sześć", "siedem", "osiem", "dziewięć")
    private val teens = arrayOf("dziesięć", "jedenaście", "dwanaście", "trzynaście", "czternaście", "piętnaście",
        "szesnaście", "siedemnaście", "osiemnaście", "dziewiętnaście")
    private val tens = arrayOf("", "", "dwadzieścia", "trzydzieści", "czterdzieści", "pięćdziesiąt", "sześćdziesiąt",
        "siedemdziesiąt", "osiemdziesiąt", "dziewięćdziesiąt")
    private val hundreds = arrayOf("", "sto", "dwieście", "trzysta", "czterysta", "pięćset", "sześćset", "siedemset",
        "osiemset", "dziewięćset")
    private val scales = arrayOf(
        arrayOf("", "", ""),
        arrayOf("tysiąc", "tysiące", "tysięcy"),
        arrayOf("milion", "miliony", "milionów"),
        arrayOf("miliard", "miliardy", "miliardów"),
    )

    private val abbreviations = mapOf(
        "np." to "na przykład", "itd." to "i tak dalej", "itp." to "i tym podobne", "tzw." to "tak zwany",
        "tj." to "to jest", "m.in." to "między innymi", "ok." to "około", "godz." to "godzina", "dr" to "doktor",
        "prof." to "profesor", "św." to "święty", "ul." to "ulica", "nr" to "numer", "wg" to "według",
        "r." to "roku", "w." to "wieku", "tzn." to "to znaczy", "zł" to "złotych", "gr" to "groszy",
        "mgr" to "magister", "inż." to "inżynier", "pt." to "pod tytułem", "ds." to "do spraw", "jw." to "jak wyżej",
        "%" to "procent", "&" to "i", "+" to "plus", "=" to "równa się", "°C" to "stopni Celsjusza",
    )

    private fun under1000(n: Int): String {
        val parts = ArrayList<String>()
        val h = n / 100; val rest = n % 100
        if (h > 0) parts += hundreds[h]
        when {
            rest >= 20 -> { parts += tens[rest / 10]; if (rest % 10 > 0) parts += ones[rest % 10] }
            rest >= 10 -> parts += teens[rest - 10]
            rest > 0 -> parts += ones[rest]
        }
        return parts.joinToString(" ")
    }

    private fun scaleForm(n: Int, s: Array<String>): String {
        if (n == 1) return s[0]
        val last2 = n % 100; val last = n % 10
        return if (last in 2..4 && last2 !in 12..14) s[1] else s[2]
    }

    fun cardinal(value: Long): String {
        if (value == 0L) return ones[0]
        if (value == Long.MIN_VALUE) return "minus " + value.toString().drop(1).map { ones[it - '0'] }.joinToString(" ")
        if (value < 0) return "minus " + cardinal(-value)
        if (value >= 1_000_000_000_000L) return value.toString().map { ones[it - '0'] }.joinToString(" ")
        val groups = ArrayList<Int>()
        var v = value
        while (v > 0) { groups += (v % 1000).toInt(); v /= 1000 }
        val parts = ArrayList<String>()
        for (g in groups.indices.reversed()) {
            val n = groups[g]
            if (n == 0) continue
            if (g == 0) parts += under1000(n)
            else if (n == 1) parts += scales[g][0]
            else parts += under1000(n) + " " + scaleForm(n, scales[g])
        }
        return parts.joinToString(" ")
    }

    private val numberRe = Regex("""(?<![\p{L}\p{N}])-?[0-9]+(?:[.,][0-9]+)?|[0-9]+(?:[.,][0-9]+)?""")

    /** Spoken form of one word (may contain punctuation around it). */
    fun word(w: String): String {
        abbreviations[w]?.let { return it }
        val lw = w.lowercase()
        abbreviations[lw]?.let { return it }
        // Trailing punctuation kept: "np.," -> "na przykład,"
        val core = w.trimEnd(',', ';', ':', '!', '?', ')', '"', '”', '»')
        if (core != w) abbreviations[core.lowercase()]?.let { return it + w.substring(core.length) }
        if (!w.any { it.isDigit() }) return w
        return numberRe.replace(w) { m ->
            val negative = m.value.startsWith('-')
            val s = m.value.removePrefix("-")
            val sep = s.indexOfFirst { it == ',' || it == '.' }
            val spoken = if (sep > 0 && s.length - sep - 1 in 1..2 && s.substring(0, sep).length <= 9) {
                cardinal(s.substring(0, sep).toLong()) + " przecinek " + if (s[sep + 1] == '0') s.substring(sep + 1).map { ones[it - '0'] }.joinToString(" ") else cardinal(s.substring(sep + 1).toLong())
            } else if (sep > 0) {
                cardinal(s.substring(0, sep).toLongOrNull() ?: return@replace s) + " przecinek " + s.substring(sep + 1).map { ones[it - '0'] }.joinToString(" ")
            } else if (s.length > 12) s.map { ones[it - '0'] }.joinToString(" ")
            else cardinal(s.toLong())
            if (negative) "minus $spoken" else spoken
        }
    }

    /** Drops bracket characters (as Reverb's own text preparation does). */
    fun clean(s: String): String = s.replace(Regex("[()\\[\\]{}]"), "")
}
