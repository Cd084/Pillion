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

@Serializable
data class ChatLine(val sender: String, val text: String, val ts: Long = 0, val me: Boolean = false)

@Serializable
data class Fix(val lat: Double, val lon: Double, val speed_mps: Double? = null, val bearing: Double? = null)

@Serializable
data class Answer(val question: String, val answer: String)

@Serializable
data class SuggestRequest(
    val app: String,
    val conversation: String,
    val sender: String,
    val is_group: Boolean,
    val messages: List<ChatLine>,
    val location: Fix? = null,
    val answers: List<Answer> = emptyList(),
)

@Serializable
data class Option(val kind: String, val label: String, val text: String, val answers: List<String> = emptyList()) {
    val isQuestion get() = kind == "question"
}

@Serializable
data class Suggestions(val options: List<Option> = emptyList(), val provider: String? = null,
                       val seconds: Double? = null, val error: String? = null)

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
    var onRules: ((List<AppRule>) -> Unit)? = null

    private fun takeRules(text: String) = runCatching {
        json.decodeFromString(AppsReply.serializer(), text).apps?.let { onRules?.invoke(it) }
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
    /** Handle messages even without Android Auto connected (for testing at home). */
    var alwaysOn: Boolean
        get() = prefs.getBoolean("always_on", false)
        set(v) = prefs.edit().putBoolean("always_on", v).apply()
    /** Read the message and options aloud. */
    var speak: Boolean
        get() = prefs.getBoolean("speak", true)
        set(v) = prefs.edit().putBoolean("speak", v).apply()
}
