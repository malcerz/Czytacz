package pl.czytacz.tts

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/** Downloads and stores voice models under files/models/<variant id>. */
class ModelManager(private val context: Context) {
    data class Progress(val id: String, val bytes: Long, val total: Long, val stage: String)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress

    private val root get() = File(context.filesDir, "models").apply { mkdirs() }

    fun dir(v: ModelVariant) = File(root, v.id)

    fun isInstalled(v: ModelVariant) = File(dir(v), ".complete").exists()

    /** Folder that holds the model files (archives unpack into a sub-folder). */
    fun modelDir(v: ModelVariant): File {
        val d = dir(v)
        if (v.files.any { it.extract }) {
            d.listFiles()?.firstOrNull { it.isDirectory }?.let { return it }
        }
        return d
    }

    fun delete(v: ModelVariant) { dir(v).deleteRecursively() }

    suspend fun download(v: ModelVariant) = withContext(Dispatchers.IO) {
        val d = dir(v)
        d.deleteRecursively(); d.mkdirs()
        val total = v.sizeBytes
        var done = 0L
        try {
            for (f in v.files) {
                val target = File(d, f.name)
                fetch(f.url, target) { n -> _progress.value = Progress(v.id, done + n, total, "Pobieranie ${f.name}") }
                done += target.length()
                if (f.extract) {
                    _progress.value = Progress(v.id, done, total, "Rozpakowywanie")
                    untarBz2(target, d)
                    target.delete()
                }
            }
            File(d, ".complete").writeText("ok")
        } catch (t: Throwable) {
            d.deleteRecursively()
            throw t
        } finally {
            _progress.value = null
        }
    }

    private suspend fun fetch(url: String, target: File, onProgress: (Long) -> Unit) {
        var current = url
        var conn: HttpURLConnection
        var redirects = 0
        while (true) {
            conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "Czytacz/0.1 (Android)")
            val code = conn.responseCode
            if (code in 300..399) {
                current = URL(URL(current), conn.getHeaderField("Location")).toString()
                conn.disconnect()
                if (++redirects > 8) error("Za dużo przekierowań")
                continue
            }
            if (code != 200) error("Błąd pobierania ($code): $url")
            break
        }
        conn.inputStream.use { input ->
            target.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                var n = 0L
                var last = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val r = input.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    n += r
                    if (n - last > 256 * 1024) { onProgress(n); last = n }
                }
                onProgress(n)
            }
        }
    }

    private fun untarBz2(archive: File, dest: File) {
        val canonical = dest.canonicalPath
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive), 1 shl 16))).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                val out = File(dest, e.name)
                if (!out.canonicalPath.startsWith(canonical)) continue // no path traversal
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { tar.copyTo(it) }
            }
        }
    }
}
