package ca.pillion.data

import android.content.Context
import android.os.Build
import ca.pillion.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** One line of a chat. [gap]: the rider read the chat on the phone here and may have replied there. */
@Serializable
data class ChatLine(val sender: String, val text: String, val ts: Long = 0, val me: Boolean = false,
                    val gap: Boolean = false)

@Serializable
data class Fix(val lat: Double, val lon: Double, val speed_mps: Double? = null, val bearing: Double? = null)

@Serializable
data class Answer(val question: String, val answer: String)

/** One event from the phone's calendars (times in epoch ms). */
@Serializable
data class CalEvent(
    val title: String,
    val start: Long,
    val end: Long,
    val all_day: Boolean = false,
    val location: String = "",
    val calendar: String = "",
    val private: Boolean = false,
)

/** The route set in a maps app: time and distance left (no destination). */
@Serializable
data class Nav(val app: String, val minutes_left: Double, val km_left: Double? = null, val next: String = "")

@Serializable
data class SuggestRequest(
    val app: String,
    val conversation: String,
    val sender: String,
    val is_group: Boolean,
    val messages: List<ChatLine>,
    val location: Fix? = null,
    val answers: List<Answer> = emptyList(),
    val calendar: List<CalEvent> = emptyList(),
    /** "first": the two best replies. "next": the rider said NO to those, so ask
     *  one yes/no question or offer two new replies. */
    val stage: String = "first",
    /** Replies the rider said NO to. */
    val rejected: List<String> = emptyList(),
    /** The reply the rider said was close ("" = none was). */
    val close_to: String = "",
    /** Enough questions: offer replies now. */
    val must_reply: Boolean = false,
    /** The route in Google Maps / Waze, if one is set. */
    val nav: Nav? = null,
    /** [messages] is the whole kept conversation, not just the notification. */
    val history: Boolean = false,
)

@Serializable
data class Option(val kind: String, val label: String, val text: String, val answers: List<String> = emptyList()) {
    val isQuestion get() = kind == "question"
}

@Serializable
data class Suggestions(val options: List<Option> = emptyList(), val provider: String? = null,
                       val seconds: Double? = null, val error: String? = null,
                       /** Short spoken summary when the new message is long, else "". */
                       val summary: String = "")

@Serializable
data class HaAction(val label: String, val service: String)

@Serializable
data class HaButton(val id: String, val label: String, val entity_id: String, val state: String,
                    val action: HaAction? = null, val confirm: Boolean = false)

@Serializable
private data class ButtonsReply(val buttons: List<HaButton> = emptyList())

@Serializable
private data class PressReply(val button: HaButton)

@Serializable
private data class Sent(val app: String, val conversation: String, val text: String)

@Serializable
private data class Press(val service: String?)

@Serializable
private data class SetApp(val on: Boolean)

/** One of a buddy group's quick messages. [position]: the sender's position goes with it. */
@Serializable
data class QuickMsg(val id: String, val text: String, val position: Boolean = false, val sos: Boolean = false)

@Serializable
data class Buddy(val id: String, val name: String, val me: Boolean = false, val owner: Boolean = false,
                 val sharing: Boolean = false)

/** A buddy group. [owner]: the user started it (and can change it). [code]: the
 *  4-digit join code. [ends]: when it's deleted (unix seconds) unless two of its
 *  members travel together before then; [last_trip]: when they last did. */
@Serializable
data class BuddyGroup(val id: String, val name: String, val members: List<Buddy> = emptyList(),
                      val messages: List<QuickMsg> = emptyList(), val owner: Boolean = false,
                      val code: String = "", val max_members: Int = 20, val ends: Long = 0,
                      val last_trip: Long? = null, val first_ride: Long? = null,
                      /** The user shows where they are on this group's map while on the road. */
                      val share: Boolean = false,
                      /** Only show buddies within this many km on the map (0: any distance). */
                      val map_km: Int = 0,
                      /** The group's shared route (without its line), if it has one. */
                      val route: GroupRoute? = null)

/** A stop on a shared route. */
@Serializable
data class RouteStop(val name: String, val lat: Double, val lon: Double)

