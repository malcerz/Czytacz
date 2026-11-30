package pl.czytacz.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max

/** Synthesised audio of one utterance. */
class Synthesized(val samples: FloatArray, val sampleRate: Int, val workerCpuMs: Long = 0L)

/**
 * Base for on-device neural voices: a synthesis thread renders utterances ahead of playback, a
 * player thread streams them to an [AudioTrack], and a ticker on the main thread maps the
 * playback position to the word being spoken.
 *
 * Neural voices give no word timings, so each word gets a share of the utterance's speech time
 * proportional to its spoken length, with extra time for punctuation pauses. Leading and trailing
 * silence is measured from the audio and excluded.
 */
abstract class NeuralEngine : TtsEngine {

    /** Renders [text] (already normalised for speech). Return null if [isCancelled] became true. */
    protected abstract fun synthesize(text: String, isCancelled: () -> Boolean): Synthesized?

    /** The text an engine should actually speak for one page word. */
    protected open fun spokenForm(word: String): String = word

    @Volatile override var speed = 1f
    @Volatile override var pitch = 1f

    private class Job(val generation: Int, val utt: Utterance, val listener: TtsListener, val bench: BenchmarkWork? = null)
    private class BenchmarkWork(val context: android.content.Context, val result: kotlinx.coroutines.CompletableDeferred<BenchmarkResult>)
    private class Segment(
        val job: Job, val startFrame: Long, val endFrame: Long, val sampleRate: Int,
        val words: List<WordSpan>, val wordStartSec: DoubleArray,
    ) {
        var started = false
        var lastWord = -1
    }

    private val generation = AtomicInteger(0)
    private val synthQueue = LinkedBlockingDeque<Job>()
    private val playQueue = LinkedBlockingDeque<Pair<Job, Synthesized>>(2)
    private val segments = ArrayList<Segment>()
    private val audioLock = Any()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var track: AudioTrack? = null
    @Volatile private var trackRate = 0
    @Volatile private var framesWritten = 0L
    @Volatile private var running = true

    private val synthThread = Thread({
        try {
        while (running) {
            val job = try { synthQueue.take() } catch (_: InterruptedException) { continue }
            if (job.generation != generation.get()) { job.bench?.result?.cancel(); continue }
            val bench = job.bench
            if (bench != null) {
                try {
                    bench.result.complete(TtsBenchmark.run(bench.context, label, { !running || job.generation != generation.get() || !bench.result.isActive }) { text, cancelled ->
                        val words = TextSplitter.words(text)
                        val spoken = words.joinToString(" ") { spokenForm(text.substring(it.start, it.end)) }
                        synthesize(spoken, cancelled)
                    })
                } catch (t: Throwable) { bench.result.completeExceptionally(t) }
                continue
            }
            try {
                val words = TextSplitter.words(job.utt.text)
                val spoken = words.joinToString(" ") { spokenForm(job.utt.text.substring(it.start, it.end)) }
                val audio = synthesize(spoken) { job.generation != generation.get() || !running }
                if (job.generation != generation.get() || !running) continue
                check(audio != null && audio.samples.isNotEmpty() && audio.sampleRate > 0) { "Silnik nie wygenerował dźwięku" }
                if (job.generation != generation.get()) continue
                playQueue.putLast(job to audio)
            } catch (t: Throwable) {
                Log.e("Czytacz", "synthesis failed", t)
                if (running && job.generation == generation.get()) main.post {
                    if (running && job.generation == generation.get()) job.listener.onError(t.message ?: t.toString())
                }
            }
        }
        } finally {
            runCatching { releaseModel() }.onFailure { Log.e("Czytacz", "model release failed", it) }
        }
    }, "tts-synth")

    private val playThread = Thread({
        try {
            while (running) {
                val (job, audio) = try { playQueue.take() } catch (_: InterruptedException) { continue }
                if (job.generation != generation.get()) continue
                try {
                    val t = synchronized(audioLock) {
                        if (!running || job.generation != generation.get()) null
                        else ensureTrack(audio.sampleRate, job.generation)
                    } ?: continue
                    val words = TextSplitter.words(job.utt.text)
                    val times = wordTimes(job.utt.text, words, audio)
                    synchronized(audioLock) {
                        if (running && job.generation == generation.get()) {
                            segments += Segment(job, framesWritten, framesWritten + audio.samples.size, audio.sampleRate, words, times)
                        }
                    }
                    var off = 0
                    val block = (audio.sampleRate / 10).coerceAtLeast(1)
                    while (off < audio.samples.size && job.generation == generation.get() && running) {
                        val n = minOf(block, audio.samples.size - off)
                        val w = synchronized(audioLock) {
                            if (!running || job.generation != generation.get()) 0
                            else t.write(audio.samples, off, n, AudioTrack.WRITE_NON_BLOCKING).also {
                                if (it > 0) framesWritten += it
                            }
                        }
                        check(w >= 0) { "Błąd AudioTrack: $w" }
                        if (w == 0) Thread.sleep(10) else off += w
                    }
                } catch (_: InterruptedException) {
                    // stop/release can wake the player.
                } catch (t: Throwable) {
                    Log.e("Czytacz", "playback failed", t)
                    main.post {
                        if (running && job.generation == generation.get()) job.listener.onError(t.message ?: t.toString())
                    }
                }
            }
        } finally {
            synchronized(audioLock) {
                track?.let { runCatching { it.release() } }
                track = null
            }
        }
    }, "tts-play")

