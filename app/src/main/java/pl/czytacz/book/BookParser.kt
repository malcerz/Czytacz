package pl.czytacz.book

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

object BookParser {

    fun displayName(context: Context, uri: Uri): String {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "książka"
    }

    private const val MAX_BOOK_BYTES = 64 * 1024 * 1024
    internal fun readBounded(input: java.io.InputStream, maxBytes: Int = MAX_BOOK_BYTES): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            require(n <= maxBytes - out.size()) { "Książka przekracza limit rozmiaru" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun parse(context: Context, uri: Uri): Book {
        val name = displayName(context, uri)
        val bytes = context.contentResolver.openInputStream(uri)?.use { readBounded(it) }
            ?: error("Nie można otworzyć pliku")
        return parse(name, bytes)
    }

    fun parse(name: String, bytes: ByteArray): Book {
        val lower = name.lowercase()
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        return when {
            isZip && (lower.endsWith(".epub") || EpubParser.looksLikeEpub(bytes)) -> EpubParser.parse(bytes, name)
            isZip -> parseZipped(bytes, name)
            MobiParser.looksLikeMobi(bytes) -> MobiParser.parse(bytes, name)
            lower.endsWith(".fb2") || looksLikeFb2(bytes) -> Fb2Parser.parse(bytes, name)
            lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml") -> {
                val text = TxtParser.decode(bytes)
                val chapter = HtmlText.toChapter(text, name.substringBeforeLast('.'))
                Book(name.substringBeforeLast('.'), "", listOf(chapter))
            }
            else -> TxtParser.parse(bytes, name)
        }
    }

    /** A .zip holding one book, such as book.fb2.zip. */
    private fun parseZipped(bytes: ByteArray, name: String): Book {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val n = e.name.lowercase()
                if (n.endsWith(".fb2") || n.endsWith(".txt") || n.endsWith(".mobi") || n.endsWith(".azw3") || n.endsWith(".azw") || n.endsWith(".prc") || n.endsWith(".epub") || n.endsWith(".htm") || n.endsWith(".html")) {
                    return parse(e.name.substringAfterLast('/'), readBounded(zip))
                }
            }
        }
        error("Archiwum nie zawiera obsługiwanej książki")
    }

    private fun looksLikeFb2(bytes: ByteArray): Boolean {
        val head = String(bytes, 0, minOf(bytes.size, 1024), Charsets.ISO_8859_1)
        return head.contains("<FictionBook")
    }
}
