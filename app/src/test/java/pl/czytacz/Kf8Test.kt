package pl.czytacz

import org.junit.Assert.*
import org.junit.Test
import pl.czytacz.book.Kf8Text
import pl.czytacz.book.HtmlText

class Kf8Test {
    @Test fun rebuildUtf8FragmentsInOrder() {
        val skeleton = "<html><body><p></p><p></p></body></html>".toByteArray()
        val a = "Zażółć".toByteArray()
        val b = "gęślą".toByteArray()
        val first = "<html><body><p>".length
        val second = "<html><body><p></p><p>".length + a.size
        val raw = skeleton + a + b
        val rows = listOf(Kf8Text.Row("SKEL", mapOf(1 to listOf(2), 6 to listOf(0, skeleton.size))))
        val fragments = listOf(
            Kf8Text.Row(first.toString(), mapOf(3 to listOf(0), 6 to listOf(0, a.size))),
            Kf8Text.Row(second.toString(), mapOf(3 to listOf(0), 6 to listOf(a.size, b.size)))
        )
        val result = Kf8Text.assemble(raw, rows, fragments).single().toString(Charsets.UTF_8)
        assertEquals("Zażółć\ngęślą", HtmlText.toChapter(result, "Test").text)
    }

    @Test fun htmlAttributesAndPolishEntities() {
        val chapter = HtmlText.toChapter("<html><body><guide>nie czytaj</guide><p title='a > b'>Za&zdot;&oacute;&lstrok;&cacute; &#x110000;</p></body></html>", "Test")
        assertEquals("Zażółć &#x110000;", chapter.text)
    }

    @Test fun malformedFragmentIsRejected() {
        val rows = listOf(Kf8Text.Row("SKEL", mapOf(1 to listOf(1), 6 to listOf(0, 2))))
        val fragments = listOf(Kf8Text.Row("99", mapOf(3 to listOf(0), 6 to listOf(0, 1))))
        assertThrows(IllegalArgumentException::class.java) { Kf8Text.assemble(byteArrayOf(1,2,3), rows, fragments) }
    }
}
