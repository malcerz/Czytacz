package pl.czytacz.npu

// Kopia app/src/main/java/pl/czytacz/tts/BpeTokenizer.kt (moduł testowy jest samodzielny).

import org.json.JSONObject
import java.text.Normalizer

/**
 * Byte-level BPE as in Hugging Face `tokenizers` for Qwen2-style tokenizer.json files:
 * NFC, the Qwen2 split regex, GPT-2 byte-to-unicode mapping, rank-ordered merges, and added
 * (special) tokens matched verbatim before splitting.
 */
class BpeTokenizer(json: String) {
    private val vocab = HashMap<String, Int>()
    private val ranks = HashMap<String, Int>()
    private val added = ArrayList<Pair<String, Int>>()

    init {
        val root = JSONObject(json)
        val model = root.getJSONObject("model")
        val v = model.getJSONObject("vocab")
        for (k in v.keys()) vocab[k] = v.getInt(k)
        val merges = model.getJSONArray("merges")
        for (i in 0 until merges.length()) {
            val m = merges.get(i)
            val key = if (m is String) m else {
                val a = merges.getJSONArray(i); a.getString(0) + " " + a.getString(1)
            }
            ranks[key] = i
        }
        val at = root.optJSONArray("added_tokens")
        if (at != null) for (i in 0 until at.length()) {
            val o = at.getJSONObject(i)
            added += o.getString("content") to o.getInt("id")
        }
        added.sortByDescending { it.first.length }
    }

    private val split = Regex(
        """(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\r\n\p{L}\p{N}]?\p{L}+|\p{N}| ?[^\s\p{L}\p{N}]+[\r\n]*|\s*[\r\n]+|\s+(?!\S)|\s+"""
    )

    fun encode(text: String): IntArray {
        val out = ArrayList<Int>()
        var i = 0
        val plain = StringBuilder()
        while (i < text.length) {
            val hit = if (text[i] == '<') added.firstOrNull { text.startsWith(it.first, i) } else null
            if (hit != null) {
                encodePlain(plain.toString(), out); plain.setLength(0)
                out += hit.second
                i += hit.first.length
            } else {
                plain.append(text[i]); i++
            }
        }
        encodePlain(plain.toString(), out)
        return out.toIntArray()
    }

    private fun encodePlain(text: String, out: MutableList<Int>) {
        if (text.isEmpty()) return
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
        for (m in split.findAll(normalized)) {
            val mapped = StringBuilder()
            for (b in m.value.toByteArray(Charsets.UTF_8)) mapped.append(byteChar[b.toInt() and 0xFF])
            for (piece in bpe(mapped.toString())) {
                out += vocab[piece] ?: throw IllegalStateException("Token spoza słownika: $piece")
            }
        }
    }

    private fun bpe(word: String): List<String> {
        if (vocab.containsKey(word) && word.length == 1) return listOf(word)
        val parts = word.map { it.toString() }.toMutableList()
        while (parts.size > 1) {
            var best = -1
            var bestRank = Int.MAX_VALUE
            for (k in 0 until parts.size - 1) {
                val r = ranks[parts[k] + " " + parts[k + 1]] ?: continue
                if (r < bestRank) { bestRank = r; best = k }
            }
            if (best < 0) break
            val a = parts[best]; val b = parts[best + 1]
            // Merge every occurrence of this pair, left to right.
            var k = 0
            val merged = ArrayList<String>(parts.size)
            while (k < parts.size) {
                if (k < parts.size - 1 && parts[k] == a && parts[k + 1] == b) { merged += a + b; k += 2 }
                else { merged += parts[k]; k++ }
            }
            parts.clear(); parts.addAll(merged)
        }
        return parts
    }

    companion object {
        /** GPT-2's reversible byte -> printable character table. */
        val byteChar: CharArray = run {
            val bs = ArrayList<Int>()
            bs += ('!'.code..'~'.code); bs += (0xA1..0xAC); bs += (0xAE..0xFF)
            val cs = bs.toMutableList()
            var n = 0
            for (b in 0..255) if (b !in bs) { bs += b; cs += 256 + n; n++ }
            val table = CharArray(256)
            for (i in bs.indices) table[bs[i]] = cs[i].toChar()
            table
        }
    }
}