/** A group's shared route. [line] ([[lat, lon], ...]) only comes with [Server.groupRoute]. */
@Serializable
data class GroupRoute(val name: String? = null, val stops: List<RouteStop> = emptyList(),
                      val distance_m: Double? = null, val duration_s: Double? = null,
                      val updated: Long = 0, val by: String? = null, val from_gpx: Boolean? = null,
                      val line: List<List<Double>> = emptyList(),
                      /** What the roads keep off: "highways", "tolls", "ferries". */
                      val avoid: List<String> = emptyList(),
                      val has_highway: Boolean? = null, val has_toll: Boolean? = null, val has_ferry: Boolean? = null,
                      /** The backup router was used, which can't avoid anything. */
                      val avoid_ignored: Boolean? = null,
                      val router: String? = null,
                      /** AI routes only: what the AI says about it, and places it couldn't find. */
                      val summary: String? = null, val missing: List<String> = emptyList())

/** The next stop ahead on the group's route, [metres] along the route from here. */
@Serializable
data class NextStop(val name: String, val lat: Double, val lon: Double, val metres: Double)

/** A place found by name (for route stops). */
@Serializable
data class Place(val name: String, val detail: String = "", val lat: Double, val lon: Double)

@Serializable
private data class RouteReply(val route: GroupRoute? = null)

@Serializable
private data class PlacesReply(val places: List<Place> = emptyList())

@Serializable
private data class RouteEdit(val name: String, val stops: List<RouteStop>, val avoid: List<String> = emptyList())

@Serializable
private data class TripAsk(val ask: String, val start: RouteStop? = null)

/** Where a buddy was on the road, [age] seconds ago. [heading]: degrees, when moving. */
@Serializable
data class BuddySpot(val id: String, val name: String, val lat: Double, val lon: Double, val speed: Double = 0.0,
                     val heading: Double? = null, val age: Int = 0,
                     /** With a group route: how far along it (m), how far from it (m), and the next stop (own spot only). */
                     val along_m: Double? = null, val off_m: Double? = null, val off_route: Boolean = false,
                     val next_stop: NextStop? = null)

/** A group's map: the buddies on the road who show theirs (only if the user shows theirs too). */
@Serializable
data class GroupMap(val sharing: Boolean = false, val map_km: Int = 0, val me: BuddySpot? = null,
                    val buddies: List<BuddySpot> = emptyList(), val others_sharing: Int = 0,
                    /** When the group's route last changed (null: no route). */
                    val route_updated: Long? = null)

@Serializable
private data class GroupMine(val share: Boolean? = null, val map_km: Int? = null)

/** A new quick message for a group being made or changed (the server gives it its id). */
@Serializable
data class QuickDraft(val text: String, val position: Boolean = false, val sos: Boolean = false, val id: String? = null)

@Serializable
private data class GroupEdit(val name: String? = null, val messages: List<QuickDraft>? = null, val new_code: Boolean? = null,
                             val first_ride: Long? = null)

@Serializable
private data class JoinCode(val code: String)

@Serializable
private data class Here(val lat: Double, val lon: Double, val speed: Double, val heading: Double? = null)

@Serializable
private data class GroupsReply(val groups: List<BuddyGroup> = emptyList())

/** A quick message a buddy sent. */
@Serializable
data class BuddyMsg(val id: Long, val group_id: String, val group: String, val from: String, val text: String,
                    val sos: Boolean = false, val lat: Double? = null, val lon: Double? = null, val ts: Long = 0)

@Serializable
data class BuddyInbox(val last: Long, val messages: List<BuddyMsg> = emptyList())

@Serializable
private data class GroupSend(val message: String, val lat: Double?, val lon: Double?)

class ServerError(msg: String) : Exception(msg)

/** LAN addresses where plain http is acceptable. */
fun isLocal(host: String): Boolean {
    if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan")) return true
    val p = host.split('.').mapNotNull { it.toIntOrNull() }
    if (p.size != 4) return false
    return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31)
}

/** The Pillion home server: AI replies and Home Assistant buttons. */
class Server(private val settings: Settings) {
    /** What the phone is doing, reported to the server: car, testing or idle. */
    @Volatile var mode: String = "idle"
    /** Called whenever the server sends the rider's app rules. */
    var onRules: ((AppsReply) -> Unit)? = null

