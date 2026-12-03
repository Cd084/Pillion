package ca.pillion

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import kotlinx.coroutines.launch

/** Phone screen: connect to the server, grant permissions, try it out. */
class MainActivity : ComponentActivity() {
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
        var speak by remember { mutableStateOf(s.speak) }
        val car by app.carConnected.collectAsState()
        val inbox by app.inbox.items.collectAsState()
        val rules by app.rules.rules.collectAsState()
        var appsMsg by remember { mutableStateOf("") }
        @Suppress("UNUSED_EXPRESSION") refresh

        Column(
            Modifier.safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Pillion", style = MaterialTheme.typography.headlineMedium)
            Text(if (car) "Android Auto connected" else "Android Auto not connected",
                color = if (car) MaterialTheme.colorScheme.primary else Color.Gray)

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Server", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Address, e.g. http://192.168.1.20:8686") }, singleLine = true)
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
                Text("Permissions", style = MaterialTheme.typography.titleMedium)
                Need("Read message notifications", listenerOn()) {
                    startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(AndroidSettings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                            ComponentName(this@MainActivity, MessageListener::class.java).flattenToString()))
                }
                Need("Show alerts on the car screen", granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    askPermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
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
                Toggle("Read messages and replies aloud", speak) { speak = it; s.speak = it }
                Toggle("Work without Android Auto (for testing)", alwaysOn) { alwaysOn = it; s.alwaysOn = it; app.updateRiding() }
                OutlinedButton({ app.simulate() }) { Text("Try a pretend message") }
            } }

            Card { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Apps", style = MaterialTheme.typography.titleMedium)
                Text("Which apps are read on the road. Hours are set on the server's web page.", color = Color.Gray)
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
