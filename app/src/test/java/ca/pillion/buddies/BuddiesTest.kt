package ca.pillion.buddies

import ca.pillion.data.BuddyMsg
import ca.pillion.data.Fix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuddiesTest {
    private val me = Fix(49.2827, -123.1207) // Vancouver

    @Test
    fun saysHowFarAndWhichWay() {
        assertEquals("2.2 kilometres north of you", Buddies.describe(me.lat, me.lon, 49.3027, -123.1207))
        assertEquals("right by you", Buddies.describe(me.lat, me.lon, 49.2828, -123.1207))
        assertTrue(Buddies.describe(me.lat, me.lon, 49.2827, -123.1157).endsWith("metres east of you"))
        assertEquals("40 kilometres south-west of you", Buddies.describe(me.lat, me.lon, 49.03, -123.51))
    }

    @Test
    fun speechNamesTheGroupAndThePlace() {
        val m = BuddyMsg(1, "g", "Sunday Ride", "Sam", "Stopping for fuel", lat = 49.3027, lon = -123.1207)
        assertEquals("Sam in Sunday Ride: Stopping for fuel. Sam is 2.2 kilometres north of you.", Buddies.speech(m, me))
        assertEquals("Sam in Sunday Ride: Stopping for fuel. Their position is on your phone.", Buddies.speech(m, null))
    }

    @Test
    fun sosIsSaidTwice() {
        val m = BuddyMsg(2, "g", "Sunday Ride", "Sam", "S.O.S. I need help", sos = true)
        val s = Buddies.speech(m, me)
        assertTrue(s.startsWith("S.O.S. from Sam in Sunday Ride!"))
        assertEquals(2, Regex("S.O.S. from Sam").findAll(s).count())
    }
}
