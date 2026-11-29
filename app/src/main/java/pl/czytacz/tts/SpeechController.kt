package pl.czytacz.tts

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import pl.czytacz.book.Book
import pl.czytacz.book.BookPos

/**
 * Reads a book aloud from a position: cuts chapters into sentence chunks, feeds them to the chosen
 * engine and publishes the word being spoken, moving on to the next chapter at the end of one.
 */
class SpeechController(private val context: Context, private val models: ModelManager) {

    data class State(
        val speaking: Boolean = false,
        val loading: Boolean = false,
        val chapter: Int = -1,
        val wordStart: Int = 0,
        val wordEnd: Int = 0,
        val error: String? = null,
        val engineLabel: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var engine: TtsEngine? = null
    private var engineKey: String? = null
    private var book: Book? = null
    private var chunks: List<Chunk> = emptyList()
    private var chapter = 0
    private var startJob: Job? = null
    private var nextId = 1
    private val idToChunk = HashMap<Int, Int>()

    /** Where reading would resume: the last word that started. */
    var lastPos: BookPos? = null
        private set

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** Engines may call back on any thread; all state changes happen on the main thread. */
    private val listener = object : TtsListener {
        override fun onUtteranceStart(id: Int) { main.post { utteranceStart(id) } }
        override fun onWord(id: Int, start: Int, end: Int) { main.post { word(id, start, end) } }
        override fun onUtteranceDone(id: Int) { main.post { utteranceDone(id) } }
        override fun onError(message: String) { main.post { _state.value = _state.value.copy(error = message) } }
    }

    private fun utteranceStart(id: Int) {
            val c = chunkOf(id) ?: return
            publishWord(c.start, minOf(c.end, c.start + firstWordLen(c.text)))
    }

    private fun word(id: Int, start: Int, end: Int) {
            val c = chunkOf(id) ?: return
            publishWord(c.start + start, c.start + end)
    }

    private fun utteranceDone(id: Int) {
            val idx = idToChunk[id] ?: return
            idToChunk.remove(id)
            if (idx == chunks.size - 1 && _state.value.speaking) {
                // End of chapter: continue with the next one.
                val b = book ?: return
                if (chapter + 1 < b.chapters.size) beginChapter(chapter + 1, 0) else stop()
            }
    }

    private fun firstWordLen(s: String) = s.indexOfFirst { it.isWhitespace() }.let { if (it < 0) s.length else it }

    private fun chunkOf(id: Int): Chunk? = idToChunk[id]?.let { chunks.getOrNull(it) }

    private fun publishWord(start: Int, end: Int) {
        if (!_state.value.speaking) return
        lastPos = BookPos(chapter, start)
        _state.value = _state.value.copy(chapter = chapter, wordStart = start, wordEnd = end)
    }

    private fun createEngine(s: TtsSettings): TtsEngine = when (s.engine) {
        EngineType.SYSTEM -> SystemTtsEngine(context, s.systemEngine, s.systemVoice)
        EngineType.PIPER -> {
            val v = ModelCatalog.byId(s.piperModel) ?: throw IllegalStateException("Wybierz głos Piper w ustawieniach czytania")
            if (!models.isInstalled(v)) throw IllegalStateException("Głos ${v.title} nie jest pobrany")
            PiperEngine(models.modelDir(v), v.title)
        }
        EngineType.SUPERTONIC -> {
            val v = ModelCatalog.supertonic.first()
            if (!models.isInstalled(v)) throw IllegalStateException("Model Supertonic 3 nie jest pobrany")
            SupertonicEngine(models.modelDir(v), s.supertonicSpeaker, s.supertonicSteps)
        }
        EngineType.REVERB -> {
            val v = ModelCatalog.byId(s.reverbModel) ?: throw IllegalStateException("Wybierz wariant Reverb")
            if (!models.isInstalled(v)) throw IllegalStateException("Model ${v.title} nie jest pobrany")
            ReverbEngine(models.modelDir(v), v.program!!)
        }
    }

    private fun maxChunk(s: TtsSettings) = when (s.engine) {
        EngineType.SYSTEM -> 400
        EngineType.REVERB -> 180
        else -> 260
    }

    fun start(b: Book, from: BookPos) {
        stopEngineOnly()
        book = b
        val settings = TtsSettings.load(context)
        _state.value = State(speaking = true, loading = true, chapter = from.chapter, wordStart = from.offset, wordEnd = from.offset)
        startJob = scope.launch {
            try {
                val key = settings.engineKey()
                if (engine == null || engineKey != key) {
                    engine?.release()
                    engine = null
                    val e = createEngine(settings)
                    e.init()
                    engine = e
                    engineKey = key
                }
                engine!!.speed = settings.speed
                engine!!.pitch = settings.pitch
                _state.value = _state.value.copy(loading = false, engineLabel = engine!!.label)
                ContextCompat.startForegroundService(context, Intent(context, ReadingService::class.java))
                beginChapter(from.chapter, from.offset)
            } catch (t: Throwable) {
                Log.e("Czytacz", "TTS start", t)
                engine?.release(); engine = null; engineKey = null
                _state.value = State(error = t.message ?: t.toString())
            }
        }
    }

    private fun beginChapter(index: Int, offset: Int) {
        val b = book ?: return
        val e = engine ?: return
        chapter = index
        chunks = TextSplitter.split(b.chapters[index].text, offset, maxChunk(TtsSettings.load(context)))
        idToChunk.clear()
        if (chunks.isEmpty()) {
            if (index + 1 < b.chapters.size) beginChapter(index + 1, 0) else stop()
            return
        }
        val utterances = chunks.mapIndexed { i, c ->
            val id = nextId++
            idToChunk[id] = i
            Utterance(id, c.text)
        }
        _state.value = _state.value.copy(chapter = index, wordStart = chunks[0].start, wordEnd = chunks[0].start)
        e.speak(utterances, listener)
    }

    private fun stopEngineOnly() {
        startJob?.cancel()
        engine?.stop()
        idToChunk.clear()
    }

    fun stop() {
        stopEngineOnly()
        _state.value = State(error = _state.value.error)
        context.stopService(Intent(context, ReadingService::class.java))
    }

    fun clearError() { _state.value = _state.value.copy(error = null) }

    /** Drops the loaded voice, e.g. after the model was deleted. */
    fun releaseEngine() {
        stop()
        engine?.release(); engine = null; engineKey = null
    }
}
