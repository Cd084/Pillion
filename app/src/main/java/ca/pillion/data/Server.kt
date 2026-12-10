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
    private val jsonType = "application/json".toMediaType()

    private suspend fun call(method: String, path: String, body: String? = null): String =
        withContext(Dispatchers.IO) {
            val base = settings.serverUrl.trimEnd('/')
            if (base.isBlank()) throw ServerError("Server address not set")
            val url = base.toHttpUrlOrNull() ?: throw ServerError("Server address is not valid")
            // The key must never cross the internet unencrypted.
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
            http.newCall(req).execute().use { r ->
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
     *  announce - "New WhatsApp message from Sarah", then the rider taps Read / Summary
     *  all      - read the message and the options straight away
     *  off      - nothing
     */
    var speechMode: String
        get() = prefs.getString("speech_mode", null) ?: if (prefs.getBoolean("speak", true)) "announce" else "off"
        set(v) = prefs.edit().putString("speech_mode", v).apply()
    val speak: Boolean get() = speechMode != "off"
    /** Text-to-speech voice name ("" = the phone's default) and speed (1.0 = normal). */
    var voice: String
        get() = prefs.getString("voice", "") ?: ""
        set(v) = prefs.edit().putString("voice", v).apply()
    var speechRate: Float
        get() = prefs.getFloat("speech_rate", 1.0f)
        set(v) = prefs.edit().putFloat("speech_rate", v).apply()
    /** Phone calendars the rider has unticked. */
    var hiddenCalendars: Set<Long>
        get() = prefs.getStringSet("hidden_calendars", emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()
        set(v) = prefs.edit().putStringSet("hidden_calendars", v.map { it.toString() }.toSet()).apply()
}
