package pl.czytacz.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Info about a system voice for the picker. */
data class SystemVoice(val name: String, val label: String, val offline: Boolean, val gender: String?)

/**
 * Android's TextToSpeech. Word highlighting comes from [UtteranceProgressListener.onRangeStart],
 * which Google's engine and most others report for every word.
 */
class SystemTtsEngine(
    private val context: Context,
    private val enginePackage: String?,
    private val voiceName: String?,
) : TtsEngine {
    private var tts: TextToSpeech? = null
    @Volatile private var listener: TtsListener? = null
    private val activeIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    override val label = "Systemowy TTS"
    override var speed = 1f
        set(v) { field = v; tts?.setSpeechRate(v) }
    override var pitch = 1f
        set(v) { field = v; tts?.setPitch(v) }

    override suspend fun init() {
        val engine = suspendCancellableCoroutine<TextToSpeech> { cont ->
            var created: TextToSpeech? = null
            created = TextToSpeech(context, { status ->
                if (status == TextToSpeech.SUCCESS && created != null && cont.isActive) cont.resume(created!!)
                else {
                    created?.shutdown()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Nie udało się uruchomić systemowego TTS"))
                }
            }, enginePackage?.takeIf { it.isNotEmpty() })
            cont.invokeOnCancellation { created?.shutdown() }
        }
        tts = engine
        val pl = Locale.forLanguageTag("pl-PL")
        val voice = voiceName?.let { n -> engine.voices?.firstOrNull { it.name == n } }
        if (voice != null) engine.voice = voice
        else if (engine.isLanguageAvailable(pl) < TextToSpeech.LANG_AVAILABLE) {
            throw IllegalStateException("Silnik nie ma polskiego głosu. Zainstaluj dane głosu polskiego w ustawieniach systemu.")
        } else engine.language = pl
        engine.setSpeechRate(speed)
        engine.setPitch(pitch)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) { if (activeIds.contains(utteranceId)) listener?.onUtteranceStart(utteranceId.toInt()) }
            override fun onDone(utteranceId: String) { if (activeIds.remove(utteranceId)) listener?.onUtteranceDone(utteranceId.toInt()) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) { if (activeIds.remove(utteranceId)) listener?.onError("Błąd syntezy mowy") }
            override fun onError(utteranceId: String, errorCode: Int) { if (activeIds.remove(utteranceId)) listener?.onError("Błąd syntezy mowy ($errorCode)") }
            override fun onRangeStart(utteranceId: String, start: Int, end: Int, frame: Int) {
                if (activeIds.contains(utteranceId)) listener?.onWord(utteranceId.toInt(), start, end)
            }
            override fun onStop(utteranceId: String, interrupted: Boolean) {}
        })
    }

    override fun speak(utterances: List<Utterance>, listener: TtsListener) {
        this.listener = listener
        val engine = tts ?: return
        for (u in utterances) {
            val id = u.id.toString()
            activeIds.add(id)
            if (engine.speak(u.text, TextToSpeech.QUEUE_ADD, Bundle(), id) == TextToSpeech.ERROR) {
                activeIds.remove(id); listener.onError("Nie udało się dodać wypowiedzi do TTS"); return
            }
        }
    }

    override fun stop() { activeIds.clear(); tts?.stop() }

    override fun release() {
        activeIds.clear(); listener = null
        tts?.stop(); tts?.shutdown(); tts = null
    }

    companion object {
        /** Google voice ids whose gender is known (pl-pl-x-<id>-local / -network). */
        private val googleGender = mapOf("afb" to "kobieta", "oda" to "kobieta", "zfg" to "kobieta", "bmg" to "mężczyzna", "jmk" to "mężczyzna")

        fun describe(v: Voice): SystemVoice {
            val features = v.features ?: emptySet()
            val gender = when {
                features.any { it.contains("female", true) } -> "kobieta"
                features.any { it.contains("male", true) } -> "mężczyzna"
                else -> googleGender.entries.firstOrNull { v.name.contains("-x-${it.key}") }?.value
            }
            val offline = !v.isNetworkConnectionRequired
            val label = buildString {
                append(v.name)
                if (gender != null) append(" · ").append(gender)
                append(if (offline) " · offline" else " · online")
            }
            return SystemVoice(v.name, label, offline, gender)
        }

        /** Lists installed TTS engines and the Polish voices of one of them. */
        suspend fun inspect(context: Context, enginePackage: String?): Pair<List<TextToSpeech.EngineInfo>, List<SystemVoice>> {
            val engine = suspendCancellableCoroutine<TextToSpeech?> { cont ->
                var created: TextToSpeech? = null
                created = TextToSpeech(context, { status ->
                    if (status == TextToSpeech.SUCCESS && cont.isActive) cont.resume(created)
                    else { created?.shutdown(); if (cont.isActive) cont.resume(null) }
                }, enginePackage?.takeIf { it.isNotEmpty() })
                cont.invokeOnCancellation { created?.shutdown() }
            } ?: return emptyList<TextToSpeech.EngineInfo>() to emptyList()
            return try {
                val engines = engine.engines
                val voices = (engine.voices ?: emptySet())
                    .filter { it.locale.language == "pl" }
                    .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))
                    .map { describe(it) }
                engines to voices
            } finally {
                engine.shutdown()
            }
        }
    }
}
