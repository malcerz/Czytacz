package pl.czytacz.data

import android.content.Context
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
    private val file get() = context.filesDir.resolve("library.json")

    @Synchronized
    fun all(): List<BookEntry> {
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }.sortedByDescending { it.lastOpened }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun get(uri: String): BookEntry? = all().firstOrNull { it.uri == uri }

    @Synchronized
    fun put(entry: BookEntry) {
        val list = all().filterNot { it.uri == entry.uri } + entry
        val arr = JSONArray()
        list.forEach { arr.put(toJson(it)) }
        file.writeText(arr.toString())
    }

    @Synchronized
    fun remove(uri: String) {
        val arr = JSONArray()
        all().filterNot { it.uri == uri }.forEach { arr.put(toJson(it)) }
        file.writeText(arr.toString())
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
