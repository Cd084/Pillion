package ca.pillion

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.car.app.connection.CarConnection
import ca.pillion.buddies.Buddies
import ca.pillion.data.AppRules
import ca.pillion.data.ChatLine
import ca.pillion.data.PhoneCalendar
import ca.pillion.data.Server
import ca.pillion.data.Settings
import ca.pillion.messages.Conversation
import ca.pillion.messages.History
import ca.pillion.messages.Inbox
import ca.pillion.ride.Ride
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
    lateinit var history: History
    lateinit var speaker: Speaker
    lateinit var location: LocationTracker
    lateinit var notifier: Notifier
    lateinit var ride: Ride
    lateinit var voice: ca.pillion.ride.Voice
    lateinit var buddies: Buddies

    private val _carConnected = MutableStateFlow(false)
    val carConnected: StateFlow<Boolean> = _carConnected

    private val _phoneRide = MutableStateFlow(false)
    /** Riding with the phone's riding screen (Start riding / Stop). */
    val phoneRide: StateFlow<Boolean> = _phoneRide

    /** Handle messages only on the road: Android Auto, the phone's riding screen, or testing. */
    val active: Boolean get() = _carConnected.value || _phoneRide.value || settings.alwaysOn

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        server = Server(settings)
        rules = AppRules(this)
        server.onRules = rules::update
        history = History(this, rules)
        speaker = Speaker(this, settings) { _carConnected.value }
        calendar = PhoneCalendar(this)
        location = LocationTracker(this)
        notifier = Notifier(this)
        inbox = Inbox(this, scope)
        buddies = Buddies(this, scope)
        voice = ca.pillion.ride.Voice(this) { _carConnected.value }
        ride = Ride(this, scope)
        buddies.start()
        _phoneRide.value = settings.phoneRide
        if (_phoneRide.value) notifier.riding(true)

        CarConnection(this).type.observeForever { type -> setCar(type == CarConnection.CONNECTION_TYPE_PROJECTION) }
        // Android Auto only tells the car apps it accepts when it connects, and
        // it no longer accepts sideloaded ones. So also ask it directly, now
        // and then and whenever a message comes in.
        scope.launch { while (isActive) { checkCar(); delay(30_000) } }
        updateRiding()
    }

    private fun setCar(connected: Boolean) {
        if (connected == _carConnected.value) return
        _carConnected.value = connected
        Log.i("Pillion", "Android Auto ${if (connected) "connected" else "disconnected"}")
        updateRiding()
    }

    /** Ask Android Auto whether it's running. Same question CarConnection asks. */
    fun checkCar(): Boolean {
        val connected = runCatching {
            contentResolver.query(Uri.parse("content://androidx.car.app.connection"), arrayOf("CarConnectionState"),
                null, null, null)?.use { c ->
                c.moveToNext() && c.getInt(c.getColumnIndexOrThrow("CarConnectionState")) == CarConnection.CONNECTION_TYPE_PROJECTION
            }
        }.getOrNull()
        if (connected != null) setCar(connected)
        return _carConnected.value
    }

    /** Start or stop riding with the phone's riding screen. */
    fun setPhoneRide(on: Boolean) {
        settings.phoneRide = on
        _phoneRide.value = on
        notifier.riding(on)
        if (!on) ride.stop()
        updateRiding()
    }

    /** True while the riding screen is on show (it says so). */
    @Volatile var rideScreenShowing = false

    private var heartbeat: Job? = null

    fun updateRiding() {
        if (::buddies.isInitialized) buddies.wake() // long poll on the road, slow checks off it
        server.mode = when {
            _carConnected.value -> "car"
            _phoneRide.value -> "phone"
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
    fun simulate(sender: String = "Alex", text: String = "when will you be home?") {
        inbox.incoming(
            Conversation(
                id = "test|$sender", app = "Test", title = sender, sender = sender, isGroup = false,
                lines = listOf(ChatLine(sender, text, System.currentTimeMillis())), reply = null,
            )
        )
    }
}
