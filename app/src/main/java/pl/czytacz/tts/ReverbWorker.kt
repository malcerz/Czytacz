package pl.czytacz.tts

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/** Private service in :reverb. Model operations, including destroy, use one native thread. */
class ReverbWorker : Service() {
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private lateinit var messenger: Messenger
    private var core: ReverbCore? = null
    private var active: String? = null
    private var reportStage: ((String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        worker = HandlerThread("reverb-native").apply { start() }
        handler = Handler(worker.looper) { msg -> handle(msg); true }
        messenger = Messenger(handler)
    }
    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(msg: Message) {
        val b = msg.data
        val client = b.getString("client") ?: return
        if (!runCatching { UUID.fromString(client).toString() == client }.getOrDefault(false)) return
        val req = b.getInt("request")
        val response = msg.replyTo
        fun send(kind: Int, key: String? = null, value: String? = null) {
            val result = Message.obtain(null, kind).apply {
                data = Bundle().apply {
                    putString("client", client)
                    putInt("request", req)
                    if (key != null) putString(key, value)
                }
            }
            runCatching { response?.send(result) }
        }
        fun stage(s: String) {
            Log.i("CzytaczReverb", s)
            runCatching { File(cacheDir, "reverb-$client.stage").writeText(s) }
            send(STAGE, "stage", s)
        }
        try {
            when (msg.what) {
                INIT -> {
                    closeCore()
                    File(cacheDir, "reverb-backend-report.txt").delete()
                    active = client
                    reportStage = ::stage
                    val program = requireNotNull(b.getString("program"))
                    require(program in listOf("reverb_vulkan_int4.pte","reverb_xnnpack_8da8w.pte","reverb_qnn_int4_v73.pte")) { "Nieznany wariant Reverb" }
                    if (program.startsWith("reverb_qnn")) {
                        require(pl.czytacz.BuildConfig.ET_QNN) { "Zainstaluj APK qnn-test" }
                        stage("Inicjalizacja QNN HTP")
                        val dsp = File(filesDir, "qnn-dsp").apply { mkdirs() }
                        val skel = File(dsp, "libQnnHtpV73Skel.so")
                        assets.open("qnn/libQnnHtpV73Skel.so").use { input ->
                            val tmp = File(dsp, "skel.tmp")
                            tmp.outputStream().use { output -> input.copyTo(output) }
                            check(tmp.renameTo(skel)) { "Nie można zapisać biblioteki Hexagon" }
                        }
                        android.system.Os.setenv("ADSP_LIBRARY_PATH", dsp.absolutePath + ";" + applicationInfo.nativeLibraryDir + ";/vendor/lib/rfsa/adsp;/vendor/dsp;/system/lib/rfsa/adsp", true)
                    } else if (program.contains("vulkan")) {
                        require(!pl.czytacz.BuildConfig.ET_QNN) { "Ten APK ma backend QNN zamiast Vulkan" }
                    }
                    val dir = File(requireNotNull(b.getString("dir"))).canonicalFile
                    require(dir.path.startsWith(filesDir.resolve("models").canonicalPath + File.separator))
                    val voice = b.getString("voice")?.let { File(it).canonicalFile }
                    if (voice != null) require(voice.path.startsWith(noBackupFilesDir.resolve("reverb-voices").canonicalPath + File.separator))
                    Log.i("CzytaczReverb", "Backend program=$program ET=" + pl.czytacz.BuildConfig.ET_VERSION + " SoC=" + (if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE))
                    val e = ReverbCore(dir, program, voice) { reportStage?.invoke(it) }
                    core = e
                    e.init()
                    stage("Model gotowy")
                    send(OK)
                }
                SYNTH -> {
                    check(active == client && core != null) { "Silnik nie został załadowany" }
                    reportStage = ::stage
                    val text = requireNotNull(b.getString("text"))
                    val name = requireNotNull(b.getString("output"))
                    require(name == "reverb-$client-$req.pcm")
                    val e = checkNotNull(core)
                    e.speed = b.getFloat("speed", 1f).coerceIn(0.5f, 2.5f)
                    val cpuStart = android.os.Process.getElapsedCpuTime()
                    val audio = checkNotNull(e.synthesize(text) { false }) { "Brak dźwięku" }
                    val cpuMs = android.os.Process.getElapsedCpuTime() - cpuStart
                    val path = File(cacheDir, name)
                    DataOutputStream(path.outputStream().buffered()).use { output ->
                        output.writeInt(audio.sampleRate)
                        output.writeInt(audio.samples.size)
                        audio.samples.forEach { output.writeFloat(it) }
                        output.writeLong(cpuMs)
                    }
                    stage("Synteza zakończona")
                    send(OK)
                }
                CLOSE -> if (active == client) {
                    closeCore()
                    File(cacheDir, "reverb-$client.stage").delete()
                }
            }
        } catch (t: Throwable) {
            Log.e("CzytaczReverb", "worker failed", t)
            val last = runCatching { File(cacheDir, "reverb-$client.stage").readText().take(500) }.getOrDefault("")
            val error = "$last: " + (t.message ?: t.javaClass.simpleName)
            BackendReport.capture(this, error, t)
            send(ERROR, "error", error)
            if (msg.what == INIT) runCatching { closeCore() }
        }
    }
    private fun closeCore() {
        val previous = core
        core = null
        active = null
        reportStage = null
        previous?.close()
    }
    override fun onDestroy() {
        handler.post { runCatching { closeCore() }; worker.quitSafely() }
        super.onDestroy()
    }
    companion object {
        const val INIT = 1
        const val SYNTH = 2
        const val CLOSE = 3
        const val OK = 4
        const val ERROR = 5
        const val STAGE = 6
    }
}
