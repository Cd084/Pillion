package ca.pillion

import android.app.Application
import android.util.Log
import androidx.car.app.connection.CarConnection
import ca.pillion.data.ChatLine
import ca.pillion.data.Server
import ca.pillion.data.Settings
import ca.pillion.messages.Conversation
import ca.pillion.messages.Inbox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var settings: Settings
    lateinit var server: Server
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
        speaker = Speaker(this)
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

    fun updateRiding() {
        if (active) {
            location.start()
            scope.launch { server.warm() } // load the AI model before the first message
        } else {
            location.stop()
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
