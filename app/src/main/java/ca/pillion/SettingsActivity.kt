package ca.pillion

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import ca.pillion.messages.MessageListener
import ca.pillion.messages.Phase
import ca.pillion.ride.Heard
import ca.pillion.ride.RideActivity
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Settings: connect to the server, grant permissions, try it out. The app itself
 *  opens on the messages ([RideActivity]); this is behind its gear. */
class SettingsActivity : ComponentActivity() {
    private val app get() = application as App
    private var refresh by mutableIntStateOf(0)

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    private val askBackground = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFF5A524), onPrimary = Color.Black)) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun listenerOn() = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    @Composable
    private fun Screen() {
        LifecycleResumeEffect(Unit) { refresh++; onPauseOrDispose {} }
        val scope = rememberCoroutineScope()
        val s = app.settings
        var server by remember { mutableStateOf(s.serverUrl) }
        var token by remember { mutableStateOf(s.token) }
        var cfId by remember { mutableStateOf(s.cfClientId) }
        var cfSecret by remember { mutableStateOf(s.cfClientSecret) }
        var check by remember { mutableStateOf("") }
        var alwaysOn by remember { mutableStateOf(s.alwaysOn) }
        var mode by remember { mutableStateOf(s.speechMode) }
        var voice by remember { mutableStateOf(s.voice) }
        var rate by remember { mutableFloatStateOf(s.speechRate) }
        var carAudio by remember { mutableStateOf(s.carAudio) }
        var voiceOn by remember { mutableStateOf(s.voiceAnswers) }
        var lang by remember { mutableStateOf("") }
        var heard by remember { mutableStateOf("") }
        val listening by app.voice.listening.collectAsState()
        var hidden by remember { mutableStateOf(s.hiddenCalendars) }
        val ttsReady by app.speaker.ready.collectAsState()
        val car by app.carConnected.collectAsState()
        val riding by app.phoneRide.collectAsState()
        val inbox by app.inbox.items.collectAsState()
        val rules by app.rules.rules.collectAsState()
        var appsMsg by remember { mutableStateOf("") }
        @Suppress("UNUSED_EXPRESSION") refresh

        Column(
            Modifier.safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("Pillion settings", style = MaterialTheme.typography.headlineMedium)
                Text("  version ${BuildConfig.VERSION_NAME}${if (BuildConfig.FLAVOR == "github") " (GitHub)" else ""}",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 4.dp))
            }
            Text(if (car) "Android Auto connected" else "Android Auto not connected",
                color = if (car) MaterialTheme.colorScheme.primary else Color.Gray)

            // No Android Auto screen: ride with the phone on the bars instead.
            Button({ app.setPhoneRide(true); startActivity(Intent(this@SettingsActivity, RideActivity::class.java)) },
                Modifier.fillMaxWidth().height(72.dp)) {
                Text(if (riding) "Open the road screen" else "Start road mode", style = MaterialTheme.typography.titleLarge)
            }
            if (riding) OutlinedButton({ app.setPhoneRide(false) }, Modifier.fillMaxWidth()) { Text("Stop road mode") }
            else Text("Big YES / NO buttons on the phone, for when you have no Android Auto screen. With Android Auto, its screen works on its own.",
                color = Color.Gray, style = MaterialTheme.typography.bodySmall)

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Server", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text(if (BuildConfig.HTTPS_ONLY) "Address, e.g. https://pillion.example.com" else "Address, e.g. http://192.168.1.20:8686") }, singleLine = true)
                OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Phone key (from the server's web page)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Text("Cloudflare Access service token (if the address goes through Cloudflare)", color = Color.Gray)
                OutlinedTextField(cfId, { cfId = it }, Modifier.fillMaxWidth(), label = { Text("Client ID") }, singleLine = true)
                OutlinedTextField(cfSecret, { cfSecret = it }, Modifier.fillMaxWidth(), label = { Text("Client secret") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button({
                        s.serverUrl = server; s.token = token; s.cfClientId = cfId; s.cfClientSecret = cfSecret
                        check = "Checking…"
                        scope.launch {
                            check = try {
                                val who = Regex("\"profile\":\"([^\"]*)\"").find(app.server.hello())?.groupValues?.get(1)
                                app.server.warm(); "Connected as ${who ?: "?"}"
                            } catch (e: Exception) { "Failed: ${e.message}" }
                        }
                    }) { Text("Save & test") }
                    Spacer(Modifier.padding(8.dp))
                    Text(check)
                }
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val groups by app.buddies.groups.collectAsState()
                Text("Buddy groups", style = MaterialTheme.typography.titleMedium)
                Text(if (groups.isEmpty()) "Quick messages (\"Stopping for fuel\", \"S.O.S.\") with people you're travelling with."
                     else groups.joinToString(" · ") { it.name }, color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                Button({ startActivity(Intent(this@SettingsActivity, ca.pillion.buddies.GroupsActivity::class.java)) }) {
                    Text(if (groups.isEmpty()) "Start or join a group" else "Buddy groups (${groups.size})")
                }
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("My settings", style = MaterialTheme.typography.titleMedium)
                Text("People, apps, calendars, Home Assistant and AI are set up on your settings page.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                var linkMsg by remember { mutableStateOf("") }
                Button({
                    linkMsg = "Opening…"
                    scope.launch {
                        linkMsg = try {
                            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(app.server.loginLink()))); ""
                        } catch (e: Exception) { "Couldn't open: ${e.message}" }
                    }
                }) { Text("Open my settings") }
                if (linkMsg.isNotEmpty()) Text(linkMsg, color = Color.Gray)
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Permissions", style = MaterialTheme.typography.titleMedium)
                Need("Read message notifications", listenerOn()) {
                    startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(AndroidSettings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                            ComponentName(this@SettingsActivity, MessageListener::class.java).flattenToString()))
                }
                Need("Notifications", granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    askPermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                }
                Need("Bring the road screen up over other apps (maps)", AndroidSettings.canDrawOverlays(this@SettingsActivity)) {
                    startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")))
                }
                // Android 14+: bringing the riding screen up on a locked phone needs this.
                if (Build.VERSION.SDK_INT >= 34) {
                    Need("Bring the road screen up on a locked phone",
                        getSystemService(NotificationManager::class.java).canUseFullScreenIntent()) {
                        startActivity(Intent(AndroidSettings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            android.net.Uri.parse("package:$packageName")))
                    }
                }
                Need("Calendars (so replies know what you have on)", granted(Manifest.permission.READ_CALENDAR)) {
                    askPermissions.launch(arrayOf(Manifest.permission.READ_CALENDAR))
                }
                Need("Location (for arrival times)", granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    askPermissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
                if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    Need("Location while the screen is off (\"Allow all the time\")", granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                        askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    }
                }
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Options", style = MaterialTheme.typography.titleMedium)
                Text("When a message arrives", color = Color.Gray)
                listOf(
                    "announce" to "Say who it's from and ask if I want to hear it",
                    "all" to "Read the message straight away",
                    "off" to "Say nothing",
                ).forEach { (k, label) ->
                    Row(Modifier.fillMaxWidth().clickable { mode = k; s.speechMode = k }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(mode == k, { mode = k; s.speechMode = k })
                        Text(label)
                    }
                }
                var wait by remember { mutableIntStateOf(s.waitMinutes) }
                var waitOpen by remember { mutableStateOf(false) }
                Text("A message I don't answer counts as read after", color = Color.Gray)
                Box {
                    OutlinedButton({ waitOpen = true }, Modifier.fillMaxWidth()) { Text(waitLabel(wait)) }
                    DropdownMenu(waitOpen, { waitOpen = false }) {
                        listOf(5, 15, 30, 60, 120, 0).forEach { m ->
                            DropdownMenuItem({ Text(waitLabel(m)) }, { wait = m; s.waitMinutes = m; app.inbox.expire(); waitOpen = false })
                        }
                    }
                }
                Text("Only in Pillion: the messaging app still shows it as unread. Messages you read, answer or clear outside Pillion leave its list within seconds.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                Toggle("Work without Android Auto (for testing)", alwaysOn) { alwaysOn = it; s.alwaysOn = it; app.updateRiding() }
                OutlinedButton({ app.simulate() }) { Text("Try a pretend message") }
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Apps", style = MaterialTheme.typography.titleMedium)
                Text("Which apps are read on the road. Hours are set on your settings page.", color = Color.Gray)
                rules.forEach { r ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.name)
                            Text(r.describe(), color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(r.on, { on ->
                            scope.launch {
                                appsMsg = try { app.server.setApp(r.key, on); "" } catch (e: Exception) { "Not changed: ${e.message}" }
                            }
                        })
                    }
                }
                if (appsMsg.isNotEmpty()) Text(appsMsg, color = Color(0xFFFF6B6B))
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Voice", style = MaterialTheme.typography.titleMedium)
                val voices = remember(ttsReady) { app.speaker.voices() }
                var open by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton({ open = true }, Modifier.fillMaxWidth()) {
                        Text(voices.firstOrNull { it.name == voice }?.let(Speaker::label) ?: "Phone's default voice")
                    }
                    DropdownMenu(open, { open = false }) {
                        DropdownMenuItem({ Text("Phone's default voice") }, { voice = ""; s.voice = ""; app.speaker.applyVoice(); open = false })
                        voices.forEach { v ->
                            DropdownMenuItem({ Text(Speaker.label(v)) }, {
                                voice = v.name; s.voice = v.name; app.speaker.applyVoice(); open = false
                                app.speaker.say("New WhatsApp message from Alex.")
                            })
                        }
                    }
                }
                Text("Speed: ${"%.1f".format(rate)}×", color = Color.Gray)
                Slider(rate, { rate = (it * 10).roundToInt() / 10f }, valueRange = 0.6f..1.8f,
                    onValueChangeFinished = { s.speechRate = rate; app.speaker.applyVoice() })
                OutlinedButton({ app.speaker.say("New long WhatsApp message from Alex. Summary: dinner moved to our place, can you grab ice on the way home?") }) {
                    Text("Test voice")
                }
                Text("Car audio", color = Color.Gray)
                listOf(
                    "guidance" to "Like a navigation voice (most cars)",
                    "media" to "Like music (try this if the car stays silent)",
                ).forEach { (k, label) ->
                    Row(Modifier.fillMaxWidth().clickable { carAudio = k; s.carAudio = k }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(carAudio == k, { carAudio = k; s.carAudio = k })
                        Text(label)
                    }
                }
                Text("More voices: install another text-to-speech engine or voice pack in Android settings, then pick it here.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Voice answers", style = MaterialTheme.typography.titleMedium)
                Toggle("Answer by saying yes or no", voiceOn) { on ->
                    voiceOn = on; s.voiceAnswers = on
                    if (on && !granted(Manifest.permission.RECORD_AUDIO)) askPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                }
                Text("After each question, Pillion listens for a few seconds: \"yes\" (yeah, yep), \"no\" (nope, skip) or " +
                    "\"again\". The buttons still work. Speech is recognised on the phone and never saved or sent. In the car it " +
                    "uses the car's microphone (Google Play version); on the phone, a Bluetooth headset or helmet intercom if " +
                    "one is connected, otherwise the phone's microphone.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                if (voiceOn) {
                    LaunchedEffect(refresh) { app.voice.checkLanguage { lang = it } }
                    if (!granted(Manifest.permission.RECORD_AUDIO))
                        Need("Microphone", false) { askPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
                    when (lang) {
                        "ready" -> Text("✓ Offline speech recognition ready", color = MaterialTheme.colorScheme.primary)
                        "downloading" -> Text("Offline speech is downloading…", color = Color.Gray)
                        "download" -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Needs the offline speech pack", Modifier.weight(1f), color = Color(0xFFFF6B6B))
                            OutlinedButton({ app.voice.downloadLanguage(); lang = "downloading" }) { Text("Download") }
                        }
                        "none" -> Text("This phone has no offline speech recognition for its language, so voice answers can't work.",
                            color = Color(0xFFFF6B6B))
                    }
                    if (granted(Manifest.permission.RECORD_AUDIO) && lang == "ready") Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton({
                            heard = ""
                            app.voice.listen { h, text ->
                                heard = when (h) {
                                    Heard.YES -> "Heard YES"
                                    Heard.NO -> "Heard NO"
                                    Heard.AGAIN -> "Heard AGAIN (say it again)"
                                    null -> if (text.isBlank()) "Heard nothing" else "Heard \"$text\": not a yes or no"
                                }
                            }
                        }, enabled = !listening) { Text(if (listening) "Listening…" else "Try it") }
                        Spacer(Modifier.width(12.dp))
                        Text(heard)
                    }
                }
            } }

            if (granted(Manifest.permission.READ_CALENDAR)) {
                val cals = remember(refresh) { app.calendar.calendars() }
                if (cals.isNotEmpty()) Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Calendars", style = MaterialTheme.typography.titleMedium)
                    Text("Events from ticked calendars go with each message, so replies can fit what you have on. More calendars (e.g. work Outlook) can be linked on your settings page.",
                        color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                    cals.forEach { c ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(c.id !in hidden, { on ->
                                hidden = if (on) hidden - c.id else hidden + c.id; s.hiddenCalendars = hidden
                            })
                            Column {
                                Text(c.name)
                                if (c.account.isNotBlank() && c.account != c.name) Text(c.account, color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                } }
            }

            if (inbox.isNotEmpty()) Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Waiting", style = MaterialTheme.typography.titleMedium)
                inbox.forEach { c ->
                    Text("${c.sender} · ${c.app}: ${c.latest}")
                    when (c.phase) {
                        Phase.THINKING -> Text("Thinking…", color = Color.Gray)
                        Phase.FAILED -> Text("Failed: ${c.error}", color = Color(0xFFFF6B6B))
                        Phase.READY -> c.options.forEach { o ->
                            Text((if (o.isQuestion) "  ? " else "  → ") + o.text +
                                (if (o.isQuestion) "  [" + o.answers.joinToString(" / ") + "]" else ""),
                                color = Color.LightGray)
                        }
                    }
                    Row { OutlinedButton({ app.inbox.dismiss(c.id) }) { Text("Dismiss") } }
                    Spacer(Modifier.height(4.dp))
                }
            } }
        }
    }

    private fun waitLabel(minutes: Int) = when {
        minutes == 0 -> "No limit"
        minutes < 60 -> "$minutes minutes"
        minutes == 60 -> "1 hour"
        else -> "${minutes / 60} hours"
    }

    @Composable
    private fun Need(label: String, ok: Boolean, fix: () -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text((if (ok) "✓ " else "✗ ") + label, Modifier.weight(1f),
                color = if (ok) MaterialTheme.colorScheme.primary else Color(0xFFFF6B6B))
            if (!ok) OutlinedButton(fix) { Text("Allow") }
        }
    }

    @Composable
    private fun Toggle(label: String, on: Boolean, set: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Switch(on, set)
        }
    }
}
