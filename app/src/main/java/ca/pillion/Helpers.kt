package ca.pillion

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import ca.pillion.data.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import android.speech.tts.Voice
import android.os.Looper
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ca.pillion.data.Fix
import ca.pillion.messages.Conversation
import ca.pillion.messages.Phase

/** Talks through the phone's audio, i.e. the Bluetooth earbuds (or the car). */
class Speaker(context: Context, private val settings: Settings, private val inCar: () -> Boolean = { false }) {
    private val audio = context.getSystemService(AudioManager::class.java)
    /** Navigation-voice style by default; "media" plays like music instead
     *  (some cars keep the navigation channel silent for non-maps apps). */
    private fun attrs(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(if (settings.carAudio == "media") AudioAttributes.USAGE_MEDIA
                  else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    // Full (transient) focus, not "may duck": with ducking, Android Auto can
    // grant focus yet keep the voice silent while an audiobook or music plays.
    private var focus = newFocus()
    private fun newFocus() = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs())
        .setOnAudioFocusChangeListener { Log.i(AUDIO, "focus change $it") }
        .build()
    /** Bumped by [stop] so a speech still waiting for the car's channel is dropped. */
    private var gen = 0
    private val main = Handler(Looper.getMainLooper())
    private val after = mutableMapOf<String, () -> Unit>()
    private var n = 0
    private var pending = mutableListOf<Pair<String, Boolean>>()

    /** True once the speech engine has started (voices are known from then on). */
    val ready = MutableStateFlow(false)

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) main.post {
            ready.value = true
            applyVoice()
            pending.forEach { (t, add) -> say(t, add) }
            pending.clear()
        }
    }

    init {
        tts.setAudioAttributes(attrs())
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (!tts.isSpeaking) audio.abandonAudioFocusRequest(focus)
                id?.let { after.remove(it) }?.let { main.post(it) }
            }
            @Deprecated("old API") override fun onError(id: String?) {
                Log.w(AUDIO, "speech error")
                audio.abandonAudioFocusRequest(focus)
                id?.let { after.remove(it) }
            }
            override fun onError(id: String?, code: Int) {
                Log.w(AUDIO, "speech error $code")
                audio.abandonAudioFocusRequest(focus)
                id?.let { after.remove(it) }
            }
        })
    }

    /**
     * Speak [text]. With [add] it waits for what's being said to finish,
     * otherwise it interrupts. [then] runs (on the main thread) once this
     * text has been fully spoken; not if it was cut off.
     */
    fun say(text: String, add: Boolean = false, then: (() -> Unit)? = null) {
        // Debug builds only: the PC test rig shows what was said.
        if (BuildConfig.DEBUG) android.util.Log.i("Pillion.Say", text)
        if (!ready.value) { pending += text to add; return }
        val wasSpeaking = tts.isSpeaking
        if (!wasSpeaking) {
            // Settings may have changed since the last time.
            audio.abandonAudioFocusRequest(focus)
            focus = newFocus()
            tts.setAudioAttributes(attrs())
        }
        val got = audio.requestAudioFocus(focus)
        val car = inCar()
        Log.i(AUDIO, "speak: focus=${if (got == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "granted" else "refused($got)"}" +
            " usage=${settings.carAudio} car=$car")
        val id = "pillion-${n++}"
        if (then != null) after[id] = then
        if (!add) after.keys.retainAll(setOf(id)) // interrupted ones won't finish
        val mode = if (add) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        // In the car the head unit needs a moment to switch its channel over
        // after the focus change, or the first words (or all of them) are lost.
        if (car && !wasSpeaking) {
            val g = gen
            main.postDelayed({ if (g == gen) tts.speak(text, mode, Bundle(), id) }, CAR_LEAD_MS)
        } else tts.speak(text, mode, Bundle(), id)
    }

    fun stop() { gen++; after.clear(); tts.stop(); audio.abandonAudioFocusRequest(focus) }

    /** Voices for the phone's language, installed ones first. */
    fun voices(): List<Voice> {
        if (!ready.value) return emptyList()
        val lang = Locale.getDefault().language
        return runCatching { tts.voices.orEmpty() }.getOrDefault(emptySet())
            .filter { it.locale.language == lang && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
            .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.locale.toString() }, { it.name }))
    }

    /** Use the voice and speed chosen in the phone app. */
    fun applyVoice() {
        if (!ready.value) return
        tts.setSpeechRate(settings.speechRate)
        val v = settings.voice
        if (v.isEmpty()) tts.voice = tts.defaultVoice ?: return
        else voices().firstOrNull { it.name == v }?.let { tts.voice = it }
    }

    companion object {
        private const val AUDIO = "Pillion.Audio"
        private const val CAR_LEAD_MS = 700L

        /** "English (United States) · iom", plus "(needs internet)" for network voices. */
        fun label(v: Voice): String {
            val code = v.name.substringAfter("-x-", v.name).substringBefore("-")
            return "${v.locale.displayName} · $code" + if (v.isNetworkConnectionRequired) " (needs internet)" else ""
        }
    }
}

