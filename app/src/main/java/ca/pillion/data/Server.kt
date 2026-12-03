package ca.pillion.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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

class ServerError(msg: String) : Exception(msg)

/** The Pillion home server: AI replies and Home Assistant buttons. */
class Server(private val settings: Settings) {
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
            val req = Request.Builder()
                .url(base + path)
                .header("Authorization", "Bearer ${settings.token}")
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

    suspend fun hello(): String = call("GET", "/api/hello")

    suspend fun warm() { runCatching { call("POST", "/api/warm") } }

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

/** What the phone remembers: just where the server is and the key. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("pillion", Context.MODE_PRIVATE)
    var serverUrl: String
        get() = prefs.getString("server", "") ?: ""
        set(v) = prefs.edit().putString("server", v.trim()).apply()
    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(v) = prefs.edit().putString("token", v.trim()).apply()
    /** Handle messages even without Android Auto connected (for testing at home). */
    var alwaysOn: Boolean
        get() = prefs.getBoolean("always_on", false)
        set(v) = prefs.edit().putBoolean("always_on", v).apply()
    /** Read the message and options aloud. */
    var speak: Boolean
        get() = prefs.getBoolean("speak", true)
        set(v) = prefs.edit().putBoolean("speak", v).apply()
}
