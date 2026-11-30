package pl.czytacz.tts

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Durable portable copies in shared Downloads. Native engines use a private extracted working copy. */
internal object ModelArchives {
    private const val LOCATION = "Download/Czytacz/Modele/"
    private const val MAX_BYTES = 4L * 1024 * 1024 * 1024
    private const val META = "czytacz-model-id.txt"

    suspend fun savePublic(context: Context, variant: ModelVariant, dir: File) {
        require(Build.VERSION.SDK_INT >= 29) { "Publiczne kopie wymagają Androida 10 lub nowszego" }
        require(File(dir, ".complete").isFile)
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val name = variant.id + ".zip"
        val previous = mutableListOf<Uri>()
        resolver.query(collection, arrayOf(MediaStore.Downloads._ID),
            MediaStore.Downloads.RELATIVE_PATH + "=? AND " + MediaStore.Downloads.DISPLAY_NAME + "=?",
            arrayOf(LOCATION, name), null)?.use { cursor ->
            while (cursor.moveToNext()) previous += android.content.ContentUris.withAppendedId(collection, cursor.getLong(0))
        }
        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, LOCATION)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: error("Nie można utworzyć kopii modelu")
        try {
            resolver.openOutputStream(uri, "w")?.use { writeArchive(variant, dir, it) } ?: error("Nie można zapisać kopii")
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) > 0) { "Nie można zatwierdzić kopii" }
            // Only remove previous copies after successful publication; Android can forbid deleting older installations' files.
            previous.forEach { runCatching { resolver.delete(it, null, null) } }
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private suspend fun writeArchive(variant: ModelVariant, dir: File, out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            zip.setLevel(0)
            zip.putNextEntry(ZipEntry(META))
            zip.write(variant.id.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (file in dir.walkTopDown().filter { it.isFile && it.name != ".complete" }) {
                val relative = file.relativeTo(dir).invariantSeparatorsPath
                require(safeModelFile(dir, relative) == file.canonicalFile)
                zip.putNextEntry(ZipEntry(relative))
                file.inputStream().buffered().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }
    }

    fun restore(context: Context, uri: Uri, root: File) {
        val staging = File(root, "import-" + UUID.randomUUID())
        check(staging.mkdirs())
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Nie można otworzyć kopii modelu")
            val variant = input.use { extract(it, staging) }
            validate(variant, staging)
            val dest = File(root, variant.id)
            // Never replace a live complete model. Existing models remain usable.
            if (File(dest, ".complete").isFile) return
            check(!dest.exists() || dest.deleteRecursively()) { "Nie można usunąć niepełnego modelu" }
            File(staging, ".complete").writeText("ok")
            check(staging.renameTo(dest)) { "Nie można zatwierdzić importu" }
        } finally { staging.deleteRecursively() }
    }

    private fun extract(input: InputStream, staging: File): ModelVariant {
        ZipInputStream(input.buffered()).use { zip ->
            val first = zip.nextEntry ?: error("Pusta kopia")
            require(first.name == META && !first.isDirectory) { "To nie jest kopia modelu Czytacz" }
            val id = ByteArray(256)
            var len = 0
            while (len < id.size) {
                val n = zip.read(id, len, id.size - len)
                if (n < 0) break
                len += n
            }
            require(len < id.size && zip.read() == -1) { "Nieprawidłowy identyfikator modelu" }
            val variant = (ModelCatalog.all + ModelCatalog.reverbEncoder).firstOrNull { it.id == String(id, 0, len, Charsets.UTF_8) }
                ?: error("Nieznany model")
            zip.closeEntry()
            var total = 0L
            var count = 0
            val buf = ByteArray(65536)
            while (true) {
                val e = zip.nextEntry ?: break
                require(++count <= 100_000 && e.name != META && e.name != ".complete") { "Nieprawidłowa kopia" }
                val dest = safeModelFile(staging, e.name)
                if (e.isDirectory) { dest.mkdirs(); zip.closeEntry(); continue }
                require(!dest.exists()) { "Powtórzony plik modelu" }
                dest.parentFile?.mkdirs()
                dest.outputStream().use { out ->
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BYTES) { "Kopia modelu jest zbyt duża" }
                        out.write(buf, 0, n)
                    }
                }
                zip.closeEntry()
            }
            return variant
        }
    }

    internal fun validate(v: ModelVariant, dir: File) {
        fun present(f: File) = f.isFile && f.length() > 0
        if (v.files.none { it.extract }) {
            for (f in v.files) {
                val model = safeModelFile(dir, f.name)
                require(present(model)) { "Brak pliku ${f.name}" }
                f.sha256?.let { expected ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    model.inputStream().buffered().use { input ->
                        val b = ByteArray(65536)
                        while (true) { val n = input.read(b); if (n < 0) break; digest.update(b, 0, n) }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    require(actual.equals(expected, true)) { "Nieprawidłowa suma SHA-256: ${f.name}" }
                }
            }
        } else {
            val model = dir.listFiles()?.firstOrNull { it.isDirectory } ?: error("Brak katalogu modelu")
            fun has(name: String) = present(File(model, name))
            fun onnx(prefix: String) = model.listFiles()?.any { it.name.startsWith(prefix) && it.extension == "onnx" && present(it) } == true
            when (v.engine) {
                EngineType.PIPER -> require(onnx("") && has("tokens.txt") && File(model, "espeak-ng-data").isDirectory) { "Niekompletny model Piper" }
                EngineType.SUPERTONIC -> require(listOf("duration_predictor","text_encoder","vector_estimator","vocoder").all { onnx(it) } &&
                    listOf("tts.json","unicode_indexer.bin","voice.bin").all { has(it) }) { "Niekompletny model Supertonic" }
                else -> error("Nieobsługiwany model")
            }
        }
    }
}
