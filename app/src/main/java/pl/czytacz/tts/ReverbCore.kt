package pl.czytacz.tts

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
 * Reverb TTS (Software Mansion) on ExecuTorch. The released Android programs expose three methods:
 *  - prefill(ids[P], reference codes[8,R]) -> key/value cache of the prompt prefix,
 *  - step(tokens[8,F], cache) -> per-slot confidence, best code and held-code log-probability for codebooks 0-1,
 *  - polish(tokens[8,F], [R], cache) -> codebooks 2-7.
 * The masked-diffusion sampler around them follows reverb_tts/sampler.py. The Higgs audio codec
 * decoder (codes -> 24 kHz audio) runs as a separate XNNPACK program exported from
 * eustlb/higgs-audio-v2-tokenizer.
 */
internal class ReverbCore(private val dir: File, private val programFile: String, private val customVoice: File? = null, private val stage: (String) -> Unit) {
    var speed = 1f

    private var model: Module? = null
    private var decoder: Module? = null
    private var tokenizer: BpeTokenizer? = null
    private var qnn: QnnBackbone? = null
    private lateinit var reference: LongArray
    private var referenceFrames = 0
    private var referenceText = ""
    private var paceFrames = 0
    private val random = Random()

    fun init() {
        stage("Odczyt profilu głosu")
        val voice = JSONObject((customVoice ?: File(dir, VOICE)).readText())
        val codes = voice.getJSONArray("codes")
        reference = LongArray(codes.length()) { codes.getLong(it) }
        require(reference.size % CODEBOOKS == 0 && reference.all { it in 0L..1023L }) { "Nieprawidłowy profil głosu Reverb" }
        referenceFrames = reference.size / CODEBOOKS
        require(referenceFrames in 1..500) { "Nieprawidłowa długość głosu Reverb" }
        referenceText = voice.getString("transcript")
        require(referenceText.isNotBlank()) { "Brak tekstu próbki" }
        paceFrames = voice.optInt("speech_frames", referenceFrames).coerceIn(1, referenceFrames)
        tokenizer = BpeTokenizer(File(dir, TOKENIZER).readText())
        val program = File(dir, programFile)
        val codec = File(dir, DECODER)
        require(program.isFile && program.length() > 0 && codec.isFile && codec.length() > 0) { "Brak plików Reverb" }
        stage("Ładowanie programu $programFile")
        val m = Module.load(program.absolutePath)
        model = m
        if (programFile.startsWith("reverb_qnn")) {
            stage("Odczyt statycznego schematu QNN")
            qnn = QnnBackbone(m, program)
            val backends = m.getMethodMetadata("prefill").backends
            require(backends.any { it.contains("qnn", true) }) { "Program nie deklaruje backendu QNN: " + backends.joinToString() }
            stage("QNN: " + backends.joinToString())
        }
        stage("Ładowanie dekodera Higgs")
        decoder = Module.load(codec.absolutePath)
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

    /** reverb_tts.text.estimate_frames, at the reference's speaking pace. */
    private fun estimateFrames(text: String): Int {
        var f = weight(text) / (weight(referenceText) / paceFrames)
        if (f < 50) f = 50 * (f / 50).pow(1.0 / 3)
        return maxOf(1, f.toInt())
    }

    fun synthesize(text: String, isCancelled: () -> Boolean): Synthesized? {
        val m = model ?: return null
        val dec = decoder ?: return null
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return null
        val frames = (estimateFrames(clean) / speed).roundToInt().coerceIn(4, MAX_FRAMES)
        val prompt = "<|denoise|><|lang_start|>pl<|lang_end|><|instruct_start|>None<|instruct_end|>" +
            "<|text_start|>$referenceText $clean<|text_end|>"
        val ids = tokenizer!!.encode(prompt).map { it.toLong() }.toLongArray()

        stage("prefill: tokens=${ids.size}, reference=$referenceFrames, output=$frames")
        val session = qnn?.open(ids, reference, frames)
        val kv = if (session == null) m.execute("prefill",
            EValue.from(Tensor.fromBlob(ids, longArrayOf(ids.size.toLong()))),
            EValue.from(Tensor.fromBlob(reference, longArrayOf(CODEBOOKS.toLong(), referenceFrames.toLong()))),
        )[0] else null

        val F = frames
        val tokens = LongArray(CODEBOOKS * F) { MASK }
        val t = DoubleArray(STEPS + 1) { i -> val x = i.toDouble() / STEPS; T_SHIFT * x / (1 - (1 - T_SHIFT) * x) }
        val slots = 2 * F
        for (step in 0 until STEPS) {
            if (isCancelled()) return null
            stage("step ${step + 1}/$STEPS, frames=$F")
            val pass = if (session != null) session.step(tokens) else {
                val out = m.execute("step", EValue.from(Tensor.fromBlob(tokens, longArrayOf(CODEBOOKS.toLong(), F.toLong()))), checkNotNull(kv))
                QnnBackbone.Pass(out[0].toTensor().dataAsFloatArray, out[1].toTensor().dataAsLongArray, out[2].toTensor().dataAsFloatArray)
            }
            val conf = pass.conf
            val best = pass.best
            val held = pass.held
            require(conf.size == slots && best.size == slots && held.size == slots) { "Nieprawidłowe wymiary wyjścia step: ${conf.size}/${best.size}/${held.size}, oczekiwano $slots" }
            val last = step == STEPS - 1
            val masked = BooleanArray(slots) { tokens[it] == MASK }
            val left = masked.count { it }
            val quota = ceil(2.0 * F * (t[step + 1] - t[step])).toInt()
            val k = if (last) left else minOf(left, quota)
            val score = DoubleArray(slots) { i ->
                val book = i / F
                val u = random.nextDouble()
                val gumbel = -ln(-ln(u + 1e-10) + 1e-10)
                if (!masked[i]) Double.NEGATIVE_INFINITY
                else (conf[i] - CODEBOOK_PENALTY * book) / POSITION_TEMPERATURE + gumbel
            }
            val order = (0 until slots).sortedByDescending { score[it] }
            val updated = tokens.copyOf(slots)
            for (j in 0 until k) { val i = order[j]; if (score[i].isFinite()) updated[i] = best[i] }
            if (!last) {
                val revealedCount = slots - left
                val count = minOf((REMASK_RATIO * k).roundToInt(), revealedCount)
                if (count > 0) {
                    val doubt = (0 until slots).filter { !masked[it] }.sortedBy { held[it] }
                    for (j in 0 until count) updated[doubt[j]] = MASK
                }
            }
            System.arraycopy(updated, 0, tokens, 0, slots)
        }
        if (isCancelled()) return null
        stage("polish: frames=$F")
        if (session != null) session.polish(tokens) else {
            val fine = m.execute("polish",
                EValue.from(Tensor.fromBlob(tokens, longArrayOf(CODEBOOKS.toLong(), F.toLong()))),
                EValue.from(Tensor.fromBlob(longArrayOf(referenceFrames.toLong()), longArrayOf(1))),
                checkNotNull(kv),
            )[0].toTensor().dataAsLongArray
            require(fine.size == 6 * F) { "Nieprawidłowy wymiar polish: ${fine.size}" }
            System.arraycopy(fine, 0, tokens, 2 * F, 6 * F)
        }
        if (isCancelled()) return null
        stage("Dekodowanie Higgs: frames=$F")
        val audio = dec.execute("forward", EValue.from(Tensor.fromBlob(tokens, longArrayOf(CODEBOOKS.toLong(), F.toLong()))))[0]
            .toTensor().dataAsFloatArray
        require(audio.isNotEmpty() && audio.all { it.isFinite() }) { "Nieprawidłowy dźwięk Reverb" }
        val cut = (audio.size - (END_CUT * SAMPLE_RATE).toInt()).coerceAtLeast(audio.size.coerceAtMost(240))
        return Synthesized(audio.copyOf(cut), SAMPLE_RATE)
    }

    fun close() {
        try { model?.destroy() } finally { decoder?.destroy() }
        model = null; decoder = null; qnn = null
    }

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
        /** The exported decoder is planned for at most 400 frames (16 s). */
        const val MAX_FRAMES = 400
        const val VOICE = "pl_male_standard.json"
        const val TOKENIZER = "tokenizer.json"
        const val DECODER = "higgs_audio_2_decoder_xnnpack_fp32.pte"
    }
}
