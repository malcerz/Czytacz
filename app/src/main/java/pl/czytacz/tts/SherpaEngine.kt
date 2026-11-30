package pl.czytacz.tts

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Piper (VITS) voices through sherpa-onnx. */
class PiperEngine(private val dir: File, private val voiceLabel: String, private val threads: Int = 4) : NeuralEngine() {
    override val label = "Piper · $voiceLabel"
    private var tts: OfflineTts? = null

    override suspend fun init() = withContext(Dispatchers.IO) {
        val model = dir.listFiles()?.firstOrNull { it.name.endsWith(".onnx") }
            ?: throw IllegalStateException("Brak pliku modelu w ${dir.name}")
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = model.absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                    dataDir = File(dir, "espeak-ng-data").absolutePath,
                ),
                numThreads = threads,
                provider = "cpu",
            ),
            maxNumSentences = 1,
        )
        tts = OfflineTts(assetManager = null, config = config)
    }

    override fun synthesize(text: String, isCancelled: () -> Boolean): Synthesized? {
        val t = tts ?: return null
        val audio = t.generate(text = text, sid = 0, speed = speed)
        if (isCancelled()) return null
        return Synthesized(audio.samples, audio.sampleRate)
    }

    override fun releaseModel() { tts?.release(); tts = null }
}

/** Supertonic 3 through sherpa-onnx: fast flow-matching voice with 10 built-in speakers. */
class SupertonicEngine(
    private val dir: File,
    private val speaker: Int,
    private val steps: Int,
    private val threads: Int = 4,
) : NeuralEngine() {
    override val label = "Supertonic 3 · głos ${speaker + 1}"
    private var tts: OfflineTts? = null

    private fun file(prefix: String): String =
        (dir.listFiles()?.firstOrNull { it.name.startsWith(prefix) && it.name.endsWith(".onnx") }
            ?: throw IllegalStateException("Brak pliku $prefix w ${dir.name}")).absolutePath

    override suspend fun init() = withContext(Dispatchers.IO) {
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    durationPredictor = file("duration_predictor"),
                    textEncoder = file("text_encoder"),
                    vectorEstimator = file("vector_estimator"),
                    vocoder = file("vocoder"),
                    ttsJson = File(dir, "tts.json").absolutePath,
                    unicodeIndexer = File(dir, "unicode_indexer.bin").absolutePath,
                    voiceStyle = File(dir, "voice.bin").absolutePath,
                ),
                numThreads = threads,
                provider = "cpu",
            ),
        )
        tts = OfflineTts(assetManager = null, config = config)
    }

    override fun spokenForm(word: String): String = PolishNormalizer.word(word)

    override fun synthesize(text: String, isCancelled: () -> Boolean): Synthesized? {
        val t = tts ?: return null
        val sid = speaker.coerceIn(0, (t.numSpeakers() - 1).coerceAtLeast(0))
        val audio = t.generateWithConfig(
            text = text,
            config = GenerationConfig(sid = sid, speed = speed, numSteps = steps, extra = mapOf("lang" to "pl")),
        )
        if (isCancelled()) return null
        return Synthesized(audio.samples, audio.sampleRate)
    }

    override fun releaseModel() { tts?.release(); tts = null }
}
