package ca.pillion.car

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import ca.pillion.App
import ca.pillion.ride.RideActivity
import ca.pillion.R
import ca.pillion.messages.Phase
import ca.pillion.messages.Speech
import ca.pillion.messages.Step
import ca.pillion.ride.Look
import ca.pillion.ride.Look.BLUE
import ca.pillion.ride.Look.GREEN
import ca.pillion.ride.Look.RED
import ca.pillion.ride.Look.SLATE
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * Pillion's car screens as a media app.
 *
 * Android Auto hides sideloaded Car App Library apps but still shows
 * sideloaded media apps, so the car side is a media library:
 *
 *  - **Messages**: the newest message as one YES / NO question at a time, in
 *    big tiles: YES, NO and Say it again, with the question as the heading
 *    ("Listen to it?" → "Hear the replies?" → "Send reply 1?" → …). Others
 *    waiting are tiles below.
 *  - **Home**: Home Assistant buttons as big picture tiles, coloured by state.
 *  - **Apps**: switch messaging apps on and off.
 *
 * Every action tile is a folder (see "taps"): opening it does the action and
 * shows the next page, so Android Auto never switches to its now-playing
 * screen. The player always looks idle for the same reason (CardPlayer).
 *
 * What happens is all in [ca.pillion.ride.Ride], shared with the phone's
 * riding screen; this class only turns it into Android Auto's lists.
 */
@OptIn(UnstableApi::class)
class PillionMediaService : MediaLibraryService() {
    private val app get() = application as App
    private val ride get() = app.ride
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var player: CardPlayer
    private lateinit var session: MediaLibrarySession

