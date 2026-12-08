package ca.pillion.messages

import android.app.Notification
import android.os.SystemClock
import ca.pillion.data.Nav
import java.util.Calendar

/**
 * The route set in Google Maps or Waze, read from their navigation
 * notification. Maps shows e.g. "4 hr 28 min · 419 km · 4:28 a.m. ETA" there:
 * time and distance left and the arrival time, but never the destination
 * (no app exposes that), so the server guesses it from places it knows.
 */
object Navigation {
    val APPS = mapOf("com.google.android.apps.maps" to "Google Maps", "com.waze" to "Waze")
    private const val FRESH_MS = 3 * 60_000L

    @Volatile private var last: Nav? = null
    @Volatile private var at = 0L

    /** The current route, if a maps app updated it in the last few minutes. */
    fun current(): Nav? = last?.takeIf { SystemClock.elapsedRealtime() - at < FRESH_MS }

    fun posted(pkg: String, n: Notification) {
        val app = APPS[pkg] ?: return
        if (n.category != Notification.CATEGORY_NAVIGATION && n.flags and Notification.FLAG_ONGOING_EVENT == 0) return
        parse(app, n)?.let { last = it; at = SystemClock.elapsedRealtime() }
    }

    fun removed(pkg: String, n: Notification) {
        if (pkg in APPS && (n.category == Notification.CATEGORY_NAVIGATION || n.flags and Notification.FLAG_ONGOING_EVENT != 0))
            last = null
    }

    internal fun parse(app: String, n: Notification): Nav? {
        val e = n.extras
        fun s(k: String) = e.getCharSequence(k)?.toString().orEmpty()
        val title = s(Notification.EXTRA_TITLE)
        val text = s(Notification.EXTRA_TEXT)
        val sub = s(Notification.EXTRA_SUB_TEXT)
        return parseText(app, title, text, sub)
    }

    /** Separate from [parse] so it can be tested without Android. */
    fun parseText(app: String, title: String, text: String, sub: String, now: Calendar = Calendar.getInstance()): Nav? {
        // The trip summary: Maps puts it in the sub-text; otherwise look everywhere.
        val summary = sub.ifBlank { "$title · $text" }
        fun num(re: String) = Regex(re, RegexOption.IGNORE_CASE).find(summary)?.groupValues?.get(1)?.toInt()
        val days = num("""(\d+)\s*(?:d|days?)\b""")   // "1 d 19 hr"
        val hrs = num("""(\d+)\s*(?:hr|hrs|h|hours?)\b""")
        val mins = num("""(\d+)\s*min""")
        var left: Double? = if (days != null || hrs != null || mins != null)
            ((days ?: 0) * 1440 + (hrs ?: 0) * 60 + (mins ?: 0)).toDouble() else null
        if (left == null) left = eta(summary, now)?.toDouble() // only an arrival time shown
        left ?: return null
        val km = Regex("""([\d.,]+)\s*(km|mi|m)\b""", RegexOption.IGNORE_CASE).find(sub)?.let {
            val raw = it.groupValues[1]
            // "4,363 km" (thousands) vs "4,4 km" (decimal comma).
            val v = (if (Regex("""^\d{1,3}(,\d{3})+(\.\d+)?$""").matches(raw)) raw.replace(",", "")
                     else raw.replace(",", ".")).toDoubleOrNull() ?: return@let null
            when (it.groupValues[2].lowercase()) { "mi" -> v * 1.609; "m" -> v / 1000; else -> v }
        }
        val next = listOf(title, text).filter { it.isNotBlank() && it != sub }.joinToString(" ").take(80)
        return Nav(app = app, minutes_left = left, km_left = km, next = next)
    }

    /** Minutes until an "ETA 4:28 p.m." / "16:28" clock time. */
    private fun eta(s: String, now: Calendar): Int? {
        val m = Regex("""(\d{1,2}):(\d{2})\s*([ap])?\.?\s*m?\.?""", RegexOption.IGNORE_CASE).find(s) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        when (m.groupValues[3].lowercase()) { "p" -> if (h < 12) h += 12; "a" -> if (h == 12) h = 0 }
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return ((h * 60 + min) - nowMin + 24 * 60) % (24 * 60)
    }
}
