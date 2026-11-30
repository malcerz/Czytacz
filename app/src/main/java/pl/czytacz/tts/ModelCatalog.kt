package pl.czytacz.tts

/** One downloadable file of a model. [extract] = unpack a .tar.bz2 into the model folder. */
data class ModelFile(val url: String, val name: String, val sizeBytes: Long, val extract: Boolean = false, val sha256: String? = null)

/** A downloadable voice variant (e.g. Piper "darkman" in int8). */
data class ModelVariant(
    val id: String,
    val engine: EngineType,
    val title: String,
    val detail: String,
    val files: List<ModelFile>,
    /** For Reverb: which file is the main program. */
    val program: String? = null,
) {
    val sizeBytes get() = files.sumOf { it.sizeBytes }
}

enum class EngineType(val label: String) {
    SYSTEM("Systemowy TTS Androida"),
    SUPERTONIC("Supertonic 3 (sherpa-onnx)"),
    PIPER("Piper (sherpa-onnx)"),
    REVERB("Reverb (ExecuTorch, eksperymentalny)"),
}

object ModelCatalog {
    private const val SHERPA = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"
    private const val HF = "https://huggingface.co/software-mansion/Reverb-TTS/resolve/v1.0.0"
    /** The Higgs Audio 2 codec decoder exported to ExecuTorch for this app (tools/export_reverb_decoder.py), kept on the repository's `models` branch. */
    const val DECODER_URL = "https://github.com/malcerz/czytacz/raw/models/higgs_audio_2_decoder_xnnpack_fp32.pte"

    data class PiperVoice(val key: String, val name: String, val gender: String?, val quality: String, val sizes: Triple<Long, Long, Long>)

    /** Polish Piper voices published by sherpa-onnx; sizes are int8 / fp16 / fp32 archives. */
    val piperVoices = listOf(
        PiperVoice("darkman-medium", "darkman", "męski", "medium", Triple(21_078_264, 35_856_106, 67_215_635)),
        PiperVoice("meski_wg_glos-medium", "męski (WitoldG)", "męski", "medium", Triple(21_108_038, 35_932_042, 67_246_175)),
        PiperVoice("bass-high", "bass", null, "high", Triple(35_321_483, 58_512_669, 115_576_949)),
        PiperVoice("mc_speech-medium", "mc_speech", null, "medium", Triple(20_938_473, 35_869_476, 67_234_285)),
        PiperVoice("jarvis_wg_glos-medium", "jarvis (WitoldG)", null, "medium", Triple(21_063_665, 35_933_889, 67_244_103)),
        PiperVoice("gosia-medium", "gosia", "żeński", "medium", Triple(21_109_262, 35_914_557, 67_211_182)),
        PiperVoice("zenski_wg_glos-medium", "żeński (WitoldG)", "żeński", "medium", Triple(21_028_352, 35_942_070, 67_251_520)),
        PiperVoice("justyna_wg_glos-medium", "justyna (WitoldG)", "żeński", "medium", Triple(21_068_261, 35_935_342, 67_242_145)),
    )

    /** Precision variants, fastest/smallest first. */
    private val piperPrecisions = listOf(
        Triple("int8", "-int8", "najszybszy, najmniejszy"),
        Triple("fp16", "-fp16", "pośredni"),
        Triple("fp32", "", "pełna precyzja, największy"),
    )

    val piper: List<ModelVariant> = piperVoices.flatMap { v ->
        piperPrecisions.mapIndexed { i, (prec, suffix, note) ->
            val archive = "vits-piper-pl_PL-${v.key}$suffix"
            val size = when (i) { 0 -> v.sizes.first; 1 -> v.sizes.second; else -> v.sizes.third }
            ModelVariant(
                id = "piper-${v.key}-$prec",
                engine = EngineType.PIPER,
                title = "${v.name} · $prec",
                detail = listOfNotNull(v.gender, "jakość ${v.quality}", note).joinToString(" · "),
                files = listOf(ModelFile("$SHERPA/$archive.tar.bz2", "$archive.tar.bz2", size, extract = true)),
            )
        }
    }

    val supertonic = listOf(
        ModelVariant(
            id = "supertonic3-int8",
            engine = EngineType.SUPERTONIC,
            title = "Supertonic 3 · int8",
            detail = "31 języków, 10 głosów (męskie i żeńskie), bardzo szybki",
            files = listOf(ModelFile("$SHERPA/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
                "sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2", 128_774_318, extract = true)),
        ),
    )

    private fun reverbCommon() = listOf(
        ModelFile("$HF/model/tokenizer.json", "tokenizer.json", 2_170_389),
        ModelFile("$HF/voices/pl_male_standard.json", "pl_male_standard.json", 8_867),
        ModelFile(DECODER_URL, ReverbEngine.DECODER, 88_501_892),
    )

    /** Reverb programs that run on Android, fastest first. fp16/fp32 exist only for PyTorch and Apple (MLX). */
    val reverb = listOf(
        ModelVariant(
            id = "reverb-vulkan-int4",
            engine = EngineType.REVERB,
            title = "Reverb · int4 (GPU, Vulkan)",
            detail = "najszybszy na Snapdragonie, karta graficzna Adreno · głos męski",
            files = reverbCommon() + ModelFile("$HF/model/executorch/vulkan/int4/reverb_vulkan_int4.pte", "reverb_vulkan_int4.pte", 233_043_076),
            program = "reverb_vulkan_int4.pte",
        ),
        ModelVariant(
            id = "reverb-xnnpack-int8a8",
            engine = EngineType.REVERB,
            title = "Reverb · int8 (CPU, XNNPACK)",
            detail = "procesor, wolniejszy, najbardziej zgodny · głos męski",
            files = reverbCommon() + ModelFile("$HF/model/executorch/xnnpack/int8a8/reverb_xnnpack_8da8w.pte", "reverb_xnnpack_8da8w.pte", 325_742_336),
            program = "reverb_xnnpack_8da8w.pte",
        ),
    )

    // QNN is compiled for the HTP architecture, not for the GPU. V73 is an
    // experimental match for SM8635 (the distributed program targets SM8550).
    val reverbQnn = ModelVariant(
        id = "reverb-qnn-int4-v73", engine = EngineType.REVERB,
        title = "Reverb · int4 (NPU, QNN V73)",
        detail = "Hexagon HTP · SM8550 / SM8635 eksperymentalnie",
        files = reverbCommon() + ModelFile("$HF/model/executorch/qnn/int4/reverb_qnn_int4_v73.pte",
            "reverb_qnn_int4_v73.pte", 234_000_000),
        program = "reverb_qnn_int4_v73.pte",
    )

    val reverbEncoder = ModelVariant(
        id = "reverb-voice-encoder", engine = EngineType.REVERB,
        title = "Enkoder własnego głosu", detail = "Higgs Audio 2 · ONNX CPU",
        files = listOf(ModelFile(
            "https://huggingface.co/melser/Higgs-Audio-2-Tokenizer-onnx/resolve/372d4e54f001d1e3fcbb4ac10ac5dd4641af8271/onnx/codec_encoder.onnx",
            "codec_encoder.onnx", 654_000_000, sha256 = "1f55729f7ecc54e79af8ed2d6ce23841ae86a0ef221f7c817130314ea0a0dabd"
        )),
    )
    val all: List<ModelVariant> = supertonic + piper + reverb + reverbQnn

    fun byId(id: String?): ModelVariant? = all.firstOrNull { it.id == id }
}
