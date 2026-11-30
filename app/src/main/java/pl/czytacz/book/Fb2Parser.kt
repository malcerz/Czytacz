package pl.czytacz.book

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream

/**
 * FictionBook 2: <body> holds nested <section>s, each with an optional <title>, paragraphs <p>,
 * poems, citations and epigraphs. Every section that holds text directly becomes a chapter.
 */
object Fb2Parser {

    fun parse(bytes: ByteArray, fileName: String): Book {
        val head = String(bytes, 0, minOf(200, bytes.size), Charsets.ISO_8859_1)
        val encoding = Regex("encoding=[\"']([^\"']+)").find(head)?.groupValues?.get(1)
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(ByteArrayInputStream(bytes), encoding)

        var title = fileName.substringBeforeLast('.')
        val authorParts = ArrayList<String>()
        var language = "pl"
        val chapters = ArrayList<Chapter>()

        val stack = ArrayList<String>()
        var inDescription = false
        var inAuthor = false
        var bodyIndex = 0
        var skipBody = false
        var sectionDepth = 0
        var current = ChapterBuilder()
        var currentLevel = 0
        var titleText: StringBuilder? = null

        fun flush() {
            if (!current.isEmpty()) {
                chapters += current.build("Rozdział ${chapters.size + 1}", currentLevel)
            }
            current = ChapterBuilder()
        }

        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    val name = p.name.substringAfter(':')
                    stack += name
                    when (name) {
                        "description" -> inDescription = true
                        "author" -> if (inDescription && stack.contains("title-info")) inAuthor = true
                        "body" -> {
                            bodyIndex++
                            // Second and later bodies are usually notes/comments.
                            skipBody = bodyIndex > 1 && p.getAttributeValue(null, "name") in setOf("notes", "comments")
                        }
                        "section" -> {
                            if (!skipBody) {
                                flush(); sectionDepth++; currentLevel = (sectionDepth - 1).coerceAtLeast(0)
                            }
                        }
                        "title" -> if (!inDescription && !skipBody) titleText = StringBuilder()
                        "p", "v", "subtitle", "text-author" -> if (!inDescription && !skipBody) current.endParagraph()
                        "empty-line" -> if (!inDescription && !skipBody) current.endParagraph()
                        "image", "binary" -> {}
                    }
                }
                XmlPullParser.TEXT -> {
                    val t = p.text
                    if (inDescription) {
                        val tag = stack.lastOrNull()
                        if (stack.contains("title-info")) when {
                            tag == "book-title" -> title = t.trim()
                            inAuthor && tag in setOf("first-name", "middle-name", "last-name") -> if (t.isNotBlank()) authorParts += t.trim()
                            tag == "lang" -> language = t.trim().take(2)
                        }
                    } else if (!skipBody && stack.contains("body") && !stack.contains("binary")) {
                        if (titleText != null) titleText!!.append(t).append(' ')
                        else current.text(t)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = p.name.substringAfter(':')
                    if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                    when (name) {
                        "description" -> inDescription = false
                        "author" -> inAuthor = false
                        "title" -> titleText?.let { tt ->
                            val t = tt.toString().replace(Regex("\\s+"), " ").trim()
                            titleText = null
                            if (t.isNotEmpty()) {
                                if (current.isEmpty() && current.title == null) current.title = t
                                else { current.endParagraph(); current.text(t); current.endParagraph() }
                            }
                        }
                        "section" -> if (!skipBody) { flush(); sectionDepth--; currentLevel = (sectionDepth - 1).coerceAtLeast(0) }
                        "p", "v", "subtitle", "text-author" -> current.endParagraph()
                        "body" -> { flush(); skipBody = false }
                    }
                }
            }
        }
        flush()
        val author = authorParts.joinToString(" ")
        // Drop empty wrapper chapters that only carry a title, merging them into the next chapter's context.
        val cleaned = chapters.filter { it.text.isNotBlank() }
        return Book(title, author, cleaned.ifEmpty { listOf(Chapter(title, "", false)) }, language)
    }
}
