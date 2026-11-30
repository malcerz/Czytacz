package pl.czytacz.tts

import android.content.Context

data class TtsSettings(
    val engine: EngineType = EngineType.SYSTEM,
    val systemEngine: String? = null,
    val systemVoice: String? = null,
    val piperModel: String = "piper-darkman-medium-int8",
    val supertonicSpeaker: Int = 0,
    val supertonicSteps: Int = 5,
    val reverbModel: String = "reverb-vulkan-int4",
    val reverbVoice: String? = null,
    val speed: Float = 1.0f,
    val pitch: Float = 1.0f,
) {
    companion object {
        private const val PREFS = "tts_settings"
        fun load(c: Context): TtsSettings {
            val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = if (pl.czytacz.BuildConfig.ET_QNN) TtsSettings(engine = EngineType.REVERB, reverbModel = "reverb-qnn-int4-v73") else TtsSettings()
            return TtsSettings(
                engine = EngineType.entries.firstOrNull { it.name == p.getString("engine", null) } ?: d.engine,
                systemEngine = p.getString("systemEngine", null),
                systemVoice = p.getString("systemVoice", null),
                piperModel = p.getString("piperModel", d.piperModel)!!,
                supertonicSpeaker = p.getInt("supertonicSpeaker", d.supertonicSpeaker),
                supertonicSteps = p.getInt("supertonicSteps", d.supertonicSteps),
                reverbModel = p.getString("reverbModel", d.reverbModel)!!,
                reverbVoice = p.getString("reverbVoice", null),
                speed = p.getFloat("speed", d.speed),
                pitch = p.getFloat("pitch", d.pitch),
            )
        }
    }

    fun save(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("engine", engine.name)
            .putString("systemEngine", systemEngine)
            .putString("systemVoice", systemVoice)
            .putString("piperModel", piperModel)
            .putInt("supertonicSpeaker", supertonicSpeaker)
            .putInt("supertonicSteps", supertonicSteps)
            .putString("reverbModel", reverbModel)
            .putString("reverbVoice", reverbVoice)
            .putFloat("speed", speed)
            .putFloat("pitch", pitch)
            .apply()
    }

    /** Identifies the loaded voice, so a change of settings reloads the engine. */
    fun engineKey(): String = when (engine) {
        EngineType.SYSTEM -> "system:$systemEngine:$systemVoice"
        EngineType.PIPER -> "piper:$piperModel"
        EngineType.SUPERTONIC -> "supertonic:$supertonicSpeaker:$supertonicSteps"
        EngineType.REVERB -> "reverb:$reverbModel:$reverbVoice"
    }
}
