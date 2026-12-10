package ca.pillion.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.LocalDateTime
import java.time.LocalTime

/** "Only during these hours". days: 0 = Monday ... 6 = Sunday; start > end runs overnight. */
@Serializable
data class Hours(val days: List<Int>, val start: String, val end: String)

/** One messaging app as the server describes it for this rider. */
@Serializable
data class AppRule(
    val key: String,
    val name: String,
    val packages: List<String>,
    val on: Boolean,
    val hours: Hours? = null,
    /** Hours the phone keeps this app's conversations (0 = none). */
    val keep_hours: Int = 24,
) {
    /** True when the app is on but it's outside its hours right now. */
    fun outsideHours(now: LocalDateTime = LocalDateTime.now()): Boolean {
        val h = hours ?: return false
        val start = parse(h.start) ?: return false
        val end = parse(h.end) ?: return false
        val t = now.toLocalTime()
        val today = now.dayOfWeek.value - 1
        val yesterday = (today + 6) % 7
        val inside = if (start <= end) today in h.days && t >= start && t < end
        else (today in h.days && t >= start) || (yesterday in h.days && t < end) // overnight
        return !inside
    }

    fun readNow(now: LocalDateTime = LocalDateTime.now()) = on && !outsideHours(now)

    /** For screens: "Any time", "Off", "Mon-Fri 08:00-17:00 · quiet now". */
    fun describe(now: LocalDateTime = LocalDateTime.now()): String = when {
        !on -> "Off"
        hours == null -> "Any time"
        else -> "${days(hours.days)} ${hours.start}-${hours.end}" + if (outsideHours(now)) " · quiet now" else " · reading now"
    }

    companion object {
        private val NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        private fun parse(s: String): LocalTime? = runCatching { LocalTime.parse(s) }.getOrNull()
        private fun days(d: List<Int>): String {
            val s = d.sorted()
            return when {
                s == (0..6).toList() -> "Every day"
                s == (0..4).toList() -> "Mon-Fri"
                s == listOf(5, 6) -> "Weekends"
                s.isEmpty() -> "No days"
                else -> s.joinToString(" ") { NAMES.getOrElse(it) { "?" } }
            }
        }
    }
}

@Serializable
data class AppsReply(val apps: List<AppRule>? = null, val blocked: List<String>? = null)

/**
 * Which apps to read and when. Comes from the server (refreshed with every
 * heartbeat) and is kept on the phone so it still works with no signal.
 */
class AppRules(context: Context) {
    private val prefs = context.getSharedPreferences("pillion_apps", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(AppRule.serializer())

    private val _rules = MutableStateFlow(
        prefs.getString("rules", null)?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() } ?: DEFAULT
    )
    val rules: StateFlow<List<AppRule>> = _rules

    /** People the rider blocked ("name contains"): never read, never sent anywhere. */
    @Volatile private var blocked: Set<String> = prefs.getStringSet("blocked", emptySet())!!.toSet()

    fun update(reply: AppsReply) {
        reply.blocked?.let { b ->
            blocked = b.map { it.lowercase() }.filter { it.isNotBlank() }.toSet()
            prefs.edit().putStringSet("blocked", blocked).apply()
        }
        val list = reply.apps ?: return
        if (list.isEmpty() || list == _rules.value) return
        _rules.value = list
        prefs.edit().putString("rules", json.encodeToString(serializer, list)).apply()
    }

    fun isBlocked(vararg names: String): Boolean {
        val hay = names.joinToString(" ").lowercase()
        return blocked.any { it in hay }
    }

    fun ruleFor(pkg: String): AppRule? = _rules.value.firstOrNull { pkg in it.packages }

    /** The app's name if its messages should be read right now, else null. */
    fun readNow(pkg: String): String? = ruleFor(pkg)?.takeIf { it.readNow() }?.name

    private companion object {
        // Until the server has been reached: what 0.2.0 and earlier read.
        val DEFAULT = listOf(
            AppRule("whatsapp", "WhatsApp", listOf("com.whatsapp", "com.whatsapp.w4b"), true),
            AppRule("messages", "Messages", listOf("com.google.android.apps.messaging", "com.samsung.android.messaging"), true),
            AppRule("slack", "Slack", listOf("com.Slack"), true),
        )
    }
}
