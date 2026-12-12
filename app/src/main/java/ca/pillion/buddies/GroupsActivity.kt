package ca.pillion.buddies

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.pillion.App
import ca.pillion.data.BuddyGroup
import ca.pillion.data.GroupRoute
import ca.pillion.data.QuickDraft
import ca.pillion.data.Place
import ca.pillion.data.RouteStop
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Buddy groups on the phone: start one (name and quick messages), invite
 * buddies with its 4-digit code or QR code, join one, change, leave or end it.
 * Each group has a map of the buddies on the road who show where they are, and
 * can have a shared route: its creator plans it, everyone opens it in their
 * own maps app.
 * Also opens for pillion://join/1234 links (a group's QR code scanned with the
 * phone's camera).
 */
class GroupsActivity : ComponentActivity() {
    private val app get() = application as App

    /** What's on screen. */
    private sealed interface Page {
        data object List : Page
        /** Making a group ([id] null) or changing one. */
        data class Edit(val id: String?) : Page
        data class Invite(val id: String) : Page
        data class JoinLink(val code: String) : Page
        data class Map(val id: String) : Page
        /** A group's shared route, and planning one (the group's creator). */
        data class Route(val id: String) : Page
        data class PlanRoute(val id: String) : Page
    }

    private var page by mutableStateOf<Page>(Page.List)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds only: the PC test rig drives this screen on a locked phone.
        if (ca.pillion.BuildConfig.DEBUG) { setShowWhenLocked(true); setTurnScreenOn(true) }
        linkCode(intent)?.let { page = Page.JoinLink(it) }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFF5A524), onPrimary = Color.Black)) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        linkCode(intent)?.let { page = Page.JoinLink(it) }
    }

    private fun linkCode(i: Intent?): String? {
        val u = i?.data ?: return null
        if (u.scheme != "pillion" || u.host != "join") return null
        return codeOf(u.toString())
    }

    @Composable
    private fun Screen() {
        val groups by app.buddies.groups.collectAsState()
        var error by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(Unit) { app.buddies.refresh() }
        BackHandler(page != Page.List) { page = Page.List; error = "" }

        /** Run a server call; on failure show why. */
        fun act(block: suspend () -> Unit) {
            if (busy) return
            busy = true; error = ""
            scope.launch {
                try { block() } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    error = e.message ?: "Couldn't reach the server"
                } finally { busy = false }
            }
        }

        // The map takes the whole screen (it can't scroll with the page).
        val shown = page
        if (shown is Page.Map || shown is Page.Route || shown is Page.PlanRoute) {
            val id = when (shown) { is Page.Map -> shown.id; is Page.Route -> shown.id; is Page.PlanRoute -> shown.id; else -> "" }
            val g = groups.firstOrNull { it.id == id }
            if (g == null) { LaunchedEffect(shown) { page = Page.List }; return }
            when (shown) {
                is Page.Map -> MapPage(g, error, ::act)
                is Page.Route -> RoutePage(g, error, ::act)
                else -> PlanRoutePage(g, error, busy, ::act)
            }
            return
        }
        Column(
            Modifier.safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Buddy groups", style = MaterialTheme.typography.headlineMedium)
            if (error.isNotEmpty()) Text(error, color = Color(0xFFFF6B6B))
            when (val p = page) {
                Page.List -> ListPage(groups, ::act)
                is Page.Edit -> EditPage(groups.firstOrNull { it.id == p.id }, ::act)
                is Page.Invite -> groups.firstOrNull { it.id == p.id }?.let { InvitePage(it, ::act) } ?: LaunchedEffect(p) { page = Page.List }
                is Page.Map, is Page.Route, is Page.PlanRoute -> {}
                is Page.JoinLink -> {
                    Text("Join the buddy group with code ${p.code}?", style = MaterialTheme.typography.titleLarge)
                    Text("Everyone in it hears the quick messages you send, and you hear theirs. You can leave whenever you like.",
                        color = Color.Gray)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button({ act { app.buddies.join(p.code); page = Page.List } }) { Text("Join") }
                        OutlinedButton({ page = Page.List }) { Text("Cancel") }
                    }
                }
            }
        }
    }

    @Composable
    private fun ListPage(groups: List<BuddyGroup>, act: (suspend () -> Unit) -> Unit) {
        Text("Quick messages (\"Stopping for fuel\", \"S.O.S.\") for people travelling together. Buddies need to be users on your Pillion server.",
            color = Color.Gray, style = MaterialTheme.typography.bodySmall)
        if (app.settings.serverUrl.isBlank()) {
            Text("Connect to your Pillion server first (on the main screen).", color = Color(0xFFFF6B6B)); return
        }
        Button({ page = Page.Edit(null) }, Modifier.fillMaxWidth().height(56.dp)) { Text("Start a group", fontSize = 18.sp) }
        var code by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(code, { code = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f),
                label = { Text("Join with a code") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            Button({ act { app.buddies.join(code); code = "" } }, enabled = code.length == 4) { Text("Join") }
        }
        OutlinedButton({ scan(act) }, Modifier.fillMaxWidth()) { Text("Scan a QR code") }

        if (groups.isEmpty()) Text("You're not in any buddy groups.", color = Color.Gray)
        groups.forEach { g ->
            Card { Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(g.name, style = MaterialTheme.typography.titleLarge)
                Text(g.members.joinToString(", ") { it.name + if (it.me) " (you)" else "" } +
                    "  ·  ${g.members.size} of ${g.max_members}", color = Color.LightGray)
                Text(endsText(g, android.text.format.DateFormat.is24HourFormat(this@GroupsActivity)), color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                Text("${g.messages.size} quick messages" + if (g.owner) " · you started it" else "",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                g.route?.let { r -> Text("Route: ${r.name ?: "shared route"} · ${Buddies.routeText(r)}", color = Color.LightGray) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ page = Page.Invite(g.id) }) { Text("Invite") }
                    OutlinedButton({ page = Page.Map(g.id) }) { Text("Map") }
                    if (g.route != null || g.owner) OutlinedButton({ page = if (g.route != null) Page.Route(g.id) else Page.PlanRoute(g.id) }) {
                        Text(if (g.route != null) "Route" else "Plan route")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (g.owner) OutlinedButton({ page = Page.Edit(g.id) }) { Text("Change") }
                    else OutlinedButton({ page = Page.Edit(g.id) }) { Text("Messages") }
                }
                Leave(g, act)
            } }
        }
    }

    /** The group's map: show me on it (while on the road), how far away
     *  buddies may be, and where the ones showing theirs are. */
    @Composable
    private fun MapPage(g: BuddyGroup, error: String, act: (suspend () -> Unit) -> Unit) {
        val maps by app.buddies.maps.collectAsState()
        val routes by app.buddies.routes.collectAsState()
        val m = maps[g.id]
        val route = routes[g.id]
        var fix by remember { mutableStateOf(app.location.fix()) }
        LaunchedEffect(g.id) { app.buddies.loadRoute(g.id) }
        LaunchedEffect(g.id, g.share) {
            while (isActive) {
                fix = app.location.fix()
                app.buddies.loadMap(g.id)
                delay(10_000)
            }
        }
        Column(Modifier.safeDrawingPadding().fillMaxSize()) {
            Column(Modifier.padding(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ page = Page.List }) { Text("‹ Back") }
                    Text(g.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                }
                if (error.isNotEmpty()) Text(error, color = Color(0xFFFF6B6B))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Show where I am to the group while I'm on the road", Modifier.weight(1f))
                    Switch(g.share, { on -> act { app.buddies.setMine(g.id, share = on) } })
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Show buddies within")
                    var open by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton({ open = true }) { Text(kmText(g.map_km)) }
                        DropdownMenu(open, { open = false }) {
                            KM.forEach { k ->
                                DropdownMenuItem({ Text(kmText(k)) }, { open = false; act { app.buddies.setMine(g.id, mapKm = k) } })
                            }
                        }
                    }
                }
                val others = g.members.filter { it.sharing && !it.me }.map { it.name }
                Text(when {
                    !g.share -> "Only people who show where they are see the others. Turn it on to see buddies who do."
                    others.isEmpty() -> "Nobody else in the group shows theirs yet."
                    m != null && m.buddies.isEmpty() -> "Showing theirs: ${others.joinToString(", ")}. None of them are on the road" +
                        (if (g.map_km > 0) " within ${g.map_km} km" else "") + " right now."
                    else -> "Showing theirs: ${others.joinToString(", ")}. Buddies show while they're on the road."
                }, color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            }
            val me = fix?.let { MapDot(it.lat, it.lon, "You", me = true) }
            val buddies = if (g.share) m?.buddies.orEmpty() else emptyList()
            BuddyMap(route?.stopDots().orEmpty() + listOfNotNull(me) + buddies.map { it.dot() }, Modifier.weight(1f).fillMaxWidth(),
                line = route?.line.orEmpty())
            if (buddies.isNotEmpty()) Column(Modifier.padding(16.dp, 8.dp)) {
                buddies.forEach { b -> Text("${b.name}: ${Buddies.near(fix, b, m?.me)}") }
            }
            m?.me?.next_stop?.let { n -> Text("Next stop: ${n.name}, ${kmOf(n.metres)} along the route", Modifier.padding(16.dp, 0.dp)) }
            Text("Map © OpenStreetMap contributors, OpenFreeMap", Modifier.padding(16.dp, 4.dp),
                color = Color.Gray, fontSize = 11.sp)
        }
    }

    /** A group's shared route: where it goes, and open it in a maps app. */
    @Composable
    private fun RoutePage(g: BuddyGroup, error: String, act: (suspend () -> Unit) -> Unit) {
        val routes by app.buddies.routes.collectAsState()
        val maps by app.buddies.maps.collectAsState()
        val r = routes[g.id] ?: g.route
        LaunchedEffect(g.id, g.route?.updated) { app.buddies.loadRoute(g.id); app.buddies.loadMap(g.id) }
        var sure by remember { mutableStateOf(false) }
        Column(Modifier.safeDrawingPadding().fillMaxSize()) {
            Column(Modifier.padding(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ page = Page.List }) { Text("‹ Back") }
                    Text(g.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                }
                if (error.isNotEmpty()) Text(error, color = Color(0xFFFF6B6B))
                if (r == null) {
                    Text("This group has no route.", color = Color.Gray)
                    if (g.owner) Button({ page = Page.PlanRoute(g.id) }) { Text("Plan a route") }
                    return@Column
                }
                Text(r.name ?: "Shared route", style = MaterialTheme.typography.titleMedium)
                Text(Buddies.routeText(r) + (if (r.from_gpx == true) " · from a GPX file" else "") + (r.by?.let { " · set by $it" } ?: ""),
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                Buddies.avoidText(r).takeIf { it.isNotEmpty() }?.let { Text(it, color = Color.Gray, style = MaterialTheme.typography.bodySmall) }
                val next = maps[g.id]?.me?.next_stop
                Text(r.stops.mapIndexed { i, s -> "${i + 1}. ${s.name}" }.joinToString("\n"), maxLines = 6,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                next?.let { Text("Next stop: ${it.name}, ${kmOf(it.metres)} along the route", color = MaterialTheme.colorScheme.primary) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ if (!RouteOpen.googleMaps(this@GroupsActivity, r, next)) toast("Google Maps isn't installed") }) {
                        Text(if (next != null) "Google Maps from here" else "Open in Google Maps")
                    }
                    OutlinedButton({ if (!RouteOpen.gpx(this@GroupsActivity, r, g.name)) toast("No app here opens GPX files") }) {
                        Text("Other maps app")
                    }
                }
                if (r.stops.size > 11) Text("Google Maps takes 9 stops at a time: open it again from here later for the rest.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                if (g.owner) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton({ page = Page.PlanRoute(g.id) }) { Text("Change it") }
                    if (!sure) TextButton({ sure = true }) { Text("Remove it") }
                    else {
                        Text("Remove the route?")
                        TextButton({ sure = false; act { app.buddies.clearRoute(g.id); page = Page.List } }) { Text("Yes") }
                        TextButton({ sure = false }) { Text("No") }
                    }
                }
            }
            if (r != null) {
                val fix = app.location.fix()
                BuddyMap(r.stopDots() + listOfNotNull(fix?.let { MapDot(it.lat, it.lon, "You", me = true) }),
                    Modifier.weight(1f).fillMaxWidth(), line = r.line)
                Text("Map © OpenStreetMap contributors, OpenFreeMap · roads by " + if (r.router == "osrm") "OSRM" else "Valhalla (FOSSGIS)",
                    Modifier.padding(16.dp, 4.dp),
                    color = Color.Gray, fontSize = 11.sp)
            }
        }
    }

    /** The group's creator plans its route: search places, add where they are,
     *  or long-press the map; reorder; save (the server finds the roads). */
    @Composable
    private fun PlanRoutePage(g: BuddyGroup, error: String, busy: Boolean, act: (suspend () -> Unit) -> Unit) {
        val routes by app.buddies.routes.collectAsState()
        val stops = remember(g.id) { mutableStateListOf<RouteStop>().apply { addAll((routes[g.id] ?: g.route)?.stops.orEmpty()) } }
        var name by remember(g.id) { mutableStateOf(g.route?.name.orEmpty()) }
        var q by remember { mutableStateOf("") }
        var found by remember { mutableStateOf<List<Place>>(emptyList()) }
        var searching by remember { mutableStateOf(false) }
        var searchError by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()
        val fix = remember { app.location.fix() }
        val avoid = remember(g.id) { mutableStateListOf<String>().apply { addAll((routes[g.id] ?: g.route)?.avoid.orEmpty()) } }
        var ask by remember { mutableStateOf("") }
        var asking by remember { mutableStateOf(false) }
        var made by remember { mutableStateOf<GroupRoute?>(null) }   // the AI's last route
        var askError by remember { mutableStateOf("") }
        // Unchanged stops: show the roads already found; changed: straight lines between stops.
        val saved = routes[g.id]
        val line = when {
            made != null && made!!.stops == stops.toList() -> made!!.line
            saved != null && saved.stops == stops.toList() -> saved.line
            else -> stops.map { listOf(it.lat, it.lon) }
        }
        Column(Modifier.safeDrawingPadding().fillMaxSize()) {
            Column(Modifier.weight(1f).padding(16.dp, 8.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ page = if (g.route != null) Page.Route(g.id) else Page.List }) { Text("‹ Back") }
                    Text("Route for ${g.name}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                }
                if (error.isNotEmpty()) Text(error, color = Color(0xFFFF6B6B))
                OutlinedTextField(name, { name = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("Route name (optional)") }, singleLine = true)
                OutlinedTextField(ask, { ask = it.take(400) }, Modifier.fillMaxWidth(), minLines = 2,
                    label = { Text("Describe a trip for the AI") },
                    placeholder = { Text("e.g. a twisty half-day loop with a coffee stop, no highways") })
                Button({
                    asking = true; askError = ""
                    val start = stops.firstOrNull() ?: app.location.fix()?.let { RouteStop("Where I am", it.lat, it.lon) }
                    scope.launch {
                        try {
                            val r = app.buddies.aiRoute(g.id, ask.trim(), start)
                            val before = made?.name
                            made = r
                            stops.clear(); stops.addAll(r.stops)
                            avoid.clear(); avoid.addAll(r.avoid)
                            if (name.isBlank() || name == before) name = r.name.orEmpty()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            askError = e.message ?: "The AI couldn't make a route"
                        } finally { asking = false }
                    }
                }, enabled = ask.trim().length >= 4 && !asking && !busy) {
                    Text(if (asking) "Making a route… (up to a minute)" else "Make a route")
                }
                Text(if (stops.isEmpty()) "Starts where you are (or at home if there's no position yet)."
                     else "Starts at stop 1, ${stops.first().name}. The AI's route replaces the stops below.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                if (askError.isNotEmpty()) Text(askError, color = Color(0xFFFF6B6B))
                made?.takeIf { it.stops == stops.toList() }?.let { r ->
                    Text(Buddies.routeText(r), style = MaterialTheme.typography.titleSmall)
                    r.summary?.takeIf { it.isNotBlank() }?.let { Text(it) }
                    if (r.missing.isNotEmpty()) Text("Couldn't find: ${r.missing.joinToString(", ")}",
                        color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                    Text("Check the stops, change anything you like, then save it.",
                        color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(q, { q = it }, Modifier.weight(1f), label = { Text("Find a place") }, singleLine = true)
                    Button({
                        searching = true; searchError = ""
                        scope.launch {
                            try { found = app.buddies.places(q) ; if (found.isEmpty()) searchError = "Nothing found" }
                            catch (e: Exception) { if (e is CancellationException) throw e; searchError = e.message ?: "Search failed" }
                            finally { searching = false }
                        }
                    }, enabled = q.trim().length >= 3 && !searching) { Text("Find") }
                }
                if (searchError.isNotEmpty()) Text(searchError, color = Color.Gray)
                found.forEach { p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name)
                            if (p.detail.isNotEmpty()) Text(p.detail, color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton({ stops.add(RouteStop(p.name, p.lat, p.lon)); found = emptyList(); q = "" }) { Text("Add") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ app.location.fix()?.let { stops.add(RouteStop("Stop ${stops.size + 1}", it.lat, it.lon)) } ?: toast("No position yet") }) {
                        Text("Add where I am")
                    }
                }
                Text("Or long-press the map to add a stop there. The first stop is the start, the last is the end.",
                    color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                stops.forEachIndexed { i, s ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}. ${s.name}", Modifier.weight(1f))
                        if (i > 0) TextButton({ stops.add(i - 1, stops.removeAt(i)) }) { Text("↑") }
                        if (i < stops.size - 1) TextButton({ stops.add(i + 1, stops.removeAt(i)) }) { Text("↓") }
                        TextButton({ stops.removeAt(i) }) { Text("✕") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("highways" to "No highways", "tolls" to "No tolls", "ferries" to "No ferries").forEach { (k, label) ->
                        FilterChip(k in avoid, { if (k in avoid) avoid.remove(k) else avoid.add(k) }, { Text(label) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ act { app.buddies.setRoute(g.id, name.trim(), stops.toList(), avoid.toList()); page = Page.Route(g.id) } },
                        enabled = stops.size >= 2 && !busy) { Text(if (busy) "Finding the roads…" else "Save route") }
                    OutlinedButton({ page = if (g.route != null) Page.Route(g.id) else Page.List }) { Text("Cancel") }
                }
            }
            BuddyMap(stops.mapIndexed { i, s -> MapDot(s.lat, s.lon, "${i + 1} ${s.name}", stop = true) } +
                listOfNotNull(fix?.let { MapDot(it.lat, it.lon, "You", me = true) }),
                Modifier.fillMaxWidth().height(280.dp), line = line,
                onLongPress = { lat, lon -> stops.add(RouteStop("Stop ${stops.size + 1}", lat, lon)) },
                fitKey = made)
            Text("Map © OpenStreetMap contributors, OpenFreeMap · places by Nominatim", Modifier.padding(16.dp, 4.dp),
                color = Color.Gray, fontSize = 11.sp)
        }
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_SHORT).show()

    private fun kmOf(m: Double) = if (m < 1000) "${(m / 50).toInt() * 50} m" else if (m < 10_000) "%.1f km".format(m / 1000) else "${(m / 1000).toInt()} km"

    @Composable
    private fun Leave(g: BuddyGroup, act: (suspend () -> Unit) -> Unit) {
        var sure by remember(g.id) { mutableStateOf<String?>(null) }
        val me = g.members.firstOrNull { it.me }?.id ?: return
        when (sure) {
            null -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ sure = "leave" }) { Text("Leave") }
                if (g.owner) TextButton({ sure = "end" }) { Text("End for everyone") }
            }
            else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (sure == "end") "End ${g.name} for everyone?" else "Leave ${g.name}?", Modifier.weight(1f))
                Button({
                    val what = sure
                    act { if (what == "end") app.buddies.end(g.id) else app.buddies.remove(g.id, me) }
                    sure = null
                }) { Text("Yes") }
                OutlinedButton({ sure = null }) { Text("No") }
            }
        }
    }

    private fun scan(act: (suspend () -> Unit) -> Unit) {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { b ->
                val code = codeOf(b.rawValue ?: "")
                if (code != null && (b.rawValue ?: "").startsWith("pillion://join/")) act { app.buddies.join(code) }
                else act { throw Exception("That isn't a Pillion buddy group's QR code") }
            }
            .addOnFailureListener { e -> act { throw Exception("Couldn't scan: ${e.message}") } }
    }

    /** One quick message being edited. */
    private class Draft(text: String, position: Boolean, sos: Boolean, val id: String?) {
        var text by mutableStateOf(text)
        var position by mutableStateOf(position)
        var sos by mutableStateOf(sos)
    }

    @Composable
    private fun EditPage(g: BuddyGroup?, act: (suspend () -> Unit) -> Unit) {
        val mine = g == null || g.owner
        var name by remember(g?.id) { mutableStateOf(g?.name ?: "") }
        var first by remember(g?.id) { mutableStateOf(g?.first_ride?.takeIf { it * 1000 > System.currentTimeMillis() }) }
        val drafts = remember(g?.id) {
            mutableStateListOf<Draft>().apply {
                if (g != null) g.messages.forEach { add(Draft(it.text, it.position, it.sos, it.id)) }
                else DEFAULTS.forEach { add(Draft(it.text, it.position, it.sos, null)) }
            }
        }
        if (!mine) {
            // Members see the messages but only the owner changes them.
            Text(g.name, style = MaterialTheme.typography.titleLarge)
            g.messages.forEach { m ->
                Text(m.text + (if (m.sos) "  · S.O.S." else "") + (if (m.position) "  · + your position" else ""))
            }
            Text("Only ${g.members.firstOrNull { it.owner }?.name ?: "the person who started the group"} can change them.",
                color = Color.Gray)
            OutlinedButton({ page = Page.List }) { Text("Back") }
            return
        }
        Text(if (g == null) "New group" else "Change ${g.name}", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("Name, e.g. Sunday ride") }, singleLine = true)
        Text("Quick messages", style = MaterialTheme.typography.titleMedium)
        Text("Everyone in the group can send these. Tick \"With position\" where buddies should know where you are.",
            color = Color.Gray, style = MaterialTheme.typography.bodySmall)
        drafts.forEachIndexed { i, d ->
            Card { Column(Modifier.padding(10.dp)) {
                OutlinedTextField(d.text, { d.text = it.take(80) }, Modifier.fillMaxWidth(), singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(d.position || d.sos, { d.position = it }, enabled = !d.sos)
                    Text("With position")
                    Spacer(Modifier.size(8.dp))
                    Checkbox(d.sos, { d.sos = it; if (it) d.position = true })
                    Text("S.O.S.")
                    Spacer(Modifier.weight(1f))
                    TextButton({ drafts.removeAt(i) }) { Text("Remove") }
                }
            } }
        }
        if (drafts.size < MAX_MESSAGES) OutlinedButton({ drafts.add(Draft("", false, false, null)) }) { Text("Add a message") }
        Text("First ride (optional)", style = MaterialTheme.typography.titleMedium)
        Text("Making the group ahead of time? It's kept at least until the end of this day, then until 24 hours after the last trip together.",
            color = Color.Gray, style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(first?.let { dateText(it) } ?: "No date", Modifier.weight(1f))
            OutlinedButton({ pickDate(first) { first = it } }) { Text(if (first == null) "Pick a date" else "Change") }
            if (first != null) TextButton({ first = null }) { Text("Clear") }
        }
        if (g != null) {
            Text("People", style = MaterialTheme.typography.titleMedium)
            g.members.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m.name + if (m.me) " (you)" else "", Modifier.weight(1f))
                    if (!m.me) TextButton({ act { app.buddies.remove(g.id, m.id) } }) { Text("Remove") }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button({
                val msgs = drafts.filter { it.text.isNotBlank() }.map { QuickDraft(it.text.trim(), it.position || it.sos, it.sos, it.id) }
                act {
                    if (g == null) page = Page.Invite(app.buddies.create(name.trim(), msgs, first).id)
                    else { app.buddies.update(g.id, name.trim(), msgs, firstRide = first ?: 0L); page = Page.List }
                }
            }, enabled = drafts.any { it.text.isNotBlank() }) { Text(if (g == null) "Create group" else "Save") }
            OutlinedButton({ page = Page.List }) { Text("Cancel") }
        }
    }

    @Composable
    private fun InvitePage(g: BuddyGroup, act: (suspend () -> Unit) -> Unit) {
        Text(g.name, style = MaterialTheme.typography.titleLarge)
        Text("Join code", color = Color.Gray)
        Text(g.code, fontSize = 56.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
            letterSpacing = 12.sp, color = MaterialTheme.colorScheme.primary)
        val qr = remember(g.code) { qrBitmap("pillion://join/${g.code}") }
        Image(qr.asImageBitmap(), "QR code to join ${g.name}",
            Modifier.size(260.dp).clip(RoundedCornerShape(12.dp)).background(Color.White).padding(8.dp))
        Text("Send the code by text, email or anything else: buddies open Pillion, tap Buddy groups, and enter it under Join with a code. " +
            "Or they tap Scan a QR code and point their phone at this screen.", color = Color.Gray)
        Button({ share(g) }, Modifier.fillMaxWidth()) { Text("Share the code…") }
        if (g.owner) OutlinedButton({ act { app.buddies.update(g.id, newCode = true) } }, Modifier.fillMaxWidth()) {
            Text("New code (the old one stops working)")
        }
        Text("${g.members.size} of ${g.max_members} people. ${endsText(g, android.text.format.DateFormat.is24HourFormat(this@GroupsActivity))}", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
        OutlinedButton({ page = Page.List }) { Text("Done") }
    }

    /** A date picker from today to 60 days ahead; gives the end of the picked day (unix seconds). */
    private fun pickDate(current: Long?, picked: (Long) -> Unit) {
        val c = java.util.Calendar.getInstance().apply { if (current != null) timeInMillis = current * 1000 }
        android.app.DatePickerDialog(this, { _, y, m, d ->
            val end = java.util.Calendar.getInstance().apply { set(y, m, d, 23, 59, 59) }
            picked(end.timeInMillis / 1000)
        }, c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH), c.get(java.util.Calendar.DAY_OF_MONTH)).apply {
            datePicker.minDate = System.currentTimeMillis() - 1000
            datePicker.maxDate = System.currentTimeMillis() + 59L * 86_400_000
        }.show()
    }

    private fun share(g: BuddyGroup) {
        val text = "Join my Pillion buddy group \"${g.name}\": in the Pillion app tap Buddy groups, Join with a code, and enter ${g.code}."
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Pillion buddy group ${g.name}")
            .putExtra(Intent.EXTRA_TEXT, text), "Share the join code"))
    }

    companion object {
        /** "Show buddies within" choices, km (0: any distance). */
        val KM = listOf(0, 5, 10, 25, 50, 100, 250)
        fun kmText(km: Int) = if (km == 0) "any distance" else "$km km"

        private const val MAX_MESSAGES = 12

        /** The usual quick messages a new group starts with (the server has the same). */
        val DEFAULTS = listOf(
            QuickDraft("Stopping for fuel"),
            QuickDraft("Need a break"),
            QuickDraft("Object on the road, watch out", position = true),
            QuickDraft("Police ahead", position = true),
            QuickDraft("I've been pulled over by the police", position = true),
            QuickDraft("Running late, go on without me"),
            QuickDraft("S.O.S. I need help", position = true, sos = true),
        )

        /** "pillion://join/1234", "12 34" -> "1234"; null if it isn't 4 digits. */
        fun codeOf(s: String): String? = s.filter(Char::isDigit).takeLast(4).takeIf { it.length == 4 }

        /** "No trip together yet; ends Sun 14:05 unless two of you travel together before then (within 2 km, moving)." */
        fun endsText(g: BuddyGroup, h24: Boolean = true): String {
            val f = SimpleDateFormat(if (h24) "EEE HH:mm" else "EEE h:mm a", Locale.getDefault())
            val trip = g.last_trip?.let { "Last trip together ${f.format(Date(it * 1000))}" } ?: "No trip together yet"
            val first = g.first_ride?.takeIf { g.last_trip == null && it * 1000 > System.currentTimeMillis() }
                ?.let { "First ride ${dateText(it)}. " } ?: ""
            return "$first$trip; ends ${f.format(Date(g.ends * 1000))} unless two of you travel together before then (within 2 km, moving)."
        }

        /** "Sun 13 Dec" */
        fun dateText(ts: Long): String = SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ts * 1000))

        fun qrBitmap(text: String, size: Int = 512): Bitmap {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
            val px = IntArray(size * size) { i -> if (m[i % size, i / size]) 0xFF111418.toInt() else 0xFFFFFFFF.toInt() }
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
        }
    }
}