    override fun onCreate() {
        super.onCreate()
        player = CardPlayer(app)
        session = MediaLibrarySession.Builder(this, player, Callback())
            .setSessionActivity(PendingIntent.getActivity(this, 0, Intent(this, RideActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()

        // Lists in the car follow the inbox, the buttons and the app switches.
        scope.launch {
            app.inbox.items.collect { list ->
                changed(MESSAGES, list.size + 3)
                list.forEach { c -> session.notifyChildrenChanged(CONV + c.id, 4, null) }
            }
        }
        scope.launch {
            ride.buttons.collect { list ->
                changed(HOME, list.size)
                list.forEach { b -> session.notifyChildrenChanged(HA_ASK + b.id, 2, null) }
            }
        }
        scope.launch { ride.guardEnded.collect { ride.buttons.value.forEach { b -> session.notifyChildrenChanged(HA_ASK + b.id, 2, null) } } }
        scope.launch { app.rules.rules.collect { r -> changed(APPS, r.size); r.forEach { session.notifyChildrenChanged(APP_ASK + it.key, 2, null) } } }
        scope.launch { app.buddies.groups.collect { g -> changed(GROUP, g.sumOf { it.messages.size } + 6) } }
        scope.launch {
            app.buddies.alerts.collect { a ->
                changed(MESSAGES, app.inbox.items.value.size + a.size + 3)
                changed(GROUP, app.buddies.groups.value.sumOf { it.messages.size } + a.size)
            }
        }
        scope.launch {
            app.buddies.maps.collect { m ->
                changed(GROUP, app.buddies.groups.value.sumOf { it.messages.size } + m.size)
                m.forEach { (gid, map) -> session.notifyChildrenChanged(WHERE + gid, map.buddies.size + 1, null) }
            }
        }
        // "Sent to Sunday Ride" shows in the Group tab's heading.
        scope.launch { ride.card.collect { c -> if (c.id.startsWith("quick")) changed(GROUP, 20) } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = session

    override fun onDestroy() {
        scope.cancel()
        session.release()
        player.release()
        super.onDestroy()
    }

    // ---- browse tree -------------------------------------------------------

    private fun children(parentId: String): List<MediaItem> {
        val parts = parentId.split(":")
        val buttons = ride.buttons.value
        return when {
            parentId == ROOT -> listOf(
                // Tab icons are drawn as silhouettes: plain white symbols, no square.
                folder(MESSAGES, "Messages", icon = tile(R.drawable.ic_chat, Color.TRANSPARENT), childStyle = GRID),
                folder(HOME, "Home", icon = tile(R.drawable.ic_garage, Color.TRANSPARENT), childStyle = GRID),
                folder(APPS, "Apps", icon = tile(R.drawable.ic_apps, Color.TRANSPARENT)),
                folder(GROUP, "Group", icon = tile(R.drawable.ic_group, Color.TRANSPARENT), childStyle = GRID),
            )
            parentId == MESSAGES -> messages()
            parentId.startsWith(CONV) -> conversation(parentId.removePrefix(CONV))
            parentId == HOME -> homeTiles(null)
                .ifEmpty { listOf(playable(NOTHING, "No buttons", "Add Home Assistant buttons on your settings page")) }
            parentId.startsWith(HA_ASK) -> {
                val b = buttons.firstOrNull { it.id == parts[1] }
                val a = b?.action
                when {
                    b == null || a == null -> listOf(playable(NOTHING, "Nothing to do", b?.state ?: ""))
                    // Just pressed: don't offer the opposite (YES, close) on the
                    // same spot the rider just tapped YES, open.
                    ride.recentlyPressed(b.id) -> listOf(tap(HA + b.id, b.label, tile(Look.iconFor(b), Look.colourFor(b)),
                        sub = b.state.replaceFirstChar { it.uppercase() }))
                    else -> listOf(
                        tap("$HA_YES${b.id}:${a.service}", "YES, ${a.label.lowercase()}", tile(R.drawable.ic_check, GREEN), sub = b.label),
                        tap(HA_NO + b.id, "NO", tile(R.drawable.ic_close, RED), sub = "Leave it ${b.state}"),
                    )
                }
            }
            // Each app opens a YES / NO page rather than switching on the spot:
            // Android Auto may load the pages behind list rows without a tap
            // (on connecting it once switched every app), and loading the
            // question page changes nothing.
            parentId == APPS -> app.rules.rules.value.sortedByDescending { it.on }.map { r ->
                folder(APP_ASK + r.key, "${r.name}: ${if (r.on) "on" else "off"}",
                    "${r.describe()} · tap to turn ${if (r.on) "off" else "on"}",
                    tile(R.drawable.ic_chat, if (r.on && r.readNow()) GREEN else SLATE), childStyle = GRID)
            }
            parentId.startsWith(APP_ASK) -> {
                val r = app.rules.rules.value.firstOrNull { it.key == parentId.removePrefix(APP_ASK) }
                if (r == null) listOf(stale()) else {
                    val turn = if (r.on) "off" else "on"
                    val group = "Turn ${r.name} $turn?"
                    listOf(
                        tap(APP + r.key, "YES, turn $turn", tile(R.drawable.ic_check, GREEN), group),
                        tap(APP_KEEP + r.key, "NO", tile(R.drawable.ic_close, RED), group,
                            sub = "Leave it ${if (r.on) "on" else "off"}"),
                    )
                }
            }
            parentId == GROUP -> groupTiles()
            // Where the buddies showing theirs are, nearest first (a list: media apps can't draw maps).
            parentId.startsWith(WHERE) -> {
                val fix = app.location.fix()
                val mine = app.buddies.maps.value[parentId.removePrefix(WHERE)]?.me
                val buddies = app.buddies.maps.value[parentId.removePrefix(WHERE)]?.buddies.orEmpty()
                    .sortedBy { b -> fix?.let { ca.pillion.buddies.Buddies.distance(it.lat, it.lon, b.lat, b.lon).first } ?: 0.0 }
                if (buddies.isEmpty()) listOf(playable(NOTHING, "Nobody on the road", "Nobody who shows where they are is on the road right now"))
                else buddies.map { b -> playable("$NOTHING${b.id}", b.name, ca.pillion.buddies.Buddies.near(fix, b, mine)) }
            }
            // Quick messages ask first, like the Apps rows: opening the question
            // page changes nothing, only its YES tile sends.
            parentId.startsWith(QM_ASK) || parentId.startsWith(QM_SURE) -> {
                val (gid, mid) = parentId.substringAfter(':').split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                val g = app.buddies.group(gid)
                val q = g?.messages?.firstOrNull { it.id == mid }
                if (g == null || q == null) listOf(stale()) else {
                    val sure = parentId.startsWith(QM_SURE)
                    val heading = ride.quickQuestion(g, q, sure)
                    val yes = if (q.sos && !sure) folder("$QM_SURE$gid:$mid", "YES, S.O.S.", null, tile(R.drawable.ic_warning, RED), heading, GRID)
                              else tap("$QM_YES$gid:$mid", "YES, send", tile(R.drawable.ic_check, if (q.sos) RED else GREEN), heading,
                                       sub = if (q.position) "With your position" else null)
                    listOf(yes, tap(QM_NO + gid, "NO", tile(R.drawable.ic_close, SLATE), heading, sub = "Don't send"))
                }
            }
            // Android Auto won't let an app go back a page, so a page opened by a
            // message tap doubles as the main screen: messages, then Home buttons.
            parentId.startsWith(TAP) -> when (val tab = pageAfter(parentId)) {
                // Nothing waiting: the Home buttons come first, and the heading says so.
                MESSAGES -> if (app.inbox.items.value.isEmpty()) homeTiles("No messages waiting · Home").ifEmpty { messages(main = true) }
                    else messages(main = true) + homeTiles("Home")
                else -> children(tab)
            }
            else -> emptyList()
        }
    }

    /** Buddies' quick messages from the last few minutes: tap to hear again. */
    private fun alertTiles(): List<MediaItem> = app.buddies.alerts.value.take(3).map { m ->
        val where = ca.pillion.buddies.Buddies.where(m, app.location.fix())
        tap("$BUDDY${m.id}", "${m.from}: ${m.text}", tile(if (m.sos) R.drawable.ic_warning else R.drawable.ic_group,
            if (m.sos) RED else AMBER), group = "From your buddies", sub = listOfNotNull(m.group, where).joinToString(" · "))
    }

    /** Each group's quick messages as tiles; S.O.S. in red. */
    private fun groupTiles(): List<MediaItem> {
        val groups = app.buddies.groups.value
        if (groups.isEmpty()) return listOf(playable(NOTHING, "No buddy groups", "Start or join one in the Pillion app (Buddy groups)"))
        val sent = ride.card.value.takeIf { it.id.startsWith("quick") }
        return alertTiles() + groups.flatMap { g ->
            val heading = if (sent != null && (sent.title.endsWith(g.name) || groups.size == 1)) "${g.name} · ${sent.title}" else g.name
            val n = app.buddies.maps.value[g.id]?.buddies?.size ?: 0
            val where = if (g.share) listOf(folder(WHERE + g.id, "Where everyone is",
                if (n == 0) "Nobody on the road" else "$n on the road", tile(R.drawable.ic_group, SLATE), heading)) else emptyList()
            where + g.messages.map { q ->
                folder("$QM_ASK${g.id}:${q.id}", q.text, if (q.position) "+ your position" else null,
                    tile(if (q.sos) R.drawable.ic_warning else R.drawable.ic_group, if (q.sos) RED else BLUE), heading, GRID)
            }
        }
    }

    private fun homeTiles(group: String?): List<MediaItem> = ride.buttons.value.map { b ->
        val sub = b.state.replaceFirstChar { it.uppercase() }
        val icon = tile(Look.iconFor(b), Look.colourFor(b))
        if (b.confirm && b.action != null) folder(HA_ASK + b.id, b.label, sub, icon, group, childStyle = GRID)
        else tap(HA + b.id, b.label, icon, group, sub = sub)
    }

    // ---- taps -----------------------------------------------------------------
    //
    // Android Auto jumps to its now-playing screen whenever a playable item is
    // tapped. To stay on the big tiles, every action is a folder instead: opening
    // it does the action (once: each tile gets a one-time id), and the page it
    // opens is the tab again, as it is now (the next question, the new states).

    private val taps = java.util.concurrent.atomic.AtomicInteger()
    /** Tiles from before a restart (Android Auto reloads the page it's on) only show
     *  their page: they never act again. Garage doors stay put. */
    private val run = java.lang.Long.toString(System.currentTimeMillis() % 1_000_000_000L, 36)
    private val acted = HashSet<String>()
    /** The pages opened by recent taps; they follow changes like the tabs do. */
    private val tapPages = ArrayDeque<String>()

    /** An action tile: "tap:<run>-<n>:<action>". */
    private fun tap(action: String, title: String, icon: ByteArray, group: String? = null, sub: String? = null): MediaItem =
        folder("$TAP$run-${taps.getAndIncrement()}:$action", title, sub, icon, group,
            childStyle = if (action.startsWith(APP) || action.startsWith(APP_KEEP)) null else GRID)

    private fun actionOf(tapId: String) = tapId.removePrefix(TAP).substringAfter(':')

    /** The tab a tap's page shows. */
    private fun pageAfter(tapId: String): String {
        val a = actionOf(tapId)
        return when {
            a.startsWith(APP) || a.startsWith(APP_KEEP) -> APPS
            a.startsWith(QM_YES) || a.startsWith(QM_NO) -> GROUP
            listOf(HA, HA_YES, HA_NO).any { a.startsWith(it) } -> HOME
            else -> MESSAGES
        }
    }

    /** When each tap page was last asked for (elapsed ms). */
    private val asked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Android Auto sometimes loads the pages of every tile in a list at once
     *  (on connecting, it fetched every Apps row and switched them all). A
     *  person taps one tile at a time, so a page asked for together with other
     *  tap pages is a prefetch, and does nothing. */
    private suspend fun prefetched(tapId: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        asked[tapId] = now
        asked.entries.removeIf { now - it.value > 10_000 }
        kotlinx.coroutines.delay(PREFETCH_WINDOW_MS)
        return asked.any { (id, t) -> id != tapId && kotlin.math.abs(t - now) < PREFETCH_WINDOW_MS }
    }

    /** Do a tap's action, the first time its page is asked for. */
    private suspend fun tapped(tapId: String) {
        if (!tapId.startsWith("$TAP$run-")) return // from before a restart
        if (tapId in acted) return
        if (prefetched(tapId)) { Log.i(TAG, "ignored prefetch of ${actionOf(tapId)}"); return }
        if (!acted.add(tapId)) return
        tapPages.addLast(tapId)
        if (tapPages.size > 10) tapPages.removeFirst()
        Log.i(TAG, "tap ${actionOf(tapId)}")
        act(actionOf(tapId))
    }

    /** Tell Android Auto that [tab] changed, and the tap pages showing it. */
    private fun changed(tab: String, count: Int) {
        session.notifyChildrenChanged(tab, count, null)
        // Message tap pages show the Home buttons too.
        tapPages.filter { pageAfter(it) == tab || (tab == HOME && pageAfter(it) == MESSAGES) }
            .forEach { session.notifyChildrenChanged(it, count + 8, null) }
    }

    /** The newest message's question as big tiles; older ones as tiles below. */
    private fun messages(main: Boolean = false): List<MediaItem> {
        val all = app.inbox.items.value
        if (all.isEmpty()) return alertTiles() + listOf(tap(NOTHING, "No messages waiting", tile(R.drawable.ic_chat, SLATE),
            group = if (main) "Messages" else null, sub = "New ones are announced as they arrive"))
        val out = (alertTiles() + conversation(all.first().id)).toMutableList()
        all.drop(1).forEach { c ->
            out += folder(CONV + c.id, "${c.from} · ${c.app}", c.latest, tile(R.drawable.ic_chat, BLUE),
                group = "Also waiting", childStyle = GRID)
        }
        return out
    }

    /** YES, NO and Say it again for the step [id] is on. */
    private fun conversation(id: String): List<MediaItem> {
        val c = app.inbox.get(id) ?: return listOf(stale())
        // The heading carries the question; each tile is one word under its icon.
        val group = "${c.from} · ${Speech.screen(c)}"
        val k = "${c.stepSeq}:$id"
        val waiting = c.step == Step.WAIT && c.phase != Phase.FAILED
        val out = mutableListOf(
            tap("$FLOW_YES$k", if (waiting) "Wait" else "YES",
                if (waiting) tile(R.drawable.ic_repeat, SLATE) else tile(R.drawable.ic_check, GREEN), group),
            tap("$FLOW_NO$k", "NO", tile(R.drawable.ic_close, RED), group),
            tap("$REPLAY$k", "Say it again", tile(R.drawable.ic_volume, BLUE), group),
        )
        if (c.step == Step.INTRO && c.isLong) out += tap(READ + id, "Read all", tile(R.drawable.ic_volume, SLATE), group)
        return out
    }

    private fun isFolder(id: String) = id in setOf(ROOT, MESSAGES, HOME, APPS, GROUP) ||
        listOf(CONV, HA_ASK, APP_ASK, QM_ASK, QM_SURE, TAP).any { id.startsWith(it) }

    private fun stale() = tap(NOTHING, "This has changed", tile(R.drawable.ic_repeat, SLATE), sub = "Go back for the latest")

    // ---- what a tap does ---------------------------------------------------

    /** Do what [mediaId] stands for. The ride says what happened. */
    private suspend fun act(mediaId: String) {
        val kind = mediaId.substringBefore(':') + ":"
        val rest = mediaId.substringAfter(':', "")
        when (kind) {
            FLOW_YES, FLOW_NO -> {
                val (seq, id) = rest.split(":", limit = 2)
                ride.choose(id, seq.toIntOrNull() ?: -1, kind == FLOW_YES)
            }
            REPLAY -> ride.replay(rest.substringAfter(':'))
            READ -> ride.readAll(rest)
            HA -> ride.tapButton(rest)
            HA_YES -> rest.split(":", limit = 2).let { (bid, service) -> ride.pressIf(bid, service) }
            HA_NO -> ride.leave(rest)
            APP -> ride.toggleApp(rest)
            APP_KEEP -> {} // left as it is
            QM_YES -> rest.split(":", limit = 2).let { (gid, mid) -> ride.sendQuick(gid, mid) }
            QM_NO -> ride.quickNotSent()
            BUDDY -> rest.toLongOrNull()?.let { ride.buddyAgain(it) }
            else -> ride.again()
        }
    }

    private val tiles = HashMap<String, ByteArray>()

    /** A big square icon: white symbol on a coloured rounded square. */
    private fun tile(res: Int, colour: Int): ByteArray = tiles.getOrPut("$res/$colour") { drawTile(this, res, colour) }

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (controller.packageName == ANDROID_AUTO) app.checkCar() // Android Auto is here
            // Every controller may tap, press ▶ and send YES / NO
            // (Android Auto, the PC test rig's head unit).
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                    .buildUpon().add(CMD_YES).add(CMD_NO).build())
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> = scope.future {
            when (customCommand.customAction) {
                CMD_YES.customAction -> ride.answer(true)
                CMD_NO.customAction -> ride.answer(false)
                else -> return@future SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED)
            }
            SessionResult(SessionResult.RESULT_SUCCESS)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val extras = Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }
            return Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Pillion"), LibraryParams.Builder().setExtras(extras).build()))
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            if (parentId.startsWith(TAP)) tapped(parentId)
            if (parentId == HOME || parentId.startsWith(HA_ASK) || parentId.startsWith(TAP)) ride.loadButtons()
            val items = children(parentId)
            val from = (page * pageSize).coerceAtMost(items.size)
            LibraryResult.ofItemList(ImmutableList.copyOf(items.subList(from, (from + pageSize).coerceAtMost(items.size))), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(
                if (isFolder(mediaId)) folder(mediaId, "Pillion") else playable(mediaId, "Pillion"), null))

        /** Android Auto asks to hear when a list it's showing changes: always yes.
         *  (The default only says yes to folders, via onGetItem.) */
        override fun onSubscribe(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = Futures.immediateFuture(LibraryResult.ofVoid())

        /** A tap on a playable item (only "No buttons" / "Nothing to do"): say what's on show. */
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
            startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val id = mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId ?: mediaItems.firstOrNull()?.mediaId ?: NOTHING
            act(id)
            MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future {
            act(mediaItems.firstOrNull()?.mediaId ?: NOTHING)
            mutableListOf()
        }
    }

    companion object {
        private const val TAG = "Pillion.Car"
        const val ANDROID_AUTO = "com.google.android.projection.gearhead"

        const val ROOT = "root"
        const val MESSAGES = "messages"
        const val HOME = "home"
        const val APPS = "apps"
        const val GROUP = "group"
        /** Tap pages asked for within this of each other are a prefetch, not taps. */
        const val PREFETCH_WINDOW_MS = 500L
        const val NOTHING = "nothing:"
        const val CONV = "conv:"
        const val TAP = "tap:"         // tap:<run>-<n>:<action>, an action tile (see tap())
        const val FLOW_YES = "fy:"     // fy:<stepSeq>:<conversation>
        const val FLOW_NO = "fn:"
        const val REPLAY = "again:"
        const val READ = "read:"
        const val HA = "ha:"
        const val HA_ASK = "haq:"
        const val HA_YES = "hay:"
        const val HA_NO = "han:"
        const val APP = "app:"
        const val APP_ASK = "appq:"    // appq:<key>, the "Turn WhatsApp off?" page
        const val APP_KEEP = "appk:"   // NO on that page: leave it as it is
        const val QM_ASK = "qma:"      // qma:<group>:<message>, "Send Stopping for fuel to Sunday Ride?"
        const val QM_SURE = "qms:"     // S.O.S.: "Are you sure?"
        const val QM_YES = "qmy:"      // qmy:<group>:<message>, send it
        const val QM_NO = "qmn:"
        const val BUDDY = "bud:"       // bud:<id>, a buddy's message: say it again
        const val WHERE = "where:"     // where:<group>, the buddies on its map as a list
        private val AMBER = 0xFFB45309.toInt()

        /** YES / NO from a controller (the PC test rig's head unit, steering-wheel apps). */
        val CMD_YES = SessionCommand("ca.pillion.YES", Bundle.EMPTY)
        val CMD_NO = SessionCommand("ca.pillion.NO", Bundle.EMPTY)

        private const val GRID = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM

        fun folder(id: String, title: String, subtitle: String? = null, icon: ByteArray? = null,
                   group: String? = null, childStyle: Int? = null): MediaItem =
            item(id, title, subtitle, icon, group, childStyle, browsable = true)

        fun playable(id: String, title: String, subtitle: String? = null, icon: ByteArray? = null, group: String? = null): MediaItem =
            item(id, title, subtitle, icon, group, null, browsable = false)

        private fun item(id: String, title: String, subtitle: String?, icon: ByteArray?, group: String?,
                         childStyle: Int?, browsable: Boolean): MediaItem {
            val extras = Bundle()
            group?.let { extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
            childStyle?.let {
                extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, it)
                extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, it)
            }
            val meta = MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtist(subtitle)
                .setIsBrowsable(browsable)
                .setIsPlayable(!browsable)
                .setMediaType(if (browsable) MediaMetadata.MEDIA_TYPE_FOLDER_MIXED else MediaMetadata.MEDIA_TYPE_MIXED)
                .setExtras(extras)
            icon?.let { meta.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
            return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta.build()).build()
        }

        fun drawTile(context: Context, res: Int, colour: Int): ByteArray =
            ByteArrayOutputStream().also { Look.tile(context, res, colour).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
}

/**
 * A "player" with nothing to play. Android Auto jumps to its now-playing
 * screen when an app plays (or opens there when it has something paused); the
 * rider wants the big tiles, so this always looks idle and empty. Pillion
 * still speaks (through [ca.pillion.ride.Ride]); ▶ from a steering wheel or
 * headset says the question again.
 */
@OptIn(UnstableApi::class)
class CardPlayer(private val app: App) : SimpleBasePlayer(Looper.getMainLooper()) {
    override fun getState(): State = State.Builder()
        .setAvailableCommands(
            Player.Commands.Builder().addAll(
                Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_PREPARE,
                Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE,
            ).build()
        )
        .setPlaybackState(Player.STATE_IDLE)
        .build()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) app.ride.again() else app.ride.stop()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        app.ride.stop()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()
}
