package ca.pillion.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar

/** Real Google Maps navigation notification texts. */
class NavigationTest {
    private fun at(h: Int, m: Int) = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m)
    }

    @Test fun hoursAndMinutes() {
        val n = Navigation.parseText("Google Maps", "0 m", "toward Grey Nuns Dr", "4 hr 28 min · 419 km · 4:28 a.m. ETA")!!
        assertEquals(268.0, n.minutes_left, 0.0)
        assertEquals(419.0, n.km_left!!, 0.0)
        assertEquals("0 m toward Grey Nuns Dr", n.next)
    }

    @Test fun daysAndThousandsComma() {
        val n = Navigation.parseText("Google Maps", "0 m", "toward Grey Nuns Dr", "1 d 19 hr · 4,363 km · 4:42 p.m. PDT ETA")!!
        assertEquals(2580.0, n.minutes_left, 0.0)
        assertEquals(4363.0, n.km_left!!, 0.0)
    }

    @Test fun shortTripInMetresAndDecimalComma() {
        assertEquals(0.8, Navigation.parseText("Google Maps", "", "", "3 min · 800 m · 5:03 p.m. ETA")!!.km_left!!, 1e-9)
        assertEquals(4.4, Navigation.parseText("Google Maps", "", "", "12 min · 4,4 km")!!.km_left!!, 1e-9)
        assertEquals(12.0, Navigation.parseText("Google Maps", "", "", "12 min · 4,4 km")!!.minutes_left, 0.0)
    }

    @Test fun onlyAnArrivalTime() {
        val n = Navigation.parseText("Waze", "Turn left", "", "ETA 5:30 p.m.", at(17, 0))!!
        assertEquals(30.0, n.minutes_left, 0.0)
    }

    @Test fun notARoute() {
        assertNull(Navigation.parseText("Google Maps", "Finding best route…", "", ""))
    }
}
