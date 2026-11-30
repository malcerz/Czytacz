package pl.czytacz.npu

import org.json.JSONObject
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor
import java.io.File
import java.util.Random
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Reverb TTS with the backbone on the Hexagon NPU (static QNN program) and the Higgs Audio 2 codec
 * decoder on the CPU (XNNPACK). Sampler as in reverb_tts/sampler.py and app/.../ReverbCore.kt.
 */
class NpuReverb(private val files: ModelFiles, private val log: (String) -> Unit) {
    private var model: Module? = null
    private var decoder: Module? = null
    private var qnn: QnnBackbone? = null
    private lateinit var tokenizer: BpeTokenizer
    private lateinit var reference: LongArray
    private var referenceFrames = 0
    private var referenceText = ""
    private var paceFrames = 0
    private val random = Random()

    private inline fun <T> timed(label: String, block: () -> T): T {
        log("$label…")
        val t0 = System.nanoTime()
        val r = block()
        log("$label: ${(System.nanoTime() - t0) / 1_000_000} ms")
        return r
    }

    fun load() {
        timed("Profil głosu i tokenizer") {
            val voice = JSONObject(files.voice.readText())
            val codes = voice.getJSONArray("codes")
            reference = LongArray(codes.length()) { codes.getLong(it) }
            require(reference.size % CODEBOOKS == 0 && reference.all { it in 0L..1023L }) { "Nieprawidłowy profil głosu" }
            referenceFrames = reference.size / CODEBOOKS
            referenceText = voice.getString("transcript")
            paceFrames = voice.optInt("speech_frames", referenceFrames).coerceIn(1, referenceFrames)
            tokenizer = BpeTokenizer(files.tokenizer.readText())
        }
        val m = timed("Module.load (QNN) ${files.backbone.name}") { Module.load(files.backbone.absolutePath) }
        model = m
        qnn = timed("Schemat programu QNN") { QnnBackbone(m, files.backbone) }
        // Loading a method creates the QNN context on the HTP: this is where an unsupported SoC fails.
        for (name in PteShapes.read(files.backbone).map { it.name }) timed("loadMethod $name (kontekst HTP)") { m.loadMethod(name) }
        decoder = timed("Dekoder Higgs (CPU)") { Module.load(files.decoder.absolutePath).also { it.loadMethod("forward") } }
    }

    private fun weight(s: String): Double {
        var w = 0.0
        for (ch in s) {
            w += when (Character.getType(ch).toByte()) {
                Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> 0.2
                Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> 0.0
                Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                Character.OTHER_PUNCTUATION -> 0.5
                Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL -> 0.5
                Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> 3.5
                else -> 1.0
            }
        }
        return w
    }

    private fun estimateFrames(text: String): Int {
        var f = weight(text) / (weight(referenceText) / paceFrames)
        if (f < 50) f = 50 * (f / 50).pow(1.0 / 3)
        return maxOf(1, f.toInt())
    }

    /** Returns 24 kHz mono samples. */
    fun synthesize(text: String): FloatArray {
        val backbone = checkNotNull(qnn) { "Model nie jest wczytany" }
        val dec = checkNotNull(decoder)
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val frames = estimateFrames(clean).coerceIn(4, MAX_FRAMES)
        val prompt = "<|denoise|><|lang_start|>pl<|lang_end|><|instruct_start|>None<|instruct_end|>" +
            "<|text_start|>$referenceText $clean<|text_end|>"
        val ids = tokenizer.encode(prompt).map { it.toLong() }.toLongArray()
        log("Tokeny: ${ids.size}, ramki głosu: $referenceFrames, ramki wyjścia: $frames")

        val session = timed("prefill (NPU)") { backbone.open(ids, reference, frames) }
        val F = frames
        val tokens = LongArray(CODEBOOKS * F) { MASK }
        val t = DoubleArray(STEPS + 1) { i -> val x = i.toDouble() / STEPS; T_SHIFT * x / (1 - (1 - T_SHIFT) * x) }
        val slots = 2 * F
        val t0 = System.nanoTime()
        for (step in 0 until STEPS) {
            val pass = session.step(tokens)
            val conf = pass.conf; val best = pass.best; val held = pass.held
            val last = step == STEPS - 1
            val masked = BooleanArray(slots) { tokens[it] == MASK }
            val left = masked.count { it }
            val quota = ceil(2.0 * F * (t[step + 1] - t[step])).toInt()
            val k = if (last) left else minOf(left, quota)
            val score = DoubleArray(slots) { i ->
                val u = random.nextDouble()
                val gumbel = -ln(-ln(u + 1e-10) + 1e-10)
                if (!masked[i]) Double.NEGATIVE_INFINITY
                else (conf[i] - CODEBOOK_PENALTY * (i / F)) / POSITION_TEMPERATURE + gumbel
            }
            val order = (0 until slots).sortedByDescending { score[it] }
            val updated = tokens.copyOf(slots)
            for (j in 0 until k) { val i = order[j]; if (score[i].isFinite()) updated[i] = best[i] }
            if (!last) {
                val count = minOf((REMASK_RATIO * k).roundToInt(), slots - left)
                if (count > 0) {
                    val doubt = (0 until slots).filter { !masked[it] }.sortedBy { held[it] }
                    for (j in 0 until count) updated[doubt[j]] = MASK
                }
            }
            System.arraycopy(updated, 0, tokens, 0, slots)
        }
        log("8 × step (NPU): ${(System.nanoTime() - t0) / 1_000_000} ms")
        timed("polish (NPU, 2 przebiegi)") { session.polish(tokens) }
        val audio = timed("Dekodowanie Higgs (CPU)") {
            dec.execute("forward", EValue.from(Tensor.fromBlob(tokens, longArrayOf(CODEBOOKS.toLong(), F.toLong()))))[0]
                .toTensor().dataAsFloatArray
        }
        require(audio.isNotEmpty() && audio.all { it.isFinite() }) { "Nieprawidłowy dźwięk" }
        val cut = (audio.size - (END_CUT * SAMPLE_RATE).toInt()).coerceAtLeast(audio.size.coerceAtMost(240))
        return audio.copyOf(cut)
    }

    fun close() {
        try { model?.destroy() } finally { decoder?.destroy() }
        model = null; decoder = null; qnn = null
    }

    data class ModelFiles(val backbone: File, val decoder: File, val tokenizer: File, val voice: File)

    companion object {
        const val CODEBOOKS = 8
        const val MASK = 1024L
        const val STEPS = 8
        const val T_SHIFT = 0.1
        const val CODEBOOK_PENALTY = 5.0
        const val POSITION_TEMPERATURE = 5.0
        const val REMASK_RATIO = 0.25
        const val SAMPLE_RATE = 24000
        const val END_CUT = 0.2
        const val MAX_FRAMES = 400
    }
}
