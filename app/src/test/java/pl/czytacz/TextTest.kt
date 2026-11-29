package pl.czytacz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import pl.czytacz.book.TxtParser
import pl.czytacz.tts.BpeTokenizer
import pl.czytacz.tts.PolishNormalizer
import pl.czytacz.tts.TextSplitter
import java.io.File

class TextTest {
    @Test
    fun numbersBecomePolishWords() {
        assertEquals("dwa tysiące dwadzieścia sześć", PolishNormalizer.cardinal(2026))
        assertEquals("sto dwanaście", PolishNormalizer.cardinal(112))
        assertEquals("milion pięćset tysięcy", PolishNormalizer.cardinal(1_500_000))
        assertEquals("tysiąc", PolishNormalizer.cardinal(1000))
        assertEquals("pięć tysięcy", PolishNormalizer.cardinal(5000))
        assertEquals("trzy przecinek pięć", PolishNormalizer.word("3,5"))
        assertEquals("na przykład,", PolishNormalizer.word("np.,"))
    }

    @Test
    fun splitterKeepsOffsetsAndSentences() {
        val text = "Pierwsze zdanie. Drugie zdanie, np. z wtrąceniem!\nNowy akapit bez kropki"
        val chunks = TextSplitter.split(text, 0, 200)
        assertEquals(listOf("Pierwsze zdanie.", "Drugie zdanie, np. z wtrąceniem!", "Nowy akapit bez kropki"), chunks.map { it.text })
        chunks.forEach { assertEquals(it.text, text.substring(it.start, it.end)) }
        // Starting mid-word starts at the beginning of that word.
        assertEquals("zdanie.", TextSplitter.split(text, 11, 200).first().text)
    }

    @Test
    fun longSentencesAreCut() {
        val text = (1..60).joinToString(" ") { "słowo$it," }
        val chunks = TextSplitter.split(text, 0, 80)
        assertTrue(chunks.size > 3)
        assertTrue(chunks.all { it.text.length <= 90 })
        chunks.forEach { assertEquals(it.text, text.substring(it.start, it.end)) }
    }

    @Test
    fun txtCp1250() {
        val s = "Rozdział 1\n\nZażółć gęślą jaźń.\n\nRozdział 2\n\nDrugi."
        val book = TxtParser.parse(s.toByteArray(charset("windows-1250")), "test.txt")
        assertEquals(2, book.chapters.size)
        assertEquals("Rozdział 1", book.chapters[0].title)
        assertTrue(book.chapters[0].text.contains("Zażółć gęślą jaźń."))
    }

    @Test
    fun reverbTokenizerMatchesHuggingFace() {
        val path = System.getenv("REVERB_TOKENIZER") ?: "src/test/resources/tokenizer.json"
        val f = File(path)
        assumeTrue("tokenizer.json not available", f.exists())
        val tok = BpeTokenizer(f.readText())
        val s = "<|denoise|><|lang_start|>pl<|lang_end|><|instruct_start|>None<|instruct_end|><|text_start|>Zażółć gęślą jaźń, 123 test.  Nowy\nakapit<|text_end|>"
        val expected = intArrayOf(62028, 62029, 455, 62030, 62031, 3423, 62032, 62033, 57, 39330, 32163, 6277, 321, 4296, 60400, 4853, 9414,
            27397, 14407, 11, 220, 16, 17, 18, 1089, 13, 220, 3938, 88, 198, 523, 363, 270, 62034)
        assertEquals(expected.toList(), tok.encode(s).toList())
    }
}
