package pl.czytacz.data

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import pl.czytacz.book.BookPos

data class Bookmark(val pos: BookPos, val excerpt: String, val created: Long)

data class BookEntry(
    val uri: String,
    val title: String,
    val author: String,
    val pos: BookPos = BookPos(0, 0),
    val progress: Float = 0f,
    val lastOpened: Long = System.currentTimeMillis(),
    val bookmarks: List<Bookmark> = emptyList(),
)

/** Recently opened books with their reading positions and bookmarks, kept as JSON. */
class Library(private val context: Context) {
    private val file get() = AtomicFile(context.filesDir.resolve("library.json"))

    private fun write(json: String) {
        val stream = file.startWrite()
        try { stream.write(json.toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (t: Throwable) { file.failWrite(stream); throw t }
    }

    private fun readEntries(): List<BookEntry> {
        val bytes = try { file.readFully() } catch (_: java.io.FileNotFoundException) { return emptyList() }
        val arr = JSONArray(String(bytes, Charsets.UTF_8))
        return (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }.sortedByDescending { it.lastOpened }
    }

    @Synchronized
    fun all(): List<BookEntry> = try { readEntries() } catch (e: Exception) {
        android.util.Log.e("Czytacz", "Library read failed", e)
        emptyList()
    }

    fun get(uri: String): BookEntry? = all().firstOrNull { it.uri == uri }

    @Synchronized
    fun put(entry: BookEntry) {
        val entries = try { readEntries() } catch (e: Exception) { android.util.Log.e("Czytacz", "Library not overwritten", e); return }
        val list = entries.filterNot { it.uri == entry.uri } + entry
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        write(arr.toString())
    }

    @Synchronized
    fun remove(uri: String) {
        val arr = JSONArray()
        val entries = try { readEntries() } catch (e: Exception) { android.util.Log.e("Czytacz", "Library not overwritten", e); return }
        entries.filterNot { it.uri == uri }.forEach { arr.put(toJson(it)) }
        write(arr.toString())
    }

    private fun toJson(e: BookEntry) = JSONObject().apply {
        put("uri", e.uri); put("title", e.title); put("author", e.author)
        put("chapter", e.pos.chapter); put("offset", e.pos.offset)
        put("progress", e.progress.toDouble()); put("lastOpened", e.lastOpened)
        put("bookmarks", JSONArray().apply {
            e.bookmarks.forEach { b ->
                put(JSONObject().apply {
                    put("chapter", b.pos.chapter); put("offset", b.pos.offset)
                    put("excerpt", b.excerpt); put("created", b.created)
                })
            }
        })
    }

    private fun fromJson(o: JSONObject): BookEntry {
        val bms = o.optJSONArray("bookmarks") ?: JSONArray()
        return BookEntry(
            uri = o.getString("uri"),
            title = o.optString("title"),
            author = o.optString("author"),
            pos = BookPos(o.optInt("chapter"), o.optInt("offset")),
            progress = o.optDouble("progress", 0.0).toFloat(),
            lastOpened = o.optLong("lastOpened"),
            bookmarks = (0 until bms.length()).map {
                val b = bms.getJSONObject(it)
                Bookmark(BookPos(b.optInt("chapter"), b.optInt("offset")), b.optString("excerpt"), b.optLong("created"))
            },
        )
    }
}
