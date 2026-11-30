package pl.czytacz

import org.junit.Assert.*
import org.junit.Test
import pl.czytacz.tts.TextSplitter
import pl.czytacz.tts.PolishNormalizer
import pl.czytacz.tts.safeModelFile
import pl.czytacz.book.BookParser
import java.io.File

class RegressionTest {
    @Test fun archivePathsStayInsideModel() {
        val root = File(System.getProperty("java.io.tmpdir"), "czytacz-model")
        assertEquals(File(root, "sub/file").canonicalFile, safeModelFile(root, "sub/file"))
        for (name in listOf("../czytacz-model-other/payload", "../payload", "/absolute", "sub/../../payload", "sub\\payload")) {
            assertThrows(IllegalArgumentException::class.java) { safeModelFile(root, name) }
        }
    }
    @Test fun endOfBookDoesNotRepeatLastWord() {
        val text = "Ostatnie słowo."
        assertTrue(TextSplitter.split(text, text.length, 100).isEmpty())
    }
    @Test fun oversizedInputRejected() {
        assertThrows(IllegalArgumentException::class.java) { BookParser.readBounded(ByteArray(11).inputStream(), 10) }
        assertEquals(10, BookParser.readBounded(ByteArray(10).inputStream(), 10).size)
    }
    @Test fun decimalDigitsAndLongMinimum() {
        assertEquals("trzy przecinek zero pięć", PolishNormalizer.word("3,05"))
        assertEquals("trzy przecinek jeden dwa trzy", PolishNormalizer.word("3,123"))
        assertTrue(PolishNormalizer.cardinal(Long.MIN_VALUE).startsWith("minus "))
    }
}
