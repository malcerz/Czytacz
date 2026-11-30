package pl.czytacz.tts

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import java.io.InputStream
import kotlin.coroutines.coroutineContext

/** Process-scoped downloads. A model becomes visible only after a complete installation. */
class ModelManager(private val context: Context) {
    data class Progress(val id: String, val bytes: Long, val total: Long, val stage: String)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error
    private val root get() = File(context.filesDir, "models").apply { mkdirs() }
    fun dir(v: ModelVariant) = File(root, v.id)
    fun isInstalled(v: ModelVariant): Boolean {
        val d = dir(v)
        if (!File(d, ".complete").isFile) return false
        if (v.files.none { it.extract }) return v.files.all { f ->
            File(d, f.name).let { it.isFile && it.length() > 0 }
        }
        return d.listFiles()?.any { it.isDirectory } == true
    }
    fun clearError() { _error.value = null }
    private val _importResult = MutableStateFlow<String?>(null)
    val importResult: StateFlow<String?> = _importResult
    fun clearImportResult() { _importResult.value = null }

    fun modelDir(v: ModelVariant): File {
        val d = dir(v)
        if (v.files.any { it.extract }) {
            d.listFiles()?.firstOrNull { it.isDirectory }?.let { return it }
        }
        return d
    }

    @Synchronized
    fun delete(v: ModelVariant) {
        if (_progress.value?.id == v.id) return
        if (!dir(v).deleteRecursively()) _error.value = "Nie udało się usunąć modelu"
        _revision.value++
    }

