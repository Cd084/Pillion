package ca.pillion.ride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WordsTest {
    @Test
    fun yes() {
        listOf("yes", "Yes.", "yeah", "yep", "yup", "okay", "OK", "sure", "yes please", "yeah send it").forEach {
            assertEquals(it, Heard.YES, Words.match(it))
        }
    }

    @Test
    fun no() {
        listOf("no", "No!", "nope", "nah", "skip", "skip it", "no thanks", "don't", "not now").forEach {
            assertEquals(it, Heard.NO, Words.match(it))
        }
    }

    @Test
    fun again() {
        listOf("again", "say it again", "repeat", "pardon", "what").forEach {
            assertEquals(it, Heard.AGAIN, Words.match(it))
        }
    }

    @Test
    fun unclear() {
        // Mixed, empty, or a whole sentence: not an answer.
        listOf("", "   ", "yes no", "don't send", "no yes", "hello", "the weather is nice today and sunny", "what yes")
            .forEach { assertNull(it, Words.match(it)) }
    }

    @Test
    fun bestUsesTopGuess() {
        assertEquals(Heard.YES, Words.best(listOf("yes", "no")))
        assertNull(Words.best(listOf("hello", "yes")))
        assertNull(Words.best(emptyList()))
    }
}
