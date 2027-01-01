package ca.pillion.ride

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.pillion.App
import ca.pillion.R
import ca.pillion.SettingsActivity
import ca.pillion.buddies.Buddies
import ca.pillion.buddies.dot
import ca.pillion.buddies.stopDots
import androidx.lifecycle.lifecycleScope
import ca.pillion.data.BuddyGroup
import ca.pillion.data.BuddyMsg
import ca.pillion.data.HaButton
import ca.pillion.data.QuickMsg
import ca.pillion.messages.Conversation
import ca.pillion.messages.Phase
import ca.pillion.messages.Speech
import ca.pillion.messages.Step
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the app opens on, and the phone's riding screen: the same YES / NO questions as Android Auto, for
 * riders with the phone mounted on the bars and earbuds in. Huge buttons, one
 * question at a time, and Pillion says everything out loud.
 *
 * Opening it just shows the messages. "Start" turns road mode on: then it
 * stays on, shows over the lock screen, and comes up by itself when a message
 * arrives (see [ca.pillion.Notifier.popUp]). "Stop" ends that. Settings are
 * behind the gear.
 */
class RideActivity : ComponentActivity() {
    private val app get() = application as App

    /** Bumps when the app is opened again: back to Messages. */
    private var opened by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (stopAsked(intent)) return
        roadMode(app.phoneRide.value)
        lifecycleScope.launch { app.phoneRide.collect { roadMode(it) } }
        // Not set up yet: there can't be any messages, so start with the settings.
        if (savedInstanceState == null && !app.phoneRide.value &&
            (app.settings.serverUrl.isBlank() || app.settings.token.isBlank())) openSettings()
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFF5A524), background = Color.Black, surface = Color.Black)) {
                Surface(Modifier.fillMaxSize(), color = Color.Black) { RideScreen() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!stopAsked(intent)) opened++
    }

    /** Only on the road: stay on, and show over the lock screen. */
    private fun roadMode(on: Boolean) {
        setShowWhenLocked(on)
        setTurnScreenOn(on)
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

    /** "Stop riding" from the notification. */
    private fun stopAsked(i: Intent?): Boolean {
        if (i?.getBooleanExtra(EXTRA_STOP, false) != true) return false
        app.setPhoneRide(false)
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        app.rideScreenShowing = true
        app.notifier.clearPopUp()
        app.inbox.expire()
    }

    override fun onPause() {
        app.rideScreenShowing = false
        super.onPause()
    }

    // ---- screen ------------------------------------------------------------------

    private enum class Tab(val label: String, val icon: Int) {
        MESSAGES("Messages", R.drawable.ic_chat), HOME("Home", R.drawable.ic_garage), APPS("Apps", R.drawable.ic_apps),
        GROUP("Group", R.drawable.ic_group)
    }

    @Composable
    private fun RideScreen() {
        var tab by rememberSaveable { mutableStateOf(Tab.MESSAGES) }
        val items by app.inbox.items.collectAsState()
        LaunchedEffect(opened) { if (opened > 0) tab = Tab.MESSAGES }
        // A new message: back to Messages, wherever the rider was.
        LaunchedEffect(items.firstOrNull()?.id, items.firstOrNull()?.stepSeq) {
            if (items.isNotEmpty() && items.first().step == Step.ANNOUNCE) tab = Tab.MESSAGES
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TopBar()
            Alerts()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    Tab.MESSAGES -> MessagesTab { tab = Tab.HOME }
                    Tab.HOME -> HomeTab()
                    Tab.APPS -> AppsTab()
                    Tab.GROUP -> GroupTab()
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Tab.entries.forEach { t ->
                    // Icon above the word, so "Messages" fits a third of a narrow phone.
                    BigButton(t.label, t.icon, if (t == tab) Color(0xFF475569) else Color(0xFF1E293B),
                        Modifier.weight(1f).heightIn(min = 72.dp), fontSize = 18.sp, iconSize = 28.dp) { tab = t }
                }
            }
        }
    }

    @Composable
    private fun TopBar() {
        val car by app.carConnected.collectAsState()
        val riding by app.phoneRide.collectAsState()
        val speaking by app.ride.speaking.collectAsState()
        val listening by app.ride.listening.collectAsState()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Pillion", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF5A524))
                Text(when {
                    speaking -> "Speaking…"
                    listening -> "Listening… say yes or no"
                    riding && car -> "Road mode · Android Auto connected"
                    riding -> "Road mode"
                    car -> "Android Auto connected"
                    else -> "Road mode is off"
                }, fontSize = 15.sp, color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF1E293B)).tapOnce { openSettings() },
                contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_settings), "Settings", Modifier.size(26.dp), tint = Color.White)
            }
            BigButton(if (riding) "Stop" else "Start", if (riding) R.drawable.ic_close else R.drawable.ic_play,
                if (riding) Color(0xFF1E293B) else Color(Look.GREEN), Modifier.heightIn(min = 52.dp).width(120.dp),
                fontSize = 18.sp, iconSize = 22.dp, horizontal = true) {
                app.setPhoneRide(!riding)
            }
        }
    }

    // ---- messages ------------------------------------------------------------------

    @Composable
    private fun MessagesTab(showHome: () -> Unit) {
        val items by app.inbox.items.collectAsState()
        val card by app.ride.card.collectAsState()
        // The conversation being answered, else the newest one waiting.
        val c = items.firstOrNull { it.id == card.conv } ?: items.firstOrNull()
        if (c == null) Idle(card, showHome) else Question(c, items.size - 1)
    }

    @Composable
    private fun Question(c: Conversation, others: Int) {
        val waiting = c.step == Step.WAIT && c.phase != Phase.FAILED
        val detail = app.ride.detail(c).takeIf { it != "${c.from} · ${c.app}" } ?: ""
        // The car heading carries the reply's label (its tiles can't show the text);
        // here the whole reply is right under it, so just ask.
        val question = if (c.step == Step.OFFER && detail.isNotBlank()) "Send reply ${c.pick + 1}${if (c.isGroup) " to the group" else ""}?"
                       else Speech.screen(c)
        Answer(
            from = "${c.from} · ${c.app}" + if (others > 0) "   ·   $others more waiting" else "",
            question = question, detail = detail,
            yesLabel = if (waiting) "Wait" else "YES", yesColour = if (waiting) Color(Look.SLATE) else Color(Look.GREEN),
            yesIcon = if (waiting) R.drawable.ic_repeat else R.drawable.ic_check,
            onYes = { if (!waiting) app.ride.choose(c.id, c.stepSeq, true) },
            onNo = { app.ride.choose(c.id, c.stepSeq, false) },
            onAgain = { app.ride.replay(c.id) },
            extra = if (c.step == Step.INTRO && c.isLong) ("Read all" to { app.ride.readAll(c.id) }) else null,
        )
    }

    /**
     * One question and its big buttons. Portrait: the question on top, YES and
     * NO stacked under it, "Say it again" at the bottom. Landscape: the question
     * on the left, the buttons on the right. Everything is sized by weight, so
     * any screen gets the whole height without scrolling or clipping.
     */
    @Composable
    private fun Answer(
        from: String, question: String, detail: String,
        yesLabel: String = "YES", yesColour: Color = Color(Look.GREEN), yesIcon: Int = R.drawable.ic_check,
        noLabel: String = "NO", onYes: () -> Unit, onNo: () -> Unit, onAgain: (() -> Unit)?,
        extra: Pair<String, () -> Unit>? = null,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth > maxHeight
            val promptMax = maxHeight * 0.36f
            val buttons: @Composable ColumnScope.() -> Unit = {
                BigButton(yesLabel, yesIcon, yesColour, Modifier.weight(1f).fillMaxWidth(), horizontal = true, onClick = onYes)
                BigButton(noLabel, R.drawable.ic_close, Color(Look.RED), Modifier.weight(1f).fillMaxWidth(), horizontal = true, onClick = onNo)
                Row(Modifier.weight(0.55f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (onAgain != null) BigButton("Say it again", R.drawable.ic_volume, Color(Look.BLUE),
                        Modifier.weight(1f).fillMaxHeight(), fontSize = 22.sp, iconSize = 30.dp, horizontal = true, onClick = onAgain)
                    if (extra != null) BigButton(extra.first, R.drawable.ic_volume, Color(Look.SLATE),
                        Modifier.weight(1f).fillMaxHeight(), fontSize = 22.sp, iconSize = 30.dp, horizontal = true, onClick = extra.second)
                }
            }
            if (wide) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Prompt(from, question, detail, Modifier.weight(1f).fillMaxHeight(), lines = 8)
                Column(Modifier.weight(1.1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp), content = buttons)
            } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // The question gets up to a third of the height; the buttons the rest.
                Prompt(from, question, detail, Modifier.fillMaxWidth().heightIn(max = promptMax), lines = 3)
                Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp), content = buttons)
            }
        }
    }

    @Composable
    private fun Prompt(from: String, question: String, detail: String, modifier: Modifier, lines: Int) {
        Column(modifier.clip(RoundedCornerShape(16.dp)).background(Color(0xFF111827)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(from, fontSize = 16.sp, color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(question, fontSize = 28.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, color = Color.White,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, fontSize = 20.sp, lineHeight = 25.sp, color = Color(0xFFD1D5DB),
                maxLines = lines, overflow = TextOverflow.Ellipsis)
        }
    }

    /** Nothing waiting: the last result, then the Home buttons (no need to switch tabs). */
    @Composable
    private fun Idle(card: Card, showHome: () -> Unit) {
        val car by app.carConnected.collectAsState()
        val riding by app.phoneRide.collectAsState()
        val reading = car || riding || app.settings.alwaysOn
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF111827)).padding(14.dp)) {
                val done = card.id == "done"
                Text(if (done) card.title else "No messages waiting", fontSize = 26.sp, fontWeight = FontWeight.Bold,
                    color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(when {
                    done -> card.subtitle
                    reading -> "New ones are read out as they arrive"
                    else -> "Tap Start to have new ones read out. Android Auto starts by itself."
                }, fontSize = 18.sp,
                    color = Color.Gray, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { HomeTab() }
        }
    }

    // ---- home --------------------------------------------------------------------------

    @Composable
    private fun HomeTab() {
        val buttons by app.ride.buttons.collectAsState()
        val error by app.ride.buttonsError.collectAsState()
        val card by app.ride.card.collectAsState()
        val scope = rememberCoroutineScope()
        var asking by remember { mutableStateOf<HaButton?>(null) }
        // Keep the states fresh while this is on screen.
        LaunchedEffect(Unit) { while (true) { app.ride.loadButtons(); delay(10_000) } }

        val b = asking
        val a = b?.action
        if (b != null && a != null) {
            // "Open the garage?" as one big question, like a message.
            LaunchedEffect(b.id) { app.speaker.say("${a.label} ${b.label}?") }
            Answer(from = "Home", question = "${a.label} ${b.label}?", detail = "It's ${b.state} now",
                yesLabel = "YES, ${a.label.lowercase()}",
                onYes = { asking = null; scope.launch { app.ride.pressIf(b.id, a.service) } },
                onNo = { asking = null; app.ride.leave(b.id) }, onAgain = null)
            return
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // The last thing pressed, and what Home Assistant says now.
            if (card.id.startsWith("ha")) Text("${card.title}: ${card.subtitle}", fontSize = 18.sp, color = Color(0xFFF5A524),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                buttons.isEmpty() && error != null -> Message("Can't reach Home Assistant", error ?: "")
                buttons.isEmpty() -> Message("No buttons", "Add Home Assistant buttons on your settings page")
                else -> LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(buttons, key = { it.id }) { btn ->
                        Tile(btn.label, btn.state.replaceFirstChar { it.uppercase() }, Look.iconFor(btn), Color(Look.colourFor(btn))) {
                            if (btn.confirm && btn.action != null) asking = btn
                            else scope.launch { app.ride.tapButton(btn.id) }
                        }
                    }
                }
            }
        }
    }

    // ---- buddy groups -------------------------------------------------------------------

    /** Buddies' quick messages from the last few minutes, above everything: tap
     *  to hear again, Map for their position, OK to clear. */
    @Composable
    private fun Alerts() {
        val alerts by app.buddies.alerts.collectAsState()
        alerts.take(2).forEach { m ->
            val where = Buddies.where(m, app.location.fix())
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(16.dp))
                .background(Color(if (m.sos) Look.RED else 0xFFB45309.toInt()))
                .tapOnce { app.ride.buddyAgain(m.id) }.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(if (m.sos) R.drawable.ic_warning else R.drawable.ic_group), null, Modifier.size(30.dp), tint = Color.White)
                Column(Modifier.weight(1f)) {
                    Text("${m.from}: ${m.text}", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(m.group, where, ago(m.ts)).joinToString(" · "), fontSize = 15.sp,
                        color = Color(0xFFFDE68A), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (m.lat != null && m.lon != null) BigButton("Map", R.drawable.ic_group, Color(0x33000000),
                    Modifier.heightIn(min = 52.dp).width(96.dp), fontSize = 18.sp, iconSize = 0.dp) { openMap(m) }
                BigButton("OK", R.drawable.ic_check, Color(0x33000000), Modifier.heightIn(min = 52.dp).width(80.dp),
                    fontSize = 18.sp, iconSize = 0.dp) { app.buddies.dismiss(m.id) }
            }
        }
    }

    private fun ago(ts: Long): String {
        val min = ((System.currentTimeMillis() - ts) / 60_000).toInt()
        return if (min < 1) "just now" else "$min min ago"
    }

    private fun openMap(m: BuddyMsg) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW,
                android.net.Uri.parse("geo:${m.lat},${m.lon}?q=${m.lat},${m.lon}(${android.net.Uri.encode(m.from)})")))
        }
    }

    /** The group's quick messages as big tiles. Tap one, then YES to send it;
     *  S.O.S. asks twice. Groups the user shows themselves on have a Map. */
    @Composable
    private fun GroupTab() {
        val groups by app.buddies.groups.collectAsState()
        val card by app.ride.card.collectAsState()
        val scope = rememberCoroutineScope()
        var asking by remember { mutableStateOf<Pair<BuddyGroup, QuickMsg>?>(null) }
        var sure by remember { mutableStateOf(false) }
        var mapFor by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) { app.buddies.refresh() }

        val shownMap = groups.firstOrNull { it.id == mapFor && (it.share || it.route != null) }
        if (shownMap != null) { GroupMapView(shownMap) { mapFor = null }; return }

        val a = asking
        if (a != null) {
            val (g, q) = a
            val question = app.ride.quickQuestion(g, q, sure)
            LaunchedEffect(question) { app.speaker.say(question) }
            Answer(from = g.name, question = question, detail = if (q.sos) q.text else
                    if (q.position) "Your position goes with it" else "",
                yesLabel = if (q.sos && !sure) "YES, S.O.S." else "YES, send",
                yesColour = Color(if (q.sos) Look.RED else Look.GREEN),
                onYes = {
                    if (q.sos && !sure) sure = true
                    else { asking = null; sure = false; scope.launch { app.ride.sendQuick(g.id, q.id) } }
                },
                onNo = { asking = null; sure = false; app.ride.quickNotSent() }, onAgain = null)
            return
        }
        if (groups.isEmpty()) { Message("No buddy groups", "Start or join one in the Pillion app (Buddy groups)"); return }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (card.id.startsWith("quick")) item {
                Text("${card.title}: ${card.subtitle}", fontSize = 18.sp, color = Color(0xFFF5A524),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            groups.forEach { g ->
                item(key = "h" + g.id) {
                    val n = g.members.count { !it.me }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${g.name} · $n ${if (n == 1) "other" else "others"}", Modifier.weight(1f), fontSize = 18.sp,
                            color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // The group's route: straight into Google Maps from here.
                        g.route?.let { r -> BigButton("Route", R.drawable.ic_route, Color(0xFF5B21B6),
                            Modifier.heightIn(min = 56.dp), fontSize = 18.sp, iconSize = 24.dp, horizontal = true) {
                            lifecycleScope.launch {
                                val full = app.buddies.loadRoute(g.id) ?: r
                                if (!ca.pillion.buddies.RouteOpen.googleMaps(this@RideActivity, full, app.buddies.nextStop(g.id)))
                                    android.widget.Toast.makeText(this@RideActivity, "Google Maps isn't installed", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        } }
                        if (g.share || g.route != null) BigButton("Map", R.drawable.ic_group, Color(0xFF1E293B),
                            Modifier.heightIn(min = 56.dp), fontSize = 18.sp, iconSize = 24.dp, horizontal = true) { mapFor = g.id }
                    }
                }
                // Two big tiles a row; S.O.S. in red.
                g.messages.chunked(2).forEachIndexed { i, row ->
                    item(key = "${g.id}:$i") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            row.forEach { q ->
                                Column(Modifier.weight(1f).heightIn(min = 96.dp).clip(RoundedCornerShape(18.dp))
                                    .background(Color(if (q.sos) Look.RED else Look.BLUE))
                                    .tapOnce { asking = g to q }.padding(12.dp),
                                    verticalArrangement = Arrangement.Center) {
                                    Text(q.text, fontSize = 22.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold,
                                        color = Color.White, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    if (q.position) Text("+ your position", fontSize = 14.sp, color = Color(0xFFDBEAFE))
                                }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    /** A group's map on the road screen: everyone showing theirs, then how far each is. */
    @Composable
    private fun GroupMapView(g: BuddyGroup, back: () -> Unit) {
        val maps by app.buddies.maps.collectAsState()
        val routes by app.buddies.routes.collectAsState()
        val fix = app.location.fix()
        val buddies = maps[g.id]?.buddies.orEmpty()
        val mine = maps[g.id]?.me
        val route = routes[g.id]
        LaunchedEffect(g.id) { app.buddies.loadMap(g.id); app.buddies.loadRoute(g.id) }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton("Back to ${g.name}", R.drawable.ic_close, Color(0xFF1E293B), Modifier.fillMaxWidth().heightIn(min = 64.dp),
                fontSize = 20.sp, iconSize = 28.dp, horizontal = true, onClick = back)
            ca.pillion.buddies.BuddyMap(route?.stopDots().orEmpty() +
                listOfNotNull(fix?.let { ca.pillion.buddies.MapDot(it.lat, it.lon, "You", me = true) }) +
                buddies.map { it.dot() }, Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(18.dp)),
                line = route?.line.orEmpty())
            mine?.next_stop?.let { Text("Next stop: ${it.name}", fontSize = 20.sp, color = Color(0xFFC4B5FD), maxLines = 1,
                overflow = TextOverflow.Ellipsis) }
            if (buddies.isEmpty() && g.share) Text("Nobody showing theirs is on the road right now", fontSize = 18.sp, color = Color.Gray)
            buddies.forEach { b ->
                Text("${b.name}: ${Buddies.near(fix, b, mine)}", fontSize = 20.sp, color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    // ---- apps ----------------------------------------------------------------------------

    @Composable
    private fun AppsTab() {
        val rules by app.rules.rules.collectAsState()
        val scope = rememberCoroutineScope()
        if (rules.isEmpty()) { Message("No apps yet", "Connect to your server in the Pillion app"); return }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(rules.sortedByDescending { it.on }, key = { it.key }) { r ->
                val on = r.on
                Row(Modifier.fillMaxWidth().heightIn(min = 84.dp).clip(RoundedCornerShape(16.dp))
                    .background(if (on && r.readNow()) Color(Look.GREEN) else Color(Look.SLATE))
                    .tapOnce { scope.launch { app.ride.toggleApp(r.key) } }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(r.describe(), fontSize = 16.sp, color = Color(0xFFE5E7EB), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Text(if (on) "ON" else "OFF", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
        }
    }

    // ---- pieces ----------------------------------------------------------------------------

    @Composable
    private fun Message(title: String, text: String) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(text, fontSize = 18.sp, color = Color.Gray)
        }
    }

    /** A Home Assistant button: icon, name and state on its state's colour. */
    @Composable
    private fun Tile(label: String, state: String, icon: Int, colour: Color, onClick: () -> Unit) {
        Column(Modifier.fillMaxWidth().aspectRatio(1.1f).clip(RoundedCornerShape(18.dp)).background(colour)
            .tapOnce(onClick).padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(painterResource(icon), null, Modifier.size(48.dp), tint = Color.White)
            Spacer(Modifier.size(6.dp))
            Text(label, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(state, fontSize = 16.sp, color = Color(0xFFE5E7EB), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    /** A big coloured button: icon and one word, centred. */
    @Composable
    private fun BigButton(
        label: String, icon: Int, colour: Color, modifier: Modifier,
        fontSize: TextUnit = 34.sp, iconSize: Dp = 48.dp, horizontal: Boolean = false, onClick: () -> Unit,
    ) {
        // The label shrinks to fit (down to 12 sp) rather than being cut off.
        val text: @Composable (Modifier) -> Unit = { m ->
            BasicText(label, m, style = TextStyle(color = Color.White, fontSize = fontSize, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center), maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = fontSize))
        }
        Box(modifier.clip(RoundedCornerShape(20.dp)).background(colour).tapOnce(onClick).padding(8.dp), contentAlignment = Alignment.Center) {
            if (horizontal) Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(icon), null, Modifier.size(iconSize), tint = Color.White)
                Spacer(Modifier.size(10.dp))
                text(Modifier.weight(1f, fill = false))
            } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(painterResource(icon), null, Modifier.size(iconSize), tint = Color.White)
                Spacer(Modifier.size(4.dp))
                text(Modifier)
            }
        }
    }

    /** A tap with a buzz, ignoring a second tap in quick succession (gloves bounce). */
    @Composable
    private fun Modifier.tapOnce(onClick: () -> Unit): Modifier {
        val haptic = LocalHapticFeedback.current
        return clickable {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTap < DEBOUNCE_MS) return@clickable
            lastTap = now
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onClick()
        }
    }

    private var lastTap = 0L

    companion object {
        const val EXTRA_STOP = "stop"
        private const val DEBOUNCE_MS = 700L
    }
}
