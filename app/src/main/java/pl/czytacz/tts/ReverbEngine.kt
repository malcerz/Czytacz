package pl.czytacz.tts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Native Reverb runs in a separate process. The reader owns playback. */
class ReverbEngine(
    private val context: Context, private val dir: File, private val programFile: String,
    private val customVoice: File? = null
) : NeuralEngine() {
    override val label = "Reverb · $programFile"
    private val id = UUID.randomUUID().toString()
    private val connected = CountDownLatch(1)
    private val replies = LinkedBlockingQueue<Message>()
    @Volatile private var remote: Messenger? = null
    @Volatile private var disconnected = false
    @Volatile private var stage = "Łączenie z procesem Reverb"
    @Volatile private var bound = false
    private var serial = 0
    private val startedAt = System.currentTimeMillis()
    private val reply = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.data.getString("client") != id) return@Handler true
        if (msg.what == ReverbWorker.STAGE) stage = msg.data.getString("stage") ?: stage
        else replies.offer(Message.obtain(msg))
        true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!disconnected) remote = Messenger(binder)
            connected.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName) { lost() }
        override fun onBindingDied(name: ComponentName) { lost() }
        override fun onNullBinding(name: ComponentName) { lost() }
        private fun lost() {
            remote = null
            disconnected = true
            connected.countDown()
        }
    }

    override suspend fun init() = withContext(Dispatchers.IO) {
        bound = context.bindService(Intent(context, ReverbWorker::class.java), connection, Context.BIND_AUTO_CREATE)
        check(bound && connected.await(30, TimeUnit.SECONDS) && remote != null) { failure() }
        request(ReverbWorker.INIT, Bundle().apply {
            putString("dir", dir.absolutePath)
            putString("program", programFile)
            putString("voice", customVoice?.absolutePath)
        }, 180_000)
        Unit
    }

    override fun spokenForm(word: String) = PolishNormalizer.word(PolishNormalizer.clean(word))

    override fun synthesize(text: String, isCancelled: () -> Boolean): Synthesized? {
        if (isCancelled()) return null
        val path = File(context.cacheDir, "reverb-$id-" + (serial + 1) + ".pcm")
        try {
            request(ReverbWorker.SYNTH, Bundle().apply {
                putString("text", text)
                putFloat("speed", speed)
                putString("output", path.name)
            }, 180_000)
            if (isCancelled()) return null
            return DataInputStream(path.inputStream().buffered()).use { input ->
                val rate = input.readInt()
                val count = input.readInt()
                require(rate == SAMPLE_RATE && count in 1..(SAMPLE_RATE * 20)) { "Nieprawidłowy plik dźwięku Reverb" }
                val samples = FloatArray(count) { input.readFloat() }
                Synthesized(samples, rate, input.readLong())
            }
        } finally { path.delete() }
    }

    private fun failure(): String {
        val detail = runCatching { File(context.cacheDir, "reverb-$id.stage").readText().take(500) }.getOrNull() ?: stage
        val exit = if (android.os.Build.VERSION.SDK_INT >= 30) runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                .firstOrNull { it.processName == context.packageName + ":reverb" && it.timestamp >= startedAt }
                ?.let { info ->
                    val report = NativeCrashReport.describe(info)
                    " Kod zakończenia: " + info.reason + ", status: " + info.status + ".\n" + report
                }.orEmpty()
        }.getOrDefault("") else ""
        return "Reverb ($programFile) · ET " + pl.czytacz.BuildConfig.ET_VERSION + ": proces nie odpowiada lub zakończył pracę. Etap: $detail.$exit " +
            "Jeśli to Vulkan INT4, sprawdź INT8 XNNPACK (CPU)."
    }

    private fun request(what: Int, data: Bundle, timeout: Long) {
        val req = ++serial
        data.putString("client", id)
        data.putInt("request", req)
        val msg = Message.obtain(null, what).apply { this.data = data; replyTo = reply }
        stage = if (what == ReverbWorker.INIT) "Inicjalizacja" else "Synteza"
        try { checkNotNull(remote) { failure() }.send(msg) }
        catch (e: android.os.RemoteException) { throw IllegalStateException(failure(), e) }
        val end = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < end) {
            check(!disconnected && remote != null) { failure() }
            val result = replies.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (result.data.getInt("request") != req) continue
            if (result.what == ReverbWorker.OK) return
            throw IllegalStateException("Reverb: " + (result.data.getString("error") ?: failure()))
        }
        error(failure())
    }

    override fun releaseModel() {
        try {
            remote?.send(Message.obtain(null, ReverbWorker.CLOSE).apply {
                data = Bundle().apply { putString("client", id) }
            })
        } catch (_: Exception) { }
        disconnected = true
        remote = null
        if (bound) {
            runCatching { context.unbindService(connection) }
            bound = false
        }
        File(context.cacheDir, "reverb-$id.stage").delete()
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
        const val MAX_FRAMES = 400
        const val VOICE = "pl_male_standard.json"
        const val TOKENIZER = "tokenizer.json"
        const val DECODER = "higgs_audio_2_decoder_xnnpack_fp32.pte"
    }
}
