package ca.pillion

import android.app.Application
import android.util.Log
import androidx.car.app.connection.CarConnection
import ca.pillion.data.AppRules
import ca.pillion.data.ChatLine
import ca.pillion.data.PhoneCalendar
import ca.pillion.data.Server
import ca.pillion.data.Settings
import ca.pillion.messages.Conversation
import ca.pillion.messages.Inbox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var settings: Settings
    lateinit var server: Server
    lateinit var rules: AppRules
    lateinit var calendar: PhoneCalendar
    lateinit var inbox: Inbox
    lateinit var speaker: Speaker
    lateinit var location: LocationTracker
    lateinit var notifier: Notifier

    private val _carConnected = MutableStateFlow(false)
    val carConnected: StateFlow<Boolean> = _carConnected

    /** Handle messages only on the road (or always, when testing). */
    val active: Boolean get() = _carConnected.value || settings.alwaysOn

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        server = Server(settings)
        rules = AppRules(this)
        server.onRules = rules::update
        speaker = Speaker(this, settings)
        calendar = PhoneCalendar(this)
        location = LocationTracker(this)
        notifier = Notifier(this)
        inbox = Inbox(this, scope)

        CarConnection(this).type.observeForever { type ->
            val connected = type == CarConnection.CONNECTION_TYPE_PROJECTION
            if (connected == _carConnected.value) return@observeForever
            _carConnected.value = connected
            Log.i("Pillion", "Android Auto ${if (connected) "connected" else "disconnected"}")
            updateRiding()
        }
        updateRiding()
    }

    private var heartbeat: Job? = null

    fun updateRiding() {
        server.mode = when {
            _carConnected.value -> "car"
            settings.alwaysOn -> "testing"
            else -> "idle"
        }
        heartbeat?.cancel()
        if (active) {
            location.start()
            scope.launch { server.warm() } // load the AI model before the first message
            scope.launch { runCatching { server.apps() } } // latest app rules
            // Check in every minute so the server's settings page shows "online".
            heartbeat = scope.launch {
                while (isActive) { delay(60_000); server.ping() }
            }
        } else {
            location.stop()
            scope.launch { server.ping() } // tell the server we've stopped
        }
    }

    /** A made-up message, for trying things at home. Replies go nowhere. */
    fun simulate(sender: String = "Sarah", text: String = "when will you be home?") {
        inbox.incoming(
            Conversation(
                id = "test|$sender", app = "Test", title = sender, sender = sender, isGroup = false,
                lines = listOf(ChatLine(sender, text, System.currentTimeMillis())), reply = null,
            )
        )
    }
}
