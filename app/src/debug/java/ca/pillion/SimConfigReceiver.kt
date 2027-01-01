package ca.pillion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import ca.pillion.data.Settings

/**
 * Debug builds only: lets the PC test rig (sim/) set the server and key over adb
 *   adb shell am broadcast -n ca.pillion.debug/ca.pillion.SimConfigReceiver \
 *       --es server http://10.0.2.2:8699 --es token KEY --ez always_on false
 * Guarded by the DUMP permission, which only adb (shell) and the system hold.
 */
class SimConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val s = Settings(context)
        intent.getStringExtra("server")?.let { s.serverUrl = it }
        intent.getStringExtra("token")?.let { s.token = it }
        intent.getStringExtra("speech_mode")?.let { s.speechMode = it }
        if (intent.hasExtra("always_on")) s.alwaysOn = intent.getBooleanExtra("always_on", false)
        if (intent.hasExtra("wait_minutes")) s.waitMinutes = intent.getIntExtra("wait_minutes", 30)
        if (intent.hasExtra("phone_ride")) (context.applicationContext as App).setPhoneRide(intent.getBooleanExtra("phone_ride", false))
        if (intent.hasExtra("voice_answers")) s.voiceAnswers = intent.getBooleanExtra("voice_answers", false)
        // A 16 kHz mono 16-bit WAV that voice answers hear instead of the microphone ("" = the mic again).
        intent.getStringExtra("voice_file")?.let { f ->
            (context.applicationContext as App).voice.testAudio = f.takeIf { it.isNotBlank() }?.let { java.io.File(context.getExternalFilesDir(null), it) }
        }
        s.cfClientId = intent.getStringExtra("cf_id") ?: s.cfClientId
        s.cfClientSecret = intent.getStringExtra("cf_secret") ?: s.cfClientSecret
        Log.i("Pillion.Sim", "configured: server=${s.serverUrl} always_on=${s.alwaysOn}")
    }
}