/** Keeps a recent GPS fix while riding, so replies can mention ETAs. */
class LocationTracker(private val context: Context) {
    private val lm = context.getSystemService(LocationManager::class.java)
    @Volatile private var last: Location? = null
    private var running = false
    private val listener = LocationListener { last = it }

    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (running || !allowed()) return
        val provider = if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER
                       else LocationManager.GPS_PROVIDER
        lm.requestLocationUpdates(provider, 5_000L, 10f, listener, context.mainLooper)
        running = true
    }

    fun stop() {
        if (!running) return
        lm.removeUpdates(listener)
        running = false
    }

    @SuppressLint("MissingPermission")
    fun fix(): Fix? {
        val l = last ?: if (allowed()) {
            listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { lm.hasProvider(it) }
                .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                .maxByOrNull { it.time }
        } else null
        l ?: return null
        if (System.currentTimeMillis() - l.time > 10 * 60_000) return null // too old to be useful
        return Fix(
            lat = l.latitude, lon = l.longitude,
            speed_mps = if (l.hasSpeed()) l.speed.toDouble() else null,
            bearing = if (l.hasBearing()) l.bearing.toDouble() else null,
        )
    }
}

/** A phone notification for each message Pillion is handling (silent: it speaks instead). */
class Notifier(private val context: Context) {
    private val nm = NotificationManagerCompat.from(context)

    init {
        val m = context.getSystemService(NotificationManager::class.java)
        m.createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages on the road", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // we speak instead
            })
        m.createNotificationChannel(NotificationChannel(RIDING_CHANNEL, "Road mode", NotificationManager.IMPORTANCE_LOW))
        // Buddies' quick messages when not on the road: these do make a sound.
        m.createNotificationChannel(NotificationChannel(BUDDY_CHANNEL, "Buddy messages", NotificationManager.IMPORTANCE_HIGH))
        m.createNotificationChannel(
            NotificationChannel(POPUP_CHANNEL, "Road screen pop-up", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
            })
    }

    @SuppressLint("MissingPermission")
    fun show(c: Conversation) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val text = when (c.phase) {
            Phase.READY -> "${c.latest}  ·  ${c.options.size} replies ready"
            Phase.FAILED -> "${c.latest}  ·  no replies: ${c.error}"
            Phase.THINKING -> c.latest
        }.let { if (c.isLong) "Long message" else it }
        val title = "${c.sender} · ${c.app}"
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true) // a new message re-alerts: the inbox cancels first
            .setAutoCancel(true)
        val n = ca.pillion.car.CarNotify.extend(context, b, title, if (c.isLong) "Long message" else "Tap to answer").build()
        nm.notify(c.id, 1, n)
    }

    private fun rideIntent(stop: Boolean = false, code: Int = 0) = android.app.PendingIntent.getActivity(
        context, code, Intent(context, ca.pillion.ride.RideActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(ca.pillion.ride.RideActivity.EXTRA_STOP, stop),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

    /** While riding with the phone: a quiet "Riding" notification that opens the screen. */
    @SuppressLint("MissingPermission")
    fun riding(on: Boolean) {
        if (!on) { nm.cancel(RIDING_ID); return }
        if (!allowed()) return
        nm.notify(RIDING_ID, NotificationCompat.Builder(context, RIDING_CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("Pillion: road mode on")
            .setContentText("Tap for the road screen")
            .setOngoing(true)
            .setContentIntent(rideIntent())
            .addAction(0, "Stop road mode", rideIntent(stop = true, code = 1))
            .build())
    }

    /** A message came in while the riding screen is hidden: bring it up
     *  (over the lock screen too), or at least show a heads-up to tap. */
    @SuppressLint("MissingPermission")
    fun popUp(c: Conversation) {
        // With "Display over other apps" Android lets Pillion come to the front
        // itself, even over maps. Without it, a locked phone still shows the
        // full-screen alert below; an unlocked one shows a banner to tap.
        if (android.provider.Settings.canDrawOverlays(context)) {
            runCatching {
                context.startActivity(Intent(context, ca.pillion.ride.RideActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }.onFailure { android.util.Log.w("Pillion", "couldn't bring the riding screen up", it) }
        }
        if (!allowed()) return
        nm.notify(POPUP_ID, NotificationCompat.Builder(context, POPUP_CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("${c.from} · ${c.app}")
            .setContentText("Tap to answer")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .setContentIntent(rideIntent(code = 2))
            .setFullScreenIntent(rideIntent(code = 3), true)
            .build())
    }

    fun clearPopUp() = nm.cancel(POPUP_ID)

    /** A buddy's quick message while not on the road. Tapping it opens their
     *  position in a maps app when it came with one. */
    @SuppressLint("MissingPermission")
    fun buddy(m: ca.pillion.data.BuddyMsg, where: String?) {
        if (!allowed()) return
        val open = if (m.lat != null && m.lon != null)
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:${m.lat},${m.lon}?q=${m.lat},${m.lon}(${android.net.Uri.encode(m.from)})"))
        else Intent(context, ca.pillion.ride.RideActivity::class.java)
        val tap = android.app.PendingIntent.getActivity(context, m.id.toInt(), open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify("buddy", m.id.toInt(), NotificationCompat.Builder(context, BUDDY_CHANNEL)
            .setSmallIcon(if (m.sos) R.drawable.ic_warning else R.drawable.ic_group)
            .setContentTitle(if (m.sos) "S.O.S. from ${m.from} · ${m.group}" else "${m.from} · ${m.group}")
            .setContentText(m.text + (where?.let { " · $it" } ?: if (m.lat != null) " · tap for their position" else ""))
            .setCategory(if (m.sos) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build())
    }

    private fun allowed() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun cancel(id: String) = nm.cancel(id, 1)

    companion object {
        const val CHANNEL = "riding"
        const val RIDING_CHANNEL = "riding_on"
        const val POPUP_CHANNEL = "riding_popup"
        const val BUDDY_CHANNEL = "buddies"
        const val RIDING_ID = 7001
        const val POPUP_ID = 7002
    }
}
