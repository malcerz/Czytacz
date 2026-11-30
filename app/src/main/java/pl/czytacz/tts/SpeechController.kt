package pl.czytacz.tts

import android.content.Context
import android.content.Intent
import android.util.Log
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        val bookId: String? = null,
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
    private var benchmarkJob: Job? = null
    data class BenchState(val running: Boolean = false, val label: String = "", val results: List<BenchmarkResult> = emptyList(), val error: String? = null)
    private val _bench = MutableStateFlow(BenchState())
    val bench: StateFlow<BenchState> = _bench
    private val initialization = Mutex()
    private var nextId = 1
    private var session = 0L
    private var lastBookId: String? = null
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { change ->
            if (change < 0 && _state.value.speaking) stop()
        }.build()
    private var hasFocus = false
    private val idToChunk = HashMap<Int, Int>()

    /** Where reading would resume: the last word that started. */
    var lastPos: BookPos? = null
        private set

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** Engines may call back on any thread; all state changes happen on the main thread. */
    private fun listener(token: Long) = object : TtsListener {
        override fun onUtteranceStart(id: Int) { main.post { if (token == session) utteranceStart(id) } }
        override fun onWord(id: Int, start: Int, end: Int) { main.post { if (token == session) word(id, start, end) } }
        override fun onUtteranceDone(id: Int) { main.post { if (token == session) utteranceDone(id) } }
        override fun onError(message: String) { main.post { if (token == session) fail(message) } }
    }

    private fun utteranceStart(id: Int) {
            val c = chunkOf(id) ?: return
            publishWord(c.start, minOf(c.end, c.start + firstWordLen(c.text)))
    }

    private fun word(id: Int, start: Int, end: Int) {
            val c = chunkOf(id) ?: return
            publishWord(c.start + start.coerceIn(0, c.text.length), c.start + end.coerceIn(0, c.text.length))
    }

    private fun utteranceDone(id: Int) {
            val idx = idToChunk[id] ?: return
            idToChunk.remove(id)
            if (idx == chunks.size - 1 && _state.value.speaking) {
                // End of chapter: continue with the next one.
                val b = book ?: return
                try {
                    if (chapter + 1 < b.chapters.size) beginChapter(chapter + 1, 0) else stop()
                } catch (e: Exception) { fail(e.message ?: e.toString()) }
            }
    }

    private fun firstWordLen(s: String) = s.indexOfFirst { it.isWhitespace() }.let { if (it < 0) s.length else it }

    private fun chunkOf(id: Int): Chunk? = idToChunk[id]?.let { chunks.getOrNull(it) }

    private fun publishWord(start: Int, end: Int) {
        if (!_state.value.speaking) return
        lastPos = BookPos(chapter, start)
        lastBookId = _state.value.bookId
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
            ReverbEngine(context, models.modelDir(v), v.program!!, s.reverbVoice?.let { VoiceProfiles(context).file(it).also { f -> require(f.isFile) { "Brak zapisanego głosu" } } })
        }
    }

    private fun maxChunk(s: TtsSettings) = when (s.engine) {
        EngineType.SYSTEM -> 400
        EngineType.REVERB -> 180
        else -> 260
    }

    fun resumePosition(bookId: String): BookPos? = lastPos?.takeIf { lastBookId == bookId }

    fun start(b: Book, from: BookPos, bookId: String? = null) {
        if (_bench.value.running) { _state.value = State(error = "Trwa benchmark TTS", bookId = bookId); return }
        if ((context as? pl.czytacz.CzytaczApp)?.voices?.status?.value?.busy == true) {
            _state.value = State(error = "Poczekaj na zakończenie tworzenia głosu", bookId = bookId)
            return
        }
        val previous = startJob
        stop()
        if (b.chapters.isEmpty()) return
        val token = session
        val index = from.chapter.coerceIn(b.chapters.indices)
        val position = BookPos(index, from.offset.coerceIn(0, b.chapters[index].text.length))
        book = b
        val settings = TtsSettings.load(context)
        _state.value = State(speaking = true, loading = true, chapter = index,
            wordStart = position.offset, wordEnd = position.offset, bookId = bookId)
        startJob = scope.launch {
            var candidate: TtsEngine? = null
            try {
                previous?.join()
                ensureActive()
                val key = settings.engineKey()
                if (engine == null || engineKey != key) {
                    engine?.release()
                    engine = null; engineKey = null
                    val e = createEngine(settings)
                    candidate = e
                    // Native initialization is not interruptible. Finish it before releasing.
                    initialization.withLock {
                        try {
                            ensureActive()
                            withContext(NonCancellable) { e.init() }
                            ensureActive()
                        } catch (t: Throwable) {
                            e.release(); candidate = null
                            throw t
                        }
                    }
                    engine = e
                    engineKey = key
                    candidate = null
                }
                val e = checkNotNull(engine)
                e.speed = settings.speed
                e.pitch = settings.pitch
                ContextCompat.startForegroundService(context, Intent(context, ReadingService::class.java))
                if (audioManager.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    error("Nie uzyskano dostępu do dźwięku")
                hasFocus = true
                _state.value = _state.value.copy(loading = false, engineLabel = e.label)
                beginChapter(position.chapter, position.offset)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                Log.e("Czytacz", "TTS start", t)
                if (token == session) fail(t.message ?: t.toString())
            } catch (t: LinkageError) {
                Log.e("Czytacz", "TTS native library", t)
                if (token == session) fail(t.message ?: t.toString())
            } finally {
                candidate?.release()
            }
        }
    }

    private fun fail(message: String) {
        val id = _state.value.bookId
        stop()
        engine?.release(); engine = null; engineKey = null
        _state.value = State(error = message, bookId = id)
    }

    private fun beginChapter(index: Int, offset: Int) {
        val b = book ?: return
        val e = engine ?: return
        chapter = index
        chunks = TextSplitter.split(b.chapters[chapter].text, offset, maxChunk(TtsSettings.load(context)))
        idToChunk.clear()
        while (chunks.isEmpty() && chapter + 1 < b.chapters.size) {
            chapter++
            chunks = TextSplitter.split(b.chapters[chapter].text, 0, maxChunk(TtsSettings.load(context)))
        }
        if (chunks.isEmpty()) { stop(); return }
        val utterances = chunks.mapIndexed { i, c ->
            val id = nextId++
            idToChunk[id] = i
            Utterance(id, c.text)
        }
        _state.value = _state.value.copy(chapter = chapter, wordStart = chunks[0].start, wordEnd = chunks[0].start)
        e.speak(utterances, listener(session))
    }

    private fun stopEngineOnly() {
        session++
        startJob?.cancel()
        engine?.stop()
        idToChunk.clear()
    }

    fun stop() {
        stopEngineOnly()
        _state.value = State(error = _state.value.error)
        if (hasFocus) { audioManager.abandonAudioFocusRequest(focusRequest); hasFocus = false }
        context.stopService(Intent(context, ReadingService::class.java))
    }

    fun clearError() { _state.value = _state.value.copy(error = null) }

    fun startBenchmark() {
        if (_bench.value.running || _state.value.speaking || _state.value.loading) return
        val s = TtsSettings.load(context)
        if (s.engine == EngineType.SYSTEM) return
        val previous = startJob
        releaseEngine()
        _bench.value = _bench.value.copy(running = true, label = s.engineKey(), error = null)
        benchmarkJob = scope.launch {
            var e: TtsEngine? = null
            try {
                previous?.join()
                val engine = createEngine(s)
                e = engine
                initialization.withLock { withContext(NonCancellable) { engine.init() } }
                ensureActive()
                val neural = engine as NeuralEngine
                neural.speed = 1f
                val result = neural.benchmark(context)
                val resultList = (_bench.value.results.filterNot { it.label == result.label } + result).takeLast(20)
                _bench.value = _bench.value.copy(results = resultList)
            } catch (t: CancellationException) { throw t }
            catch (t: Throwable) { _bench.value = _bench.value.copy(error = t.message ?: t.javaClass.simpleName) }
            finally {
                e?.release()
                _bench.value = _bench.value.copy(running = false)
            }
        }
    }

    fun cancelBenchmark() { benchmarkJob?.cancel() }

    /** Drops the loaded voice, e.g. after the model was deleted. */
    fun releaseEngine() {
        stop()
        engine?.release(); engine = null; engineKey = null
    }
}