    fun download(v: ModelVariant) {
        if (_progress.value != null || isInstalled(v)) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, ModelDownloadService::class.java)
                .setAction(ModelDownloadService.START).putExtra(ModelDownloadService.MODEL_ID, v.id))
        } catch (e: Exception) {
            _error.value = "Nie można uruchomić pobierania w tle: ${e.message}"
        }
    }

    /** Called only after the foreground service has posted its notification. */
    @Synchronized internal fun downloadInService(v: ModelVariant): Job? {
        if (_progress.value != null || isInstalled(v)) return null
        _error.value = null
        _progress.value = Progress(v.id, 0, v.sizeBytes, "Przygotowanie")
        return scope.launch {
            val staging = File(root, v.id + ".partial")
            val dest = dir(v)
            try {
                check(!staging.exists() || staging.deleteRecursively()) { "Nie można usunąć częściowego modelu" }
                check(staging.mkdirs()) { "Nie można utworzyć katalogu modelu" }
                var done = 0L
                for (f in v.files) {
                    val target = safeModelFile(staging, f.name)
                    fetch(f.url, target, f.sha256) { n ->
                        _progress.value = Progress(v.id, done + n, v.sizeBytes, "Pobieranie ${f.name}")
                    }
                    done += target.length()
                    if (f.extract) {
                        _progress.value = Progress(v.id, done, v.sizeBytes, "Rozpakowywanie")
                        untarBz2(target, staging)
                        check(target.delete()) { "Nie można usunąć archiwum" }
                    }
                }
                ModelArchives.validate(v, staging)
                File(staging, ".complete").writeText("ok")
                check(!dest.exists() || dest.deleteRecursively()) { "Nie można zastąpić niepełnego modelu" }
                check(staging.renameTo(dest)) { "Nie można zatwierdzić modelu" }
                _progress.value = Progress(v.id, v.sizeBytes, v.sizeBytes, "Zapisywanie kopii w Pobrane/Czytacz/Modele")
                try { ModelArchives.savePublic(context, v, dest) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    _error.value = "Model zainstalowany, ale kopia publiczna nie została zapisana: ${e.message}"
                }
            } catch (t: CancellationException) {
                _error.value = "Pobieranie przerwane"
                throw t
            } catch (t: Exception) {
                _error.value = "Nie udało się pobrać: ${t.message}"
            } finally {
                staging.deleteRecursively()
                synchronized(this@ModelManager) {
                    _revision.value++
                    _progress.value = null
                }
            }
        }
    }

    @Synchronized fun backupInstalled() {
        if (_progress.value != null) return
        val variants = (ModelCatalog.all + ModelCatalog.reverbEncoder).filter { isInstalled(it) }
        if (variants.isEmpty()) { _error.value = "Brak zainstalowanych modeli"; return }
        _error.value = null
        _progress.value = Progress("backup", 0, variants.size.toLong(), "Zapisywanie modeli")
        scope.launch {
            try {
                variants.forEachIndexed { i, v ->
                    _progress.value = Progress("backup", i.toLong(), variants.size.toLong(), "Kopia: ${v.title}")
                    ModelArchives.savePublic(context, v, dir(v))
                }
            } catch (e: Exception) { _error.value = "Błąd kopii: ${e.message}" }
            finally { synchronized(this@ModelManager) { _revision.value++; _progress.value = null } }
        }
    }

    private data class ImportSource(val uri: Uri, val zip: Boolean = false)

    /** SAF tree permission allows scanning the public folder without broad storage access. */
    @Synchronized fun importFolder(tree: Uri) {
        if (_progress.value != null) return
        startImport {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
            val docs = ArrayList<Pair<String, Uri>>()
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
            suspend fun scan(parent: Uri, depth: Int) {
                val subfolders = ArrayList<String>()
                context.contentResolver.query(parent, columns, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        coroutineContext.ensureActive()
                        check(docs.size < 2000) { "Za dużo plików – wybierz folder Modele" }
                        if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < 2) subfolders += cursor.getString(0)
                        } else {
                            docs += cursor.getString(1) to DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                        }
                    }
                } ?: error("Nie można odczytać wybranego katalogu")
                for (id in subfolders.take(100)) scan(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), depth + 1)
            }
            scan(children, 0)
            docs
        }
    }

    /** Portable archives and original vendor files can be selected in one operation. */
    @Synchronized fun importArchives(uris: List<Uri>) {
        if (_progress.value != null || uris.isEmpty()) return
        startImport { uris.map { displayName(it) to it } }
    }

    private fun startImport(source: suspend () -> List<Pair<String, Uri>>) {
        _error.value = null
        _importResult.value = null
        _progress.value = Progress("import", 0, 0, "Skanowanie modeli")
        scope.launch {
            val errors = mutableListOf<String>()
            val before = (ModelCatalog.all + ModelCatalog.reverbEncoder).filter { isInstalled(it) }.map { it.id }.toSet()
            try {
                val docs = source()
                val variants = ModelCatalog.all + ModelCatalog.reverbEncoder
                val rawNames = variants.flatMap { it.files }.map { it.name }.toSet()
                val backupNames = variants.map { it.id + ".zip" }.toSet()
                val raw = linkedMapOf<String, ImportSource>()
                for ((name, uri) in docs) {
                    val canonical = rawNames.firstOrNull { it.equals(name, ignoreCase = true) }
                    if (canonical != null) raw.putIfAbsent(canonical, ImportSource(uri))
                }
                // Total Commander creates e.g. reverb_xnnpack_8da8w.zip from .pte
                // and xxx.tar.zip from .tar.bz2. Read the actual entry, never assume its content.
                for ((name, uri) in docs.filter { it.first.endsWith(".zip", true) && it.first !in backupNames }) {
                    val candidates = rawNames.filter { key ->
                        key !in raw && (name.equals(key + ".zip", true) ||
                            name.equals(key.substringBeforeLast('.') + ".zip", true))
                    }
                    if (candidates.isEmpty()) continue
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            ZipInputStream(input.buffered()).use { zip ->
                                var entries = 0
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    if (++entries > 100) break
                                    val key = candidates.firstOrNull { it.equals(entry.name.substringAfterLast('/'), true) }
                                    if (!entry.isDirectory && key != null) {
                                        raw.putIfAbsent(key, ImportSource(uri, true))
                                        break
                                    }
                                    zip.closeEntry()
                                }
                            }
                        }
                    } catch (e: Exception) { errors += "$name: " + (e.message ?: "Nie można odczytać ZIP") }
                }
                // Restore full Czytacz archives first; prefer the uncompressed original when present.
                for ((name, uri) in docs.filter { it.first in backupNames }) {
                    try {
                        _progress.value = Progress("import", 0, 0, "Import: $name")
                        ModelArchives.restore(context, uri, root)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { errors += "$name: " + (e.message ?: "Błąd importu") }
                }
                val selected = variants.filter { v ->
                    val key = v.program ?: v.files.singleOrNull()?.name
                    key != null && raw.containsKey(key)
                }
                for (v in selected) {
                    if (isInstalled(v)) continue
                    try { importRaw(v, raw) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { errors += v.title + ": " + (e.message ?: "Błąd importu") }
                }
                val installed = variants.filter { isInstalled(it) }
                val added = installed.filter { it.id !in before }
                val recognized = raw.size + docs.count { it.first in backupNames }
                val report = ModelCatalog.reverb.joinToString("\n") { v ->
                    if (isInstalled(v)) v.title + ": zainstalowany"
                    else {
                        val missing = v.files.filter { it.name !in raw }
                        v.title + ": " + if (missing.isEmpty()) "import nieudany" else "brak " + missing.joinToString { it.name }
                    }
                }
                val summary = "Znaleziono plików: " + docs.size + "\nRozpoznano: " + recognized + "\n\n" + report
                if (recognized == 0) errors += "Nie znaleziono oryginalnych plików modeli ani kopii Czytacza w wybranym miejscu."
                else if (added.isEmpty() && selected.none { isInstalled(it) } && docs.none { (name, _) -> name in backupNames && installed.any { it.id + ".zip" == name } } && errors.isEmpty())
                    errors += "Nie znaleziono pełnego modelu. Dla Reverb potrzebne są PTE modelu, PTE dekodera, tokenizer.json i profil głosu."
                _importResult.value = "Zainstalowano nowych modeli: " + added.size + "\n" +
                    added.joinToString("\n") { it.title } + "\n\n" + summary
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { errors += (e.message ?: "Błąd importu") }
            finally {
                synchronized(this@ModelManager) {
                    if (errors.isNotEmpty()) _error.value = errors.joinToString("\n")
                    _revision.value++; _progress.value = null
                }
            }
        }
    }

    /** Explicit mapping from each model slot to a file selected by the user.
     * The provider's displayed file name is not used to identify the model. */
    @Synchronized fun importManual(v: ModelVariant, chosen: Map<String, Uri>) {
        if (_progress.value != null) return
        _error.value = null
        _importResult.value = null
        if (isInstalled(v)) {
            _importResult.value = "Model jest już zainstalowany: " + v.title
            return
        }
        if (v.files.any { it.name !in chosen }) {
            _error.value = "Wskaż wszystkie wymagane pliki modelu."
            return
        }
        _progress.value = Progress("import", 0, v.sizeBytes, "Instalowanie " + v.title)
        scope.launch {
            try {
                importRaw(v, chosen.mapValues { ImportSource(it.value, false) })
                check(isInstalled(v)) { "Nie udało się zatwierdzić modelu" }
                _importResult.value = "Zainstalowano: " + v.title
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _error.value = v.title + ": " + (e.message ?: e.javaClass.simpleName)
            } finally {
                synchronized(this@ModelManager) {
                    _revision.value++
                    _progress.value = null
                }
            }
        }
    }

    private fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: error("Nie można odczytać nazwy pliku")

    private fun openModel(source: ImportSource, name: String): InputStream {
        val input = context.contentResolver.openInputStream(source.uri) ?: error("Nie można otworzyć $name")
        if (!source.zip) return input
        val zip = ZipInputStream(input.buffered())
        try {
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= 100) { "Za dużo plików w ZIP" }
                if (!entry.isDirectory && entry.name.substringAfterLast('/').equals(name, true)) return zip
                zip.closeEntry()
            }
            error("Brak $name w ZIP")
        } catch (t: Throwable) {
            zip.close()
            throw t
        }
    }

    private suspend fun importRaw(v: ModelVariant, raw: Map<String, ImportSource>) {
        if (isInstalled(v)) return
        val missing = v.files.filter { it.name !in raw }
        require(missing.isEmpty()) { "Wybierz wszystkie wymagane pliki: " + missing.joinToString { it.name } }
        val staging = File(root, v.id + ".import-" + java.util.UUID.randomUUID())
        check(staging.mkdirs()) { "Nie można utworzyć katalogu importu" }
        val dest = dir(v)
        try {
            var done = 0L
            for (file in v.files) {
                val target = safeModelFile(staging, file.name)
                val source = raw.getValue(file.name)
                val expectedLength = if (source.zip) null else context.contentResolver.query(source.uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                    ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
                val input = openModel(source, file.name)
                var n = 0L
                input.use { stream ->
                    target.outputStream().buffered().use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = stream.read(buf)
                            if (count < 0) break
                            n += count
                            require(n <= MAX_DOWNLOAD_BYTES) { "Plik jest zbyt duży" }
                            out.write(buf, 0, count)
                            if (n % (1024 * 1024) < count)
                                _progress.value = Progress("import", done + n, v.sizeBytes, "Import: " + file.name)
                        }
                    }
                }
                require(n > 0 && (expectedLength == null || expectedLength < 0 || expectedLength == n)) {
                    "Niekompletny plik " + file.name
                }
                done += n
                if (file.extract) {
                    _progress.value = Progress("import", done, v.sizeBytes, "Rozpakowywanie " + file.name)
                    untarBz2(target, staging)
                    check(target.delete())
                }
            }
            ModelArchives.validate(v, staging)
            File(staging, ".complete").writeText("ok")
            check(!dest.exists() || dest.deleteRecursively()) { "Nie można zastąpić niepełnego modelu" }
            check(staging.renameTo(dest)) { "Nie można zatwierdzić importu" }
        } finally { staging.deleteRecursively() }
    }

    private suspend fun fetch(url: String, target: File, expectedSha256: String?, onProgress: (Long) -> Unit) {
        var current = URL(url)
        var redirects = 0
        while (true) {
            require(current.protocol == "https") { "Niedozwolony protokół pobierania" }
            val conn = current.openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.setRequestProperty("User-Agent", "Czytacz/0.1 (Android)")
                val code = conn.responseCode
                if (code in 300..399) {
                    current = URL(current, conn.getHeaderField("Location") ?: error("Brak adresu przekierowania"))
                    check(++redirects <= 8) { "Za dużo przekierowań" }
                    continue
                }
                check(code == 200) { "Błąd pobierania ($code): $url" }
                val length = conn.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                var n = 0L
                var last = 0L
                conn.inputStream.use { input ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buf)
                            if (count < 0) break
                            n += count
                            check(n <= MAX_DOWNLOAD_BYTES) { "Plik modelu jest zbyt duży" }
                            out.write(buf, 0, count)
                            digest.update(buf, 0, count)
                            if (n - last > 256 * 1024) { onProgress(n); last = n }
                        }
                    }
                }
                check(n > 0 && (length < 0 || n == length)) { "Niekompletny plik modelu" }
                // Catalog sizes are estimates. Check exact HTTP length, and retain SHA-256 for diagnosis.
                val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                check(expectedSha256 == null || hex.equals(expectedSha256, ignoreCase = true)) { "Nieprawidłowa suma SHA-256 modelu" }
                File(target.parentFile, target.name + ".sha256").writeText(hex)
                onProgress(n)
                return
            } finally { conn.disconnect() }
        }
    }

    private suspend fun untarBz2(archive: File, dest: File) {
        var total = 0L
        var entries = 0
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive), 1 shl 16))).use { tar ->
            while (true) {
                coroutineContext.ensureActive()
                val e = tar.nextEntry ?: break
                check(++entries <= 100_000) { "Za dużo wpisów archiwum" }
                if (e.isDirectory && e.name.trimEnd('/') == ".") continue
                val out = safeModelFile(dest, e.name)
                check(!e.isSymbolicLink && !e.isLink && (e.isDirectory || e.isFile)) { "Niedozwolony typ wpisu archiwum" }
                if (e.isDirectory) { out.mkdirs(); continue }
                check(e.size >= 0 && e.size <= MAX_EXTRACT_BYTES - total) { "Archiwum modelu jest zbyt duże" }
                out.parentFile?.mkdirs()
                out.outputStream().use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = tar.read(buffer)
                        if (n < 0) break
                        written += n
                        total += n
                        check(total <= MAX_EXTRACT_BYTES && written <= e.size) { "Przekroczony rozmiar archiwum" }
                        stream.write(buffer, 0, n)
                    }
                    check(written == e.size) { "Niepełny wpis archiwum" }
                }
            }
        }
    }

    companion object {
        private const val MAX_DOWNLOAD_BYTES = 2L * 1024 * 1024 * 1024
        private const val MAX_EXTRACT_BYTES = 4L * 1024 * 1024 * 1024
    }
}

/** Canonical, separator-aware containment; sibling directories are never accepted. */
internal fun safeModelFile(root: File, name: String): File {
    require(name.isNotBlank() && !File(name).isAbsolute && !name.contains('\\')) { "Nieprawidłowa ścieżka archiwum" }
    val base = root.canonicalFile
    val result = File(base, name).canonicalFile
    require(result.path.startsWith(base.path + File.separator)) { "Ścieżka poza katalogiem modelu" }
    return result
}
