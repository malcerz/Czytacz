package pl.czytacz.npu

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.system.Os
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors

class NpuActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var engine: NpuReverb? = null
    private var engineFiles: NpuReverb.ModelFiles? = null

    private val logLines = mutableStateListOf<String>()
    private var busy by mutableStateOf(false)
    private var refresh by mutableIntStateOf(0)
    private var chosenBackbone by mutableStateOf<String?>(null)

    private val stageFile by lazy { File(filesDir, "last_stage.txt") }

    private fun log(s: String) {
        runCatching { stageFile.writeText(s) }
        android.util.Log.i("ReverbNpu", s)
        runOnUiThread { logLines += s }
    }

    /** Download/CzytaczNPU when "all files" access is granted, otherwise the app's own external folder. */
    private fun modelDir(): File {
        val dir = if (Environment.isExternalStorageManager())
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CzytaczNPU")
        else File(getExternalFilesDir(null), "models")
        dir.mkdirs()
        return dir
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The DSP loader finds libQnnHtpV73Skel.so by path. Must be set before the first QNN load.
        val defaults = "/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp"
        Os.setenv("ADSP_LIBRARY_PATH", applicationInfo.nativeLibraryDir + ";" + defaults, true)
        val previous = runCatching { stageFile.readText() }.getOrNull()
        if (previous != null && previous != DONE)
            logLines += "Poprzednie uruchomienie przerwało się (awaria natywna?) na etapie: $previous"
        logLines += deviceInfo()
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }

    override fun onResume() { super.onResume(); refresh++ }

    override fun onDestroy() {
        worker.execute { runCatching { engine?.close() } }
        worker.shutdown()
        super.onDestroy()
    }

    private fun deviceInfo(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
        val libs = File(applicationInfo.nativeLibraryDir).list()?.filter { it.startsWith("libQnnHtpV") && it.endsWith("Skel.so") }?.sorted()
        val rpc = listOf("/vendor/lib64/libcdsprpc.so", "/system/vendor/lib64/libcdsprpc.so").any { File(it).exists() }
        return "Urządzenie: ${Build.MODEL}, SoC: $soc (SM8635 = Hexagon V73)\n" +
            "Środowisko: ${BuildConfig.RUNTIME}, QNN runtime ${BuildConfig.QNN_RUNTIME}, commit ${BuildConfig.BUILD_COMMIT}\n" +
            "Skel w APK: ${libs?.joinToString() ?: "brak"} · libcdsprpc: ${if (rpc) "jest" else "nie znaleziono"}"
    }

    // --- model files ---

    private enum class Kind { BACKBONE, DECODER, TOKENIZER, VOICE, UNKNOWN }

    private fun pteMethods(f: File): List<String> = runCatching { PteShapes.read(f).map { it.name } }.getOrElse {
        // PteShapes rejects non-tensor inputs; fall back to a name scan for the decoder.
        emptyList()
    }

    private fun classify(f: File): Kind {
        val n = f.name.lowercase()
        return when {
            n.endsWith(".pte") && n.startsWith("reverb_qnn") -> Kind.BACKBONE
            n.endsWith(".pte") && n.contains("decoder") -> Kind.DECODER
            n.endsWith(".pte") -> if ("prefill" in pteMethods(f)) Kind.BACKBONE else Kind.DECODER
            n.endsWith(".json") -> {
                val head = RandomAccessFile(f, "r").use { r -> ByteArray(minOf(r.length(), 4096L).toInt()).also { r.readFully(it) } }.toString(Charsets.UTF_8)
                when {
                    head.contains("\"added_tokens\"") || head.contains("\"model\"") || n == "tokenizer.json" -> Kind.TOKENIZER
                    else -> runCatching { if (JSONObject(f.readText()).has("codes")) Kind.VOICE else Kind.UNKNOWN }.getOrDefault(Kind.UNKNOWN)
                }
            }
            else -> Kind.UNKNOWN
        }
    }

    private fun scan(): Map<Kind, List<File>> =
        (modelDir().listFiles()?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") } ?: emptyList())
            .groupBy { runCatching { classify(it) }.getOrDefault(Kind.UNKNOWN) }

    private fun selectedFiles(found: Map<Kind, List<File>>): NpuReverb.ModelFiles? {
        val backbones = found[Kind.BACKBONE].orEmpty()
        val backbone = backbones.firstOrNull { it.name == chosenBackbone }
            ?: backbones.firstOrNull { it.name.contains("v73") } ?: backbones.firstOrNull() ?: return null
        val decoder = found[Kind.DECODER]?.firstOrNull() ?: return null
        val tokenizer = found[Kind.TOKENIZER]?.firstOrNull() ?: return null
        val voices = found[Kind.VOICE].orEmpty()
        val voice = voices.firstOrNull { it.name == "pl_male_standard.json" } ?: voices.firstOrNull() ?: return null
        return NpuReverb.ModelFiles(backbone, decoder, tokenizer, voice)
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment ?: "plik"

    private fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        busy = true
        worker.execute {
            val dir = modelDir()
            for (uri in uris) {
                try {
                    val name = displayName(uri).replace('/', '_')
                    val target = File(dir, name)
                    val part = File(dir, "$name.part")
                    log("Kopiowanie $name → ${dir.path}")
                    contentResolver.openInputStream(uri)!!.use { input -> part.outputStream().use { input.copyTo(it, 1 shl 20) } }
                    if (target.exists()) target.delete()
                    check(part.renameTo(target)) { "Nie można zapisać $name" }
                    val kind = classify(target)
                    log("$name: ${target.length() / 1_000_000} MB, rozpoznano: ${label(kind)}")
                } catch (t: Throwable) {
                    log("Błąd kopiowania: ${t.message ?: t.javaClass.simpleName}")
                }
            }
            runOnUiThread { busy = false; refresh++ }
        }
    }

    private fun label(k: Kind) = when (k) {
        Kind.BACKBONE -> "program Reverb QNN (NPU)"
        Kind.DECODER -> "dekoder Higgs Audio 2"
        Kind.TOKENIZER -> "tokenizer"
        Kind.VOICE -> "profil głosu"
        Kind.UNKNOWN -> "nieznany plik"
    }

    // --- inference ---

    private fun speak(files: NpuReverb.ModelFiles) {
        busy = true
        worker.execute {
            try {
                if (engine == null || engineFiles != files) {
                    engine?.close(); engine = null
                    log("Wczytywanie: ${files.backbone.name}")
                    val e = NpuReverb(files, ::log)
                    try { e.load() } catch (t: Throwable) { runCatching { e.close() }; throw t }
                    engine = e; engineFiles = files
                }
                val t0 = System.nanoTime()
                val audio = checkNotNull(engine).synthesize(TEST_SENTENCE)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val seconds = audio.size / NpuReverb.SAMPLE_RATE.toDouble()
                log("Synteza: $ms ms na %.1f s mowy (%.2f× czasu rzeczywistego)".format(seconds, seconds * 1000 / ms))
                val wav = File(modelDir(), "test_npu.wav")
                runCatching { writeWav(wav, audio) }.onSuccess { log("Zapisano ${wav.path}") }
                play(audio)
                log(DONE)
            } catch (t: Throwable) {
                android.util.Log.e("ReverbNpu", "failed", t)
                log("BŁĄD: ${t.javaClass.simpleName}: ${t.message}")
                nativeLog().forEach { log(it) }
                runCatching { stageFile.writeText(DONE) }
            } finally {
                runOnUiThread { busy = false }
            }
        }
    }

    /** QNN reports the real reason (error code, VTCM, SoC) only to logcat; an app may read its own process log. */
    private fun nativeLog(): List<String> = runCatching {
        val p = ProcessBuilder("logcat", "-d", "-v", "tag", "--pid=${android.os.Process.myPid()}", "-t", "2000")
            .redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader().readLines()
        p.waitFor()
        val keep = Regex("qnn|htp|dsp|rpc|vtcm|context|executorch|soc|arch", RegexOption.IGNORE_CASE)
        listOf("--- logcat (QNN) ---") + lines.filter { keep.containsMatchIn(it) && !it.contains("ReverbNpu") }.takeLast(60)
    }.getOrElse { listOf("logcat niedostępny: ${it.message}") }

    private fun play(samples: FloatArray) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(NpuReverb.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 4)
            .build()
        try {
            track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
            track.play()
            Thread.sleep(samples.size * 1000L / NpuReverb.SAMPLE_RATE + 300)
        } finally { track.release() }
    }

    private fun writeWav(f: File, samples: FloatArray) {
        DataOutputStream(f.outputStream().buffered()).use { o ->
            fun le32(v: Int) = o.writeInt(Integer.reverseBytes(v))
            fun le16(v: Int) = o.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
            val data = samples.size * 2
            o.writeBytes("RIFF"); le32(36 + data); o.writeBytes("WAVEfmt "); le32(16); le16(1); le16(1)
            le32(NpuReverb.SAMPLE_RATE); le32(NpuReverb.SAMPLE_RATE * 2); le16(2); le16(16)
            o.writeBytes("data"); le32(data)
            for (s in samples) le16((s.coerceIn(-1f, 1f) * 32767).toInt())
        }
    }

    // --- UI ---

    @Composable
    private fun Screen() {
        @Suppress("UNUSED_EXPRESSION") refresh
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { import(it) }
        val dir = modelDir()
        val found = scan()
        val files = selectedFiles(found)
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Reverb na NPU (Hexagon, QNN)", style = MaterialTheme.typography.headlineSmall)

            Card { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("1. Pobierz pliki (pierwszy raz)", style = MaterialTheme.typography.titleMedium)
                Text("Snapdragon 8s Gen 3 (SM8635) ma NPU Hexagon V73, więc wybierz wersję v73. Pliki zapisz w Pobranych.",
                    style = MaterialTheme.typography.bodySmall)
                for ((title, url) in LINKS) Link(title, url)
            } }

            Card { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("2. Folder modeli", style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(dir.path, fontFamily = FontFamily.Monospace, fontSize = 13.sp) }
                if (!Environment.isExternalStorageManager()) {
                    Text("Bez dostępu do plików modele trafiają do folderu aplikacji (usuwany przy odinstalowaniu). " +
                        "Nadaj dostęp, aby używać Download/CzytaczNPU.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = {
                        startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                    }) { Text("Nadaj dostęp do plików") }
                }
                Button(enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text("Wybierz pliki modelu…") }
                Text("Możesz zaznaczyć kilka plików naraz. Zostaną skopiowane do folderu powyżej. " +
                    "Pliki wrzucone do tego folderu ręcznie też zostaną znalezione.", style = MaterialTheme.typography.bodySmall)
                Status("Program NPU (.pte)", files?.backbone ?: found[Kind.BACKBONE]?.firstOrNull())
                for (b in found[Kind.BACKBONE].orEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = files?.backbone == b || (files == null && chosenBackbone == b.name), onClick = { chosenBackbone = b.name })
                    Text(b.name, fontSize = 13.sp)
                }
                Status("Dekoder Higgs (.pte)", found[Kind.DECODER]?.firstOrNull())
                Status("tokenizer.json", found[Kind.TOKENIZER]?.firstOrNull())
                Status("Głos (pl_male_standard.json)", files?.voice ?: found[Kind.VOICE]?.firstOrNull())
                OutlinedButton(onClick = { refresh++ }) { Text("Odśwież") }
            } }

            Card { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("3. Test", style = MaterialTheme.typography.titleMedium)
                Text("„$TEST_SENTENCE”", style = MaterialTheme.typography.bodyMedium)
                Button(enabled = !busy && files != null, onClick = { speak(files!!) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "Pracuję…" else "Powiedz zdanie testowe")
                }
                if (files == null) Text("Brakuje plików modelu (patrz punkt 2).", color = MaterialTheme.colorScheme.error)
            } }

            Text("Dziennik", style = MaterialTheme.typography.titleMedium)
            SelectionContainer {
                Text(logLines.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        }
    }

    @Composable
    private fun Status(title: String, f: File?) {
        Text((if (f != null) "✓ " else "✗ ") + title + (f?.let { ": ${it.name} (${it.length() / 1_000_000} MB)" } ?: ": brak"),
            color = if (f != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error, fontSize = 14.sp)
    }

    @Composable
    private fun Link(title: String, url: String) {
        Text(buildAnnotatedString {
            withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary,
                textDecoration = TextDecoration.Underline)))) { append(title) }
        }, fontSize = 15.sp)
    }

    companion object {
        const val DONE = "OK"
        const val TEST_SENTENCE = "Dzień dobry! To jest zdanie testowe, wypowiedziane przez model Reverb na procesorze neuronowym telefonu."
        private const val HF = "https://huggingface.co/software-mansion/Reverb-TTS/resolve/v1.0.0"
        val LINKS = listOf(
            "Program NPU: reverb_qnn_int4_v73.pte (234 MB)" to "$HF/model/executorch/qnn/int4/reverb_qnn_int4_v73.pte",
            "Dekoder: higgs_audio_2_decoder_xnnpack_fp32.pte (89 MB)" to "https://github.com/malcerz/czytacz/raw/models/higgs_audio_2_decoder_xnnpack_fp32.pte",
            "tokenizer.json (2 MB)" to "$HF/model/tokenizer.json",
            "Głos: pl_male_standard.json (9 kB)" to "$HF/voices/pl_male_standard.json",
            "Wszystkie programy QNN (v69–v81) na Hugging Face" to "https://huggingface.co/software-mansion/Reverb-TTS/tree/v1.0.0/model/executorch/qnn/int4",
        )
    }
}