    private fun takeRules(text: String) = runCatching {
        onRules?.invoke(json.decodeFromString(AppsReply.serializer(), text))
    }
    // "Google Pixel 9", "Samsung SM-S928W" (skip the maker if the model already starts with it)
    private val deviceName = ascii(
        if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL
        else "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}")

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(70, TimeUnit.SECONDS)
        .build()
    /** For AI routes, which can take a while (the server gives up at 95 s). */
    private val slowHttp = http.newBuilder().readTimeout(110, TimeUnit.SECONDS).build()
    private val jsonType = "application/json".toMediaType()

    private suspend fun call(method: String, path: String, body: String? = null, slow: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val base = settings.serverUrl.trimEnd('/')
            if (base.isBlank()) throw ServerError("Server address not set")
            val url = base.toHttpUrlOrNull() ?: throw ServerError("Server address is not valid")
            // The key must never cross the internet unencrypted.
            if (!url.isHttps && BuildConfig.HTTPS_ONLY && !(BuildConfig.DEBUG && url.host == "127.0.0.1")) throw ServerError("Use an https:// server address")
            if (!url.isHttps && !isLocal(url.host)) throw ServerError("Use https:// for an address outside your home network")
            val req = Request.Builder()
                .url(base + path)
                .header("Authorization", "Bearer ${settings.token}")
                // Lets the server list this phone and show whether it's online.
                .header("X-Pillion-Device", settings.deviceId)
                .header("X-Pillion-Device-Name", deviceName)
                .header("X-Pillion-Version", BuildConfig.VERSION_NAME)
                .header("X-Pillion-Mode", mode)
                // Riders travel: replies use the phone's own time zone.
                .header("X-Pillion-TZ", java.util.TimeZone.getDefault().id)
                .apply {
                    // Cloudflare Access service token: Cloudflare turns away
                    // anything without it before it reaches the home network.
                    if (settings.cfClientId.isNotBlank()) {
                        header("CF-Access-Client-Id", settings.cfClientId)
                        header("CF-Access-Client-Secret", settings.cfClientSecret)
                    }
                }
                .method(method, body?.toRequestBody(jsonType) ?: if (method == "POST") "{}".toRequestBody(jsonType) else null)
                .build()
            (if (slow) slowHttp else http).newCall(req).execute().use { r ->
                val text = r.body.string()
                if (!r.isSuccessful) {
                    val detail = runCatching {
                        json.parseToJsonElement(text).let { e ->
                            (e as? kotlinx.serialization.json.JsonObject)?.let { o ->
                                (o["error"] ?: o["detail"])?.toString()?.trim('"')
                            }
                        }
                    }.getOrNull()
                    throw ServerError(detail ?: "Server said ${r.code}")
                }
                text
            }
        }

    suspend fun hello(): String = call("GET", "/api/hello").also(::takeRules)

    suspend fun warm() { runCatching { call("POST", "/api/warm") } }

    /** Heartbeat: "I'm still here" (or, with mode idle, "I've stopped"). */
    suspend fun ping() { runCatching { takeRules(call("POST", "/api/ping")) } }

    suspend fun apps() { takeRules(call("GET", "/api/apps")) }

    /** A one-time link that opens the rider's settings page, signed in. */
    suspend fun loginLink(): String =
        Regex("\"url\":\"([^\"]+)\"").find(call("POST", "/api/login-link"))?.groupValues?.get(1)
            ?: throw ServerError("The server didn't send a link")

    /** Turn one app on or off for this rider (saved on the server). */
    suspend fun setApp(key: String, on: Boolean) {
        takeRules(call("POST", "/api/apps/$key", json.encodeToString(SetApp.serializer(), SetApp(on))))
    }

    suspend fun suggest(req: SuggestRequest): Suggestions =
        json.decodeFromString(call("POST", "/api/suggest", json.encodeToString(SuggestRequest.serializer(), req)))

    suspend fun sent(app: String, conversation: String, text: String) {
        runCatching { call("POST", "/api/sent", json.encodeToString(Sent.serializer(), Sent(app, conversation, text))) }
    }

    suspend fun groups(): List<BuddyGroup> =
        json.decodeFromString(GroupsReply.serializer(), call("GET", "/api/groups")).groups

    /** Send quick message [msg] to group [group], with the position if it goes with it. */
    suspend fun groupSend(group: String, msg: QuickMsg, fix: Fix?) {
        val pos = if (msg.position) fix else null
        call("POST", "/api/groups/$group/send",
            json.encodeToString(GroupSend.serializer(), GroupSend(msg.id, pos?.lat, pos?.lon)))
    }

