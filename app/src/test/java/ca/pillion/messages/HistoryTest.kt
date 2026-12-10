package ca.pillion.messages

import ca.pillion.data.ChatLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val now = System.currentTimeMillis()
    private fun line(who: String, text: String, minsAgo: Int, me: Boolean = false) =
        ChatLine(if (me) "me" else who, text, now - minsAgo * 60_000L, me)

    private fun history(hours: Int = 24) = History(tmp.root) { hours }

    @Test
    fun keepsEveryMessageAcrossNotifications() {
        val h = history()
        // Each notification repeats the unread messages before the new one.
        h.record("wa|Family", "com.whatsapp", true, listOf(line("Sam", "Leaving at 6?", 50)))
        h.record("wa|Family", "com.whatsapp", true, listOf(line("Sam", "Leaving at 6?", 50), line("Pat", "Make it 7", 40)))
        h.record("wa|Family", "com.whatsapp", true, listOf(line("Jo", "7 works", 5)))
        assertEquals(listOf("Leaving at 6?", "Make it 7", "7 works"), h.lines("wa|Family").map { it.text })
        assertTrue(h.isGroup("wa|Family"))
    }

    @Test
    fun dropsMessagesOlderThanTheKeepTime() {
        val h = history(hours = 1)
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "old", 90), line("Sam", "new", 10)))
        assertEquals(listOf("new"), h.lines("wa|Sam").map { it.text })
    }

    @Test
    fun keepsNothingWhenSwitchedOff() {
        val h = history(hours = 0)
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "hi", 1)))
        assertTrue(h.lines("wa|Sam").isEmpty())
    }

    @Test
    fun ownReplyIsNotDoubledWhenTheAppEchoesIt() {
        val h = history()
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "home soon?", 3)))
        h.sent("wa|Sam", "On my way")
        // WhatsApp shows the reply in its notification with its own time.
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "home soon?", 3), line("", "On my way", 0, me = true)))
        assertEquals(1, h.lines("wa|Sam").count { it.me })
    }

    @Test
    fun marksWhereTheRiderReadItOnThePhone() {
        val h = history()
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "dinner at 7?", 30)))
        h.readOnPhone("wa|Sam")
        h.readOnPhone("wa|Sam") // only once
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "see you there", -1)))
        val lines = h.lines("wa|Sam")
        assertEquals(listOf(false, true, false), lines.map { it.gap })
    }

    @Test
    fun noReadMarkRightAfterPillionReplied() {
        val h = history()
        h.record("wa|Sam", "com.whatsapp", false, listOf(line("Sam", "ok?", 2)))
        h.sent("wa|Sam", "Yes")
        h.readOnPhone("wa|Sam") // the app clearing its notification after our reply
        assertFalse(h.lines("wa|Sam").any { it.gap })
    }
}
