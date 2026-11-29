package pl.czytacz.book

/**
 * A parsed book. Every chapter is plain text: paragraphs separated by '\n'. A chapter's first
 * paragraph is its title when [Chapter.hasTitle] is true.
 */
data class Book(
    val title: String,
    val author: String,
    val chapters: List<Chapter>,
    val language: String = "pl",
) {
    val totalChars: Long = chapters.sumOf { it.text.length.toLong() }

    /** Characters before chapter [index], for a whole-book percentage. */
    fun charsBefore(index: Int): Long = chapters.take(index).sumOf { it.text.length.toLong() }
}

data class Chapter(
    val title: String,
    val text: String,
    val hasTitle: Boolean,
    /** Nesting level in the table of contents (0 = top). */
    val level: Int = 0,
)

/** A place in a book: chapter index and character offset in that chapter's text. */
data class BookPos(val chapter: Int, val offset: Int) : Comparable<BookPos> {
    override fun compareTo(other: BookPos): Int =
        if (chapter != other.chapter) chapter.compareTo(other.chapter) else offset.compareTo(other.offset)
}

/** Builds chapter text paragraph by paragraph, normalising whitespace. */
class ChapterBuilder {
    private val sb = StringBuilder()
    private val paragraph = StringBuilder()
    var title: String? = null

    fun text(s: String) {
        for (ch in s) {
            if (ch.isWhitespace() || ch == ' ') {
                if (paragraph.isNotEmpty() && paragraph.last() != ' ') paragraph.append(' ')
            } else if (ch != '­') {
                paragraph.append(ch)
            }
        }
    }

    fun endParagraph() {
        val p = paragraph.toString().trim()
        paragraph.setLength(0)
        if (p.isEmpty()) return
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(p)
    }

    fun isEmpty(): Boolean = sb.isEmpty() && paragraph.isBlank()

    /** True while no paragraph has been completed yet. */
    fun isBodyEmpty(): Boolean = sb.isEmpty()

    /** Drops the paragraph being collected (used when it turned out to be the chapter title). */
    fun resetPending() = paragraph.setLength(0)

    fun build(fallbackTitle: String, level: Int = 0): Chapter {
        endParagraph()
        val t = title?.trim()?.takeIf { it.isNotEmpty() }
        return if (t != null) {
            val body = sb.toString()
            Chapter(t, if (body.isEmpty()) t else "$t\n$body", hasTitle = true, level = level)
        } else {
            Chapter(fallbackTitle, sb.toString(), hasTitle = false, level = level)
        }
    }
}
