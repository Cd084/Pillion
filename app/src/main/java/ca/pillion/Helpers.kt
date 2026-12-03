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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ca.pillion.car.PillionCarAppService
import ca.pillion.data.Fix
import ca.pillion.messages.Conversation
import ca.pillion.messages.Phase

/** Talks through the phone's audio, i.e. the Bluetooth earbuds (or the car). */
class Speaker(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs).build()
    private var ready = false
    private var pending: String? = null
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
        if (ready) pending?.let { pending = null; say(it) }
    }

    init {
        tts.setAudioAttributes(attrs)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { audio.abandonAudioFocusRequest(focus) }
            @Deprecated("old API") override fun onError(id: String?) { audio.abandonAudioFocusRequest(focus) }
        })
    }

    fun say(text: String) {
        if (!ready) { pending = text; return }
        audio.requestAudioFocus(focus)
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "pillion")
    }

    fun stop() { tts.stop(); audio.abandonAudioFocusRequest(focus) }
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

/** Heads-up alerts on the car screen. Tapping one opens that conversation. */
class Notifier(private val context: Context) {
    private val nm = NotificationManagerCompat.from(context)

    init {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages while riding", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // we speak instead
            })
    }

    @SuppressLint("MissingPermission")
    fun show(c: Conversation) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = Intent(Intent.ACTION_VIEW)
            .setComponent(ComponentName(context, PillionCarAppService::class.java))
            .setData(Uri.fromParts("pillion", "conversation", c.id))
        val tap = CarPendingIntent.getCarApp(context, c.id.hashCode(), open, 0)
        val text = when (c.phase) {
            Phase.READY -> "${c.latest}  ·  ${c.options.size} replies ready"
            Phase.FAILED -> "${c.latest}  ·  no replies: ${c.error}"
            Phase.THINKING -> c.latest
        }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle("${c.sender} · ${c.app}")
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
            .extend(
                CarAppExtender.Builder()
                    .setContentTitle("${c.sender} · ${c.app}")
                    .setContentText(text)
                    .setContentIntent(tap)
                    .setImportance(NotificationManager.IMPORTANCE_HIGH)
                    .build()
            )
            .build()
        nm.notify(c.id, 1, n)
    }

    fun cancel(id: String) = nm.cancel(id, 1)

    companion object { const val CHANNEL = "riding" }
}