    /** Start a group; the reply carries its join code. */
    suspend fun createGroup(name: String, messages: List<QuickDraft>, firstRide: Long? = null): BuddyGroup =
        json.decodeFromString(BuddyGroup.serializer(), call("POST", "/api/groups",
            json.encodeToString(GroupEdit.serializer(), GroupEdit(name = name, messages = messages, first_ride = firstRide))))

    /** Join with the 4 digits, or what a group's QR code says. */
    suspend fun joinGroup(code: String): BuddyGroup =
        json.decodeFromString(BuddyGroup.serializer(), call("POST", "/api/groups/join",
            json.encodeToString(JoinCode.serializer(), JoinCode(code))))

    /** The owner renames it, changes its messages or first ride date ([firstRide]:
     *  end of that day, unix seconds; 0 = no date; null = unchanged) or gives it a new code. */
    suspend fun updateGroup(id: String, name: String? = null, messages: List<QuickDraft>? = null,
                            newCode: Boolean = false, firstRide: Long? = null): BuddyGroup =
        json.decodeFromString(BuddyGroup.serializer(), call("PUT", "/api/groups/$id",
            json.encodeToString(GroupEdit.serializer(), GroupEdit(name, messages, if (newCode) true else null, firstRide))))

    /** The owner ends the group for everyone. */
    suspend fun endGroup(id: String) { call("DELETE", "/api/groups/$id") }

    /** Leave ([who] = your own id), or the owner removes someone. */
    suspend fun removeFromGroup(id: String, who: String) { call("DELETE", "/api/groups/$id/members/$who") }

    /** On the road: where the phone is, so the server can tell when buddies travel
     *  together, and for the maps of groups the user shows theirs on. */
    suspend fun here(fix: Fix) {
        call("POST", "/api/groups/here", json.encodeToString(Here.serializer(),
            Here(fix.lat, fix.lon, fix.speed_mps ?: 0.0, fix.bearing?.takeIf { (fix.speed_mps ?: 0.0) >= 1.0 })))
    }

    /** Off the road: off every group map now. */
    suspend fun gone() { call("DELETE", "/api/groups/here") }

    /** A group's map: where the buddies showing theirs are. */
    suspend fun groupMap(id: String): GroupMap =
        json.decodeFromString(GroupMap.serializer(), call("GET", "/api/groups/$id/map"))

    /** The user's own choices for a group: show me on its map, show buddies within [mapKm] km. */
    suspend fun setMine(id: String, share: Boolean? = null, mapKm: Int? = null): BuddyGroup =
        json.decodeFromString(BuddyGroup.serializer(), call("PUT", "/api/groups/$id/me",
            json.encodeToString(GroupMine.serializer(), GroupMine(share, mapKm))))

    /** A group's shared route with its line, or null. */
    suspend fun groupRoute(id: String): GroupRoute? =
        json.decodeFromString(RouteReply.serializer(), call("GET", "/api/groups/$id/route")).route

    /** The group's owner sets its route: the server works out the roads between the stops. */
    suspend fun setRoute(id: String, name: String, stops: List<RouteStop>, avoid: List<String>): BuddyGroup =
        json.decodeFromString(BuddyGroup.serializer(), call("PUT", "/api/groups/$id/route",
            json.encodeToString(RouteEdit.serializer(), RouteEdit(name, stops, avoid))))

    /** The AI makes a route from [ask] ("a twisty half-day loop with a coffee
     *  stop"), starting at [start] (else the user's home). Not saved: it comes
     *  back to check and change. Takes up to a minute or so. */
    suspend fun aiRoute(id: String, ask: String, start: RouteStop?): GroupRoute =
        json.decodeFromString(RouteReply.serializer(), call("POST", "/api/groups/$id/route/ai",
            json.encodeToString(TripAsk.serializer(), TripAsk(ask, start)), slow = true)).route
            ?: throw ServerError("No route came back")

    suspend fun clearRoute(id: String): BuddyGroup =
        json.decodeFromString(BuddyGroup.serializer(), call("DELETE", "/api/groups/$id/route"))

    /** Places called [q], nearest to [near] first. */
    suspend fun places(q: String, near: Fix?): List<Place> {
        val at = near?.let { "&lat=${it.lat}&lon=${it.lon}" } ?: ""
        return json.decodeFromString(PlacesReply.serializer(),
            call("GET", "/api/places?q=${java.net.URLEncoder.encode(q, "UTF-8")}$at")).places
    }