    private val ticker = object : Runnable {
        override fun run() {
            try { tick() } catch (e: Exception) { Log.w("Czytacz", "tick", e) }
            if (running) main.postDelayed(this, 30)
        }
    }

    init {
        synthThread.isDaemon = true; playThread.isDaemon = true
        synthThread.start(); playThread.start()
        main.post(ticker)
    }

    @Volatile private var trackGeneration = -1

    /** Called on the player thread only. A new generation (after stop) always gets a fresh track. */
    private fun ensureTrack(rate: Int, gen: Int): AudioTrack {
        track?.let { if (trackRate == rate && trackGeneration == gen) return it }
        track?.let { old ->
            check(trackGeneration != gen) { "Zmiana częstotliwości próbkowania w trakcie sesji" }
            track = null
            old.stop(); old.release()
        }
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(max(min, rate * 4 / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        segments.clear()
        framesWritten = 0
        try {
            check(t.state == AudioTrack.STATE_INITIALIZED) { "Nie można uruchomić AudioTrack" }
            t.play()
        } catch (e: Throwable) { t.release(); throw e }
        trackRate = rate; trackGeneration = gen
        track = t
        return t
    }

    private fun tick(): Unit = synchronized(audioLock) {
        val t = track ?: return@synchronized
        val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val done = ArrayList<Segment>()
        val snapshot = segments.toList()
        for (s in snapshot) {
            if (s.job.generation != generation.get()) { done += s; continue }
            if (head < s.startFrame) break
            if (!s.started) { s.started = true; s.job.listener.onUtteranceStart(s.job.utt.id) }
            val sec = (head - s.startFrame).toDouble() / s.sampleRate
            var w = s.lastWord.coerceAtLeast(0)
            while (w + 1 < s.wordStartSec.size && s.wordStartSec[w + 1] <= sec) w++
            if (w != s.lastWord && w < s.words.size) {
                s.lastWord = w
                s.job.listener.onWord(s.job.utt.id, s.words[w].start, s.words[w].end)
            }
            if (head >= s.endFrame) { done += s; s.job.listener.onUtteranceDone(s.job.utt.id) }
        }
        if (done.isNotEmpty()) segments.removeAll(done.toSet())
        Unit
    }

    private fun wordTimes(text: String, words: List<WordSpan>, audio: Synthesized): DoubleArray {
        val x = audio.samples
        val threshold = 0.015f
        var first = 0
        while (first < x.size && abs(x[first]) < threshold) first++
        var last = x.size - 1
        while (last > first && abs(x[last]) < threshold) last--
        val lead = first.toDouble() / audio.sampleRate
        val speech = max(0.05, (last - first).toDouble() / audio.sampleRate)
        val weights = DoubleArray(words.size) { i ->
            val w = text.substring(words[i].start, words[i].end)
            val spoken = spokenForm(w)
            var weight = spoken.count { it.isLetterOrDigit() }.toDouble() + 1.0
            val tail = w.lastOrNull()
            weight += when (tail) {
                ',', ':', '–', '—' -> 2.5
                '.', '!', '?', '…', ';' -> 4.0
                else -> 0.0
            }
            weight
        }
        val total = weights.sum().coerceAtLeast(1.0)
        val starts = DoubleArray(words.size)
        var acc = 0.0
        for (i in words.indices) {
            starts[i] = lead + speech * acc / total
            acc += weights[i]
        }
        return starts
    }

    override fun speak(utterances: List<Utterance>, listener: TtsListener) {
        val g = generation.get()
        for (u in utterances) synthQueue.putLast(Job(g, u, listener))
    }

    suspend fun benchmark(context: android.content.Context): BenchmarkResult {
        val result = kotlinx.coroutines.CompletableDeferred<BenchmarkResult>()
        val listener = object : TtsListener {
            override fun onUtteranceStart(id: Int) {}
            override fun onWord(id: Int, start: Int, end: Int) {}
            override fun onUtteranceDone(id: Int) {}
            override fun onError(message: String) {}
        }
        synthQueue.putLast(Job(generation.get(), Utterance(-1, ""), listener, BenchmarkWork(context, result)))
        try { return result.await() } finally { result.cancel() }
    }

    override fun stop() {
        generation.incrementAndGet()
        synthQueue.forEach { it.bench?.result?.cancel() }
        synthQueue.clear()
        playQueue.clear()
        synchronized(audioLock) {
            segments.clear()
            try { track?.let { it.pause(); it.flush() } } catch (_: IllegalStateException) {}
        }
    }

    override fun release() {
        stop()
        running = false
        main.removeCallbacks(ticker)
        // Native model belongs to the synthesis thread; AudioTrack to the player thread.
        // Each releases its own resources in finally, after any in-flight call finishes.
        synthThread.interrupt(); playThread.interrupt()
    }

    protected abstract fun releaseModel()
}
