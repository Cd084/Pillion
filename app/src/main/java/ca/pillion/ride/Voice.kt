package ca.pillion.ride

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** What the rider said. */
enum class Heard { YES, NO, AGAIN }

/**
 * Audio from somewhere other than the phone: the car's microphone in the
 * Google Play build. 16 kHz, mono, 16-bit PCM.
 */
interface MicSource {
    /** Start recording; null if the microphone can't be had. */
    fun start(): Boolean
    /** Read into [buf]; -1 when it has ended (e.g. the rider closed the mic on the car screen). */
    fun read(buf: ByteArray): Int
    fun stop()
}

/**
 * Voice answers: after a YES / NO question has been said, listen for a few
 * seconds for "yes", "no" or "again". Recognised on the phone only (Android's
 * on-device recognizer); the audio is never saved or sent anywhere.
 *
 * In the car the audio comes from the car's microphone ([carMic], Google Play
 * build); without one, Pillion doesn't listen in the car. On the phone it comes
 * from a Bluetooth headset (helmet intercom, earbuds) if one is connected,
 * otherwise the phone's microphone.
 */
class Voice(private val context: Context, private val inCar: () -> Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening

    /** Set by the car screens while Android Auto is showing them (Play build). */
    @Volatile var carMic: MicSource? = null
    /** Debug builds only (the PC test rig): a WAV file heard instead of the microphone. */
    @Volatile var testAudio: java.io.File? = null

    private var recognizer: SpeechRecognizer? = null
    private var pump: Thread? = null
    @Volatile private var pumping = false
    private var focus: AudioFocusRequest? = null
    private var sco = false
    private var done: ((Heard?, String) -> Unit)? = null
    private var gen = 0

    fun permitted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Android's on-device recognizer is there (it may still need its language pack). */
    fun available() = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /**
     * Whether the on-device recognizer has the phone's language: "ready",
     * "downloading", "download" (it can be fetched) or "none". Main thread.
     */
    fun checkLanguage(then: (String) -> Unit) {
        if (!available()) return then("none")
        if (Build.VERSION.SDK_INT < 33) return then("ready")
        val r = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrElse { return then("none") }
        val lang = Locale.getDefault().language
        fun has(list: List<String>) = list.any { it.substringBefore('-').equals(lang, true) }
        r.checkRecognitionSupport(langIntent(), ContextCompat.getMainExecutor(context), object : android.speech.RecognitionSupportCallback {
            override fun onSupportResult(s: android.speech.RecognitionSupport) {
                r.destroy()
                then(when {
                    has(s.installedOnDeviceLanguages) -> "ready"
                    has(s.pendingOnDeviceLanguages) -> "downloading"
                    has(s.supportedOnDeviceLanguages) -> "download"
                    else -> "none"
                })
            }
            override fun onError(error: Int) { r.destroy(); then("ready") }
        })
    }

    /** Ask Android to fetch the on-device language pack (it may ask the rider first). */
    fun downloadLanguage() {
        if (Build.VERSION.SDK_INT < 33) return
        runCatching {
            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            r.triggerModelDownload(langIntent())
            main.postDelayed({ r.destroy() }, 5_000)
        }.onFailure { Log.w(TAG, "download", it) }
    }

    private fun langIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())

    /** Whether Pillion can listen right now, and if not, why. */
    fun canListen(): String? = when {
        testAudio != null -> null
        !permitted() -> "Microphone not allowed"
        !available() -> "This phone has no on-device speech recognition"
        inCar() && (carMic == null || Build.VERSION.SDK_INT < 33) -> "No car microphone"
        else -> null
    }

    /**
     * Listen for one answer. [then] gets YES / NO / AGAIN, or null with what was
     * heard ("" for nothing). Main thread only.
     */
    fun listen(then: (Heard?, String) -> Unit) {
        cancel()
        canListen()?.let { Log.i(TAG, "not listening: $it"); then(null, ""); return }
        val my = ++gen
        done = then
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        if (Build.VERSION.SDK_INT >= 33) {
            intent.putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(Words.BIAS))
            // Our own audio: the car's microphone, or a Bluetooth headset's.
            val fd = openSource()
            if (fd != null) {
                intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, fd)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            } else if (inCar()) { finish(my, null, ""); return }
        }
        holdFocus()
        val r = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrElse {
            Log.w(TAG, "no recognizer", it); finish(my, null, ""); return
        }
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            // What's been heard so far: kept for when the window closes without a final result.
            var soFar = ""
            override fun onPartialResults(b: Bundle?) {
                val t = texts(b)
                t.firstOrNull()?.takeIf { it.isNotBlank() }?.let { soFar = it }
                Words.best(t)?.let { finish(my, it, "") }
            }
            override fun onResults(b: Bundle?) {
                val t = texts(b).ifEmpty { listOf(soFar) }
                finish(my, Words.best(t), t.firstOrNull().orEmpty())
            }
            override fun onError(error: Int) {
                if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    Log.w(TAG, "recognizer error $error")
                finish(my, Words.match(soFar), soFar)
            }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        _listening.value = true
        r.startListening(intent)
        // A short window: stop, then give up if nothing came back.
        main.postDelayed({ if (gen == my) runCatching { recognizer?.stopListening() }; stopPump() }, TIMERS, LISTEN_MS)
        main.postDelayed({ finish(my, null, "") }, TIMERS, LISTEN_MS + 2_500)
    }

    /** Stop listening without an answer (the rider tapped, or the question changed). */
    fun cancel() {
        gen++
        done = null
        cleanUp()
    }

    private fun finish(my: Int, heard: Heard?, text: String) {
        if (my != gen) return
        gen++
        val cb = done
        done = null
        cleanUp()
        Log.i(TAG, "heard ${heard ?: if (text.isBlank()) "nothing" else "something else"}")
        cb?.invoke(heard, text)
    }

    private fun cleanUp() {
        main.removeCallbacksAndMessages(TIMERS)
        recognizer?.let { runCatching { it.cancel() }; runCatching { it.destroy() } }
        recognizer = null
        stopPump()
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        if (sco) { runCatching { audio.clearCommunicationDevice() }; sco = false }
        _listening.value = false
    }

    private fun texts(b: Bundle?): List<String> =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

    /** Pauses music while listening, as the car asks for. */
    private fun holdFocus() {
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { }
            .build()
        audio.requestAudioFocus(f)
        focus = f
    }

    /**
     * A pipe of 16 kHz mono PCM from the car's microphone, or from a Bluetooth
     * headset on the phone; null to let the recognizer use the phone's own mic
     * (or, in the car, when there's no car microphone).
     */
    @SuppressLint("MissingPermission")
    private fun openSource(): ParcelFileDescriptor? {
        val source: MicSource = testAudio?.let(::fileMic)
            ?: if (inCar()) carMic ?: return null else headsetMic() ?: return null
        if (!source.start()) return null
        val (read, write) = ParcelFileDescriptor.createPipe()
        pumping = true
        pump = Thread({
            val buf = ByteArray(1024)
            var total = 0L
            var peak = 0
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                runCatching {
                    while (pumping) {
                        val n = source.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            out.write(buf, 0, n)
                            total += n
                            for (i in 0 until n - 1 step 2) peak = maxOf(peak, kotlin.math.abs((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)))
                        }
                    }
                }
            }
            runCatching { source.stop() }
            Log.i(TAG, "audio: ${total / (RATE * 2.0)} s, peak $peak")
        }, "pillion-mic").also { it.start() }
        return read
    }

    private fun stopPump() { pumping = false; pump = null }

    /** Debug: a WAV file played in real time, then silence. */
    private fun fileMic(f: java.io.File): MicSource = object : MicSource {
        var data = ByteArray(0)
        var at = 44
        override fun start(): Boolean { data = runCatching { f.readBytes() }.getOrElse { return false }; at = 44; return true }
        override fun read(buf: ByteArray): Int {
            Thread.sleep(buf.size * 1000L / (RATE * 2))
            if (at >= data.size) { buf.fill(0); return buf.size }
            val n = minOf(buf.size, data.size - at)
            System.arraycopy(data, at, buf, 0, n); at += n
            return n
        }
        override fun stop() {}
    }

    /** A connected Bluetooth headset's microphone, if there is one. */
    @SuppressLint("MissingPermission")
    private fun headsetMic(): MicSource? {
        val dev = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ?: return null
        if (!audio.setCommunicationDevice(dev)) return null
        sco = true
        return object : MicSource {
            var rec: AudioRecord? = null
            override fun start(): Boolean {
                val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 4096)
                val r = runCatching {
                    AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, size)
                }.getOrNull() ?: return false
                if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
                r.preferredDevice = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                r.startRecording()
                rec = r
                return true
            }
            override fun read(buf: ByteArray) = rec?.read(buf, 0, buf.size) ?: -1
            override fun stop() { rec?.let { runCatching { it.stop() }; it.release() }; rec = null }
        }
    }

    companion object {
        private const val TAG = "Pillion.Voice"
        private val TIMERS = Any()
        const val RATE = 16_000
        const val LISTEN_MS = 6_000L
    }
}

/** Turns what was heard into YES / NO / AGAIN; anything unclear is null. */
object Words {
    private val YES = setOf("yes", "yeah", "yep", "yup", "yea", "ya", "sure", "ok", "okay", "correct", "affirmative", "send")
    private val NO = setOf("no", "nope", "nah", "skip", "cancel", "don't", "dont", "negative", "stop", "not")
    private val AGAIN = setOf("again", "repeat", "pardon", "what")
    val BIAS = listOf("yes", "no", "yeah", "nope", "yep", "skip", "again", "repeat")

    /** One phrase: a clear yes, no or again, or null if it's none or a mix. */
    fun match(text: String): Heard? {
        val words = text.lowercase().replace(Regex("[^a-z' ]"), " ").split(' ').filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 6) return null
        val y = words.any { it in YES }
        val n = words.any { it in NO }
        val a = words.any { it in AGAIN }
        return when {
            y && !n && !a -> Heard.YES
            n && !y && !a -> Heard.NO
            a && !y && !n -> Heard.AGAIN
            else -> null
        }
    }

    /** The recognizer's best guess that's clear (its guesses come best first). */
    fun best(guesses: List<String>): Heard? = guesses.firstOrNull()?.let(::match)
}