    /** Quick messages from buddies after [after]; waits up to [wait] s for one. */
    suspend fun groupInbox(after: Long, wait: Int): BuddyInbox =
        json.decodeFromString(BuddyInbox.serializer(), call("GET", "/api/groups/inbox?after=$after&wait=$wait"))

    suspend fun buttons(): List<HaButton> =
        json.decodeFromString(ButtonsReply.serializer(), call("GET", "/api/buttons")).buttons

    suspend fun press(button: HaButton): HaButton =
        json.decodeFromString(PressReply.serializer(),
            call("POST", "/api/buttons/${button.id}", json.encodeToString(Press.serializer(), Press(button.action?.service)))).button
}

/** Header values must be printable ASCII. */
private fun ascii(s: String) = s.filter { it.code in 32..126 }.trim().ifEmpty { "Phone" }.take(80)

/** What the phone remembers: just where the server is and the key. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("pillion", Context.MODE_PRIVATE)
    var serverUrl: String
        get() = prefs.getString("server", "") ?: ""
        set(v) = prefs.edit().putString("server", v.trim()).apply()
    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(v) = prefs.edit().putString("token", v.trim()).apply()
    /** A random id for this install, so the server can tell phones apart. */
    val deviceId: String
        get() = prefs.getString("device_id", null) ?: java.util.UUID.randomUUID().toString()
            .also { prefs.edit().putString("device_id", it).apply() }
    /** Cloudflare Access service token (optional). */
    var cfClientId: String
        get() = prefs.getString("cf_id", "") ?: ""
        set(v) = prefs.edit().putString("cf_id", v.trim()).apply()
    var cfClientSecret: String
        get() = prefs.getString("cf_secret", "") ?: ""
        set(v) = prefs.edit().putString("cf_secret", v.trim()).apply()
    /** Riding with the phone's own riding screen (no Android Auto). */
    var phoneRide: Boolean
        get() = prefs.getBoolean("phone_ride", false)
        set(v) = prefs.edit().putBoolean("phone_ride", v).apply()
    /** Handle messages even without Android Auto connected (for testing at home). */
    var alwaysOn: Boolean
        get() = prefs.getBoolean("always_on", false)
        set(v) = prefs.edit().putBoolean("always_on", v).apply()
    /**
     * How much is said out loud:
     *  announce - "New WhatsApp message from Alex", then the rider taps Read / Summary
     *  all      - read the message and the options straight away
     *  off      - nothing
     */
    var speechMode: String
        get() = prefs.getString("speech_mode", null) ?: if (prefs.getBoolean("speak", true)) "announce" else "off"
        set(v) = prefs.edit().putString("speech_mode", v).apply()
    val speak: Boolean get() = speechMode != "off"
    /** Minutes a message waits for an answer before it counts as read (0 = no limit). */
    var waitMinutes: Int
        get() = prefs.getInt("wait_minutes", 30)
        set(v) = prefs.edit().putInt("wait_minutes", v).apply()
    /** Text-to-speech voice name ("" = the phone's default) and speed (1.0 = normal). */
    var voice: String
        get() = prefs.getString("voice", "") ?: ""
        set(v) = prefs.edit().putString("voice", v).apply()
    var speechRate: Float
        get() = prefs.getFloat("speech_rate", 1.0f)
        set(v) = prefs.edit().putFloat("speech_rate", v).apply()
    /** How speech plays: "guidance" (like a navigation voice) or "media"
     *  (like music; for cars that keep the navigation voice silent). */
    var carAudio: String
        get() = prefs.getString("car_audio", "guidance") ?: "guidance"
        set(v) = prefs.edit().putString("car_audio", v).apply()
    /** Answer YES / NO questions by voice too (needs the microphone). */
    var voiceAnswers: Boolean
        get() = prefs.getBoolean("voice_answers", false)
        set(v) = prefs.edit().putBoolean("voice_answers", v).apply()
    /** Phone calendars the rider has unticked. */
    var hiddenCalendars: Set<Long>
        get() = prefs.getStringSet("hidden_calendars", emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()
        set(v) = prefs.edit().putStringSet("hidden_calendars", v.map { it.toString() }.toSet()).apply()
}
