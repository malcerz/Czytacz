package pl.czytacz.tts

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.util.UUID
import kotlin.math.*

class VoiceProfiles(private val context: Context) {
    data class Profile(val id: String, val name: String)
    data class Status(val busy: Boolean = false, val message: String? = null, val created: String? = null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status
    private val root get() = File(context.noBackupFilesDir, "reverb-voices").apply { mkdirs() }
    fun file(id: String): File {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) { "Nieprawidłowy identyfikator głosu" }
        return File(root, "$id.json")
    }
    fun all(): List<Profile> = root.listFiles()?.mapNotNull { f ->
        if (f.extension != "json") null else runCatching {
            val id = f.nameWithoutExtension
            Profile(id, JSONObject(file(id).readText()).getString("name"))
        }.getOrNull()
    }?.sortedBy { it.name.lowercase() } ?: emptyList()
    @Synchronized fun delete(id: String) { if (!_status.value.busy) file(id).delete() }
    @Synchronized fun consumeCreated() { if (!_status.value.busy) _status.value = _status.value.copy(created = null) }
    @Synchronized fun create(uri: Uri, name: String, transcript: String, encoder: File) {
        if (_status.value.busy) return
        val label = name.trim().take(80)
        val text = transcript.trim().replace(Regex("\\s+"), " ")
        if (label.isBlank() || text.isBlank() || text.length > 1200 || text.contains("<|")) {
            _status.value = Status(message = "Podaj nazwę oraz dokładny tekst próbki (do 1200 znaków)"); return
        }
        if (!encoder.isFile) { _status.value = Status(message = "Najpierw pobierz enkoder głosu"); return }
        _status.value = Status(busy = true, message = "Wczytywanie próbki…")
        scope.launch {
            try {
                val clip = context.contentResolver.openInputStream(uri)?.use { WavReference.read(it) } ?: error("Nie można otworzyć WAV")
                val mono = WavReference.resample(clip.samples, clip.rate, 24000)
                val frames = (mono.size / 960).coerceIn(75, 500)
                val wav24 = mono.copyOf(frames*960)
                val wav16 = WavReference.resample(wav24, 24000, 16000)
                _status.value = Status(true, "Kodowanie głosu na CPU…")
                val env = OrtEnvironment.getEnvironment()
                val codes = OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(4)
                    options.setInterOpNumThreads(1)
                    env.createSession(encoder.absolutePath, options).use { session ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(wav24), longArrayOf(1,1,wav24.size.toLong())).use { a ->
                            OnnxTensor.createTensor(env, FloatBuffer.wrap(wav16), longArrayOf(1,wav16.size.toLong())).use { b ->
                                session.run(mapOf("wav24" to a, "wav16" to b)).use { result ->
                                    val tensor = result[0] as OnnxTensor
                                    val shape = tensor.info.shape
                                    require(shape.contentEquals(longArrayOf(1,8,frames.toLong()))) { "Niezgodny wynik enkodera: " + shape.contentToString() }
                                    val buffer = tensor.longBuffer
                                    LongArray(buffer.remaining()).also { buffer.get(it) }
                                }
                            }
                        }
                    }
                }
                require(codes.size == 8*frames && codes.all { it in 0L..1023L }) { "Nieprawidłowe kody głosu" }
                val arr = JSONArray()
                codes.forEach { arr.put(it) }
                val spoken = TextSplitter.words(text).joinToString(" ") { PolishNormalizer.word(PolishNormalizer.clean(text.substring(it.start,it.end))) }
                val id = UUID.randomUUID().toString()
                val json = JSONObject().put("name",label).put("language","pl").put("transcript",spoken)
                    .put("speech_frames",speechFrames(wav24, frames)).put("codes",arr)
                val atomic = AtomicFile(file(id))
                val stream = atomic.startWrite()
                try { stream.write(json.toString().toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream) }
                catch (t: Throwable) { atomic.failWrite(stream); throw t }
                _status.value = Status(message = "Głos zapisany", created = id)
            } catch (t: CancellationException) { _status.value = Status(); throw t }
            catch (t: Throwable) { _status.value = Status(message = "Nie udało się utworzyć głosu: " + (t.message ?: t.javaClass.simpleName)) }
        }
    }
    private fun speechFrames(wav: FloatArray, frames: Int): Int {
        val rms = DoubleArray(frames) { f ->
            var sum = 0.0
            for (i in f*960 until (f+1)*960) { val x = wav[i].toDouble(); sum += x*x }
            sqrt(sum/960)
        }
        val threshold = max(0.002, rms.maxOrNull()!!*0.06)
        val first = rms.indexOfFirst { it >= threshold }.coerceAtLeast(0)
        val last = rms.indexOfLast { it >= threshold }.coerceAtLeast(first)
        var used = 0; var pause = 0
        for (i in first..last) {
            if (rms[i] >= threshold) { used += 1 + min(pause,12); pause = 0 } else pause++
        }
        return used.coerceIn(1,frames)
    }
}
