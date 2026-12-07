package ca.pillion.car

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import ca.pillion.App
import ca.pillion.MainActivity
import ca.pillion.R
import ca.pillion.data.HaButton
import ca.pillion.messages.Conversation
import ca.pillion.messages.Outcome
import ca.pillion.messages.Phase
import ca.pillion.messages.Speech
import ca.pillion.messages.Step
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
 */
@OptIn(UnstableApi::class)
class PillionMediaService : MediaLibraryService() {
    private val app get() = application as App
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var player: CardPlayer
    private lateinit var session: MediaLibrarySession
    private var buttons: List<HaButton> = emptyList()
    /** When each Home Assistant button was last pressed (elapsed ms). */
    private val pressedAt = HashMap<String, Long>()
    private var follow: Job? = null

    override fun onCreate() {
        super.onCreate()
        player = CardPlayer(app) { idle() }
        session = MediaLibrarySession.Builder(this, player, Callback())
            .setSessionActivity(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        // The ✗ / ✓ buttons follow whatever card is showing.
        player.onCard = { session.setMediaButtonPreferences(yesNoFor(it)) }

        // Lists in the car follow the inbox.
        scope.launch {
            app.inbox.items.collect { list ->
                changed(MESSAGES, list.size + 3)
                list.forEach { c -> session.notifyChildrenChanged(CONV + c.id, 4, null) }
            }
        }
        scope.launch { app.rules.rules.collect { changed(APPS, it.size) } }

        // A new message goes on the now-playing card (silently: it's already
        // been announced), unless the rider is busy answering another one.
        scope.launch {
            app.inbox.arrived.collect { id ->
                val c = app.inbox.get(id) ?: return@collect
                if (!busyElsewhere(id)) player.show(flowCard(c), speak = false)
            }
        }
        // The AI answered: say it if the rider is waiting on it, or if it's the
        // newest message and nothing else is going on.
        scope.launch {
            app.inbox.ready.collect { id ->
                val c = app.inbox.get(id) ?: return@collect
                val cur = player.current
                when {
                    cur.conv == id && (cur.seq != c.stepSeq || c.step == Step.INTRO || c.step == Step.WAIT) -> player.show(flowCard(c))
                    !busyElsewhere(id) && c.step == Step.INTRO && app.inbox.items.value.firstOrNull()?.id == id -> player.show(flowCard(c))
                }
            }
        }
    }

    /** The rider is partway through answering a different message. */
    private fun busyElsewhere(id: String): Boolean {
        val other = player.current.conv?.takeIf { it != id } ?: return false
        val c = app.inbox.get(other) ?: return false
        return c.step != Step.ANNOUNCE && c.step != Step.INTRO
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
        return when {
            parentId == ROOT -> listOf(
                // Tab icons are drawn as silhouettes: plain white symbols, no square.
                folder(MESSAGES, "Messages", icon = tile(R.drawable.ic_chat, Color.TRANSPARENT), childStyle = GRID),
                folder(HOME, "Home", icon = tile(R.drawable.ic_garage, Color.TRANSPARENT), childStyle = GRID),
                folder(APPS, "Apps", icon = tile(R.drawable.ic_apps, Color.TRANSPARENT)),
            )
            parentId == MESSAGES -> messages()
            parentId.startsWith(CONV) -> conversation(parentId.removePrefix(CONV))
            parentId == HOME -> homeTiles(null)
                .ifEmpty { listOf(playable(NOTHING, "No buttons", "Add Home Assistant buttons on your settings page")) }
            parentId.startsWith(HA_ASK) -> {
                val b = buttons.firstOrNull { it.id == parts[1] }
                val a = b?.action
                val recent = b != null && SystemClock.elapsedRealtime() - (pressedAt[b.id] ?: 0) < PRESS_GUARD_MS
                when {
                    b == null || a == null -> listOf(playable(NOTHING, "Nothing to do", b?.state ?: ""))
                    // Just pressed: don't offer the opposite (YES, close) on the
                    // same spot the rider just tapped YES, open.
                    recent -> listOf(tap(HA + b.id, b.label, tile(iconFor(b), colourFor(b)),
                        sub = b.state.replaceFirstChar { it.uppercase() }))
                    else -> listOf(
                        tap("$HA_YES${b.id}:${a.service}", "YES, ${a.label.lowercase()}", tile(R.drawable.ic_check, GREEN), sub = b.label),
                        tap(HA_NO + b.id, "NO", tile(R.drawable.ic_close, RED), sub = "Leave it ${b.state}"),
                    )
                }
            }
            parentId == APPS -> app.rules.rules.value.sortedByDescending { it.on }.map { r ->
                tap(APP + r.key, "${r.name}: ${if (r.on) "on" else "off"}",
                    tile(R.drawable.ic_chat, if (r.on && r.readNow()) GREEN else SLATE),
                    sub = "${r.describe()} · tap to turn ${if (r.on) "off" else "on"}")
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

    private fun homeTiles(group: String?): List<MediaItem> = buttons.map { b ->
        val sub = b.state.replaceFirstChar { it.uppercase() }
        val icon = tile(iconFor(b), colourFor(b))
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

    /** An action tile: "tap:<n>:<action>". */
    private fun tap(action: String, title: String, icon: ByteArray, group: String? = null, sub: String? = null): MediaItem =
        folder("$TAP$run-${taps.getAndIncrement()}:$action", title, sub, icon, group,
            childStyle = if (action.startsWith(APP)) null else GRID)

    private fun actionOf(tapId: String) = tapId.removePrefix(TAP).substringAfter(':')

    /** The tab a tap's page shows. */
    private fun pageAfter(tapId: String): String {
        val a = actionOf(tapId)
        return when {
            a.startsWith(APP) -> APPS
            listOf(HA, HA_YES, HA_NO).any { a.startsWith(it) } -> HOME
            else -> MESSAGES
        }
    }

    /** Do a tap's action, the first time its page is asked for. */
    private suspend fun tapped(tapId: String) {
        if (!tapId.startsWith("$TAP$run-")) return // from before a restart
        if (!acted.add(tapId)) return
        tapPages.addLast(tapId)
        if (tapPages.size > 10) tapPages.removeFirst()
        Log.i(TAG, "tap ${actionOf(tapId)}")
        player.show(act(actionOf(tapId)))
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
        if (all.isEmpty()) return listOf(tap(NOTHING, "No messages waiting", tile(R.drawable.ic_chat, SLATE),
            group = if (main) "Messages" else null, sub = "New ones are announced as they arrive"))
        val out = conversation(all.first().id).toMutableList()
        all.drop(1).forEach { c ->
            out += folder(CONV + c.id, "${c.from} · ${c.app}", c.latest, tile(R.drawable.ic_chat, BLUE),
                group = "Also waiting", childStyle = GRID)
        }
        return out
    }

    /** YES, NO and Hear again for the step [id] is on. */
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

    private fun isFolder(id: String) = id in setOf(ROOT, MESSAGES, HOME, APPS) ||
        listOf(CONV, HA_ASK, TAP).any { id.startsWith(it) }

    /** What ▶ says when nothing else is on the card: the newest message, or that there's none. */
    private fun idle(): Card {
        val c = app.inbox.items.value.firstOrNull()
            ?: return Card("idle", "Pillion", "No messages waiting", "No messages waiting.")
        return flowCard(c)
    }

    private fun stale() = tap(NOTHING, "This has changed", tile(R.drawable.ic_repeat, SLATE), sub = "Go back for the latest")

    // ---- the YES / NO steps -------------------------------------------------

    /** The now-playing card for the step [c] is on. ▶ says [Card.again]. */
    private fun flowCard(c: Conversation, prefix: String = "", again: Boolean = false): Card {
        val title = Speech.screen(c)
        val sub = when (c.step) {
            Step.INTRO -> c.newText.take(200)
            Step.OFFER -> c.replies.getOrNull(c.pick)?.text ?: ""
            Step.WHICH -> c.replies.firstOrNull()?.text ?: ""
            else -> "${c.from} · ${c.app}"
        }
        val full = Speech.step(c, again = true)
        return Card("step:${c.stepSeq}:${c.id}", "${c.from}: $title", sub,
            prefix + if (again) full else Speech.step(c), again = full, conv = c.id, seq = c.stepSeq)
    }

    /** The card after a YES or NO. When a message is finished with, the next
     *  one waiting follows straight on. */
    private fun outcome(o: Outcome): Card = when (o) {
        is Outcome.Next -> flowCard(o.c)
        is Outcome.Stale -> o.c?.let { flowCard(it, prefix = "That changed. ") } ?: idle()
        is Outcome.Sent -> finished("Sent to ${o.to}", o.text, "Sent.")
        is Outcome.Ended -> finished("No reply sent", o.say, o.say)
    }

    private fun finished(title: String, sub: String, say: String): Card {
        val next = app.inbox.items.value.firstOrNull() ?: return Card("done", title, sub, say)
        return flowCard(next, prefix = "$say … Next message. ")
    }

    /** ✗ and ✓ beside ▶, while there's a question to answer. */
    private fun yesNoFor(card: Card): List<CommandButton> =
        if (card.conv == null || app.inbox.get(card.conv) == null) emptyList() else listOf(NO_BUTTON, YES_BUTTON)

    /** ✓ or ✗ on the now-playing screen: answer whatever the card is asking. */
    private fun pressed(yes: Boolean): Card {
        val cur = player.current
        val id = cur.conv ?: return idle()
        return outcome(app.inbox.choose(id, cur.seq, yes))
    }

    // ---- what a tap does ---------------------------------------------------

    /** Do what [mediaId] stands for; returns the card to show. */
    private suspend fun act(mediaId: String): Card {
        val kind = mediaId.substringBefore(':') + ":"
        val rest = mediaId.substringAfter(':', "")
        return when (kind) {
            FLOW_YES, FLOW_NO -> {
                val (seq, id) = rest.split(":", limit = 2)
                outcome(app.inbox.choose(id, seq.toIntOrNull() ?: -1, kind == FLOW_YES))
            }
            REPLAY -> {
                val c = app.inbox.get(rest.substringAfter(':')) ?: return gone()
                flowCard(c, again = true)
            }
            READ -> {
                val c = app.inbox.get(rest) ?: return gone()
                flowCard(c).copy(speech = Speech.message(c) + " " + Speech.step(c).substringAfter(Speech.lead(c)).trim())
            }
            HA -> {
                // A button that doesn't ask first: do whatever it does right now.
                val b = fresh(rest) ?: return Card(mediaId, "Can't reach Home Assistant", "", "Can't reach Home Assistant.")
                if (b.action == null || b.confirm) Card(mediaId, b.label, "Is ${b.state}", "${b.label} is ${b.state}.") else press(b)
            }
            HA_YES -> {
                // Only do what the rider said YES to, even if things moved since.
                val (bid, service) = rest.split(":", limit = 2)
                val b = fresh(bid) ?: return Card(mediaId, "Can't reach Home Assistant", "", "Can't reach Home Assistant.")
                if (b.action?.service != service) Card(mediaId, b.label, "Already ${b.state}", "${b.label} is already ${b.state}.")
                else press(b)
            }
            HA_NO -> Card(mediaId, "Left alone", buttons.firstOrNull { it.id == rest }?.label ?: "", "OK.")
            APP -> {
                val r = app.rules.rules.value.firstOrNull { it.key == rest } ?: return gone()
                try {
                    app.server.setApp(r.key, !r.on)
                    val now = if (r.on) "off" else "on"
                    Card(mediaId, "${r.name} $now", if (r.on) "Its messages won't be read" else "Its messages will be read", "${r.name} $now.")
                } catch (e: Exception) { Card(mediaId, r.name, "Couldn't change: ${e.message}", "Couldn't change ${r.name}.") }
            }
            NOTHING -> idle()
            else -> Card(mediaId, "Pillion", "Messages and Home Assistant", null)
        }
    }

    /** The button as Home Assistant has it right now. */
    private suspend fun fresh(id: String): HaButton? {
        loadButtons()
        return buttons.firstOrNull { it.id == id }
    }

    private suspend fun press(b: HaButton): Card = try {
        val now = app.server.press(b)
        pressedAt[b.id] = SystemClock.elapsedRealtime()
        buttons = buttons.map { if (it.id == now.id) now else it }
        changed(HOME, buttons.size)
        session.notifyChildrenChanged(HA_ASK + b.id, 1, null)
        followUp()
        Card(HA + b.id, now.label, now.state.replaceFirstChar { it.uppercase() }, "${now.label}: ${now.state}.")
    } catch (e: Exception) {
        Card(HA + b.id, b.label, "Failed: ${e.message}", "${b.label} failed.")
    }

    /** Doors take a while: check every few seconds while anything is still
     *  opening or closing (up to a minute), so the tiles keep up. */
    private fun followUp() {
        follow?.cancel()
        follow = scope.launch {
            for (i in 0 until 30) {
                delay(if (i == 0) 1500L else 3000L)
                loadButtons()
                // Give Home Assistant a few seconds to report "opening" at all.
                if (i >= 2 && buttons.none { it.state.endsWith("ing") }) break
            }
            // The guard has done its job once things have stopped moving.
            pressedAt.keys.forEach { session.notifyChildrenChanged(HA_ASK + it, 2, null) }
        }
    }

    private suspend fun loadButtons() {
        runCatching { app.server.buttons() }
            .onSuccess {
                if (it != buttons) {
                    buttons = it
                    changed(HOME, it.size)
                    it.forEach { b -> session.notifyChildrenChanged(HA_ASK + b.id, 2, null) }
                }
            }
            .onFailure { Log.w(TAG, "buttons", it) }
    }

    private fun gone() = Card("gone", "Dealt with", "This message has gone", null)

    private fun iconFor(b: HaButton) = when (b.entity_id.substringBefore('.')) {
        "cover" -> R.drawable.ic_garage
        "light" -> R.drawable.ic_light
        "lock" -> R.drawable.ic_lock
        "script", "scene", "button" -> R.drawable.ic_play
        else -> if ("light" in b.entity_id || "lamp" in b.entity_id) R.drawable.ic_light else R.drawable.ic_power
    }

    private fun colourFor(b: HaButton) = when (b.state) {
        "on", "open", "unlocked" -> AMBER
        "opening", "closing", "locking", "unlocking" -> BLUE
        "unavailable", "unknown" -> DARK
        else -> SLATE
    }

    private val tiles = HashMap<String, ByteArray>()

    /** A big square icon: white symbol on a coloured rounded square. */
    private fun tile(res: Int, colour: Int): ByteArray = tiles.getOrPut("$res/$colour") { drawTile(this, res, colour) }

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (controller.packageName == ANDROID_AUTO) app.checkCar() // Android Auto is here
            // Every controller may tap, press ▶ and the ✓ / ✗ buttons
            // (Android Auto, the PC test rig's head unit).
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                    .buildUpon().add(CMD_YES).add(CMD_NO).build())
                .setMediaButtonPreferences(yesNoFor(player.current))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> = scope.future {
            when (customCommand.customAction) {
                CMD_YES.customAction -> player.show(pressed(true))
                CMD_NO.customAction -> player.show(pressed(false))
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
            if (parentId == HOME || parentId.startsWith(HA_ASK) || parentId.startsWith(TAP)) loadButtons()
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

        /** A tap on an item: do it, and show what happened on the now-playing card. */
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
            startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val id = mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId ?: mediaItems.firstOrNull()?.mediaId ?: NOTHING
            val card = act(id)
            player.show(card)
            MediaSession.MediaItemsWithStartPosition(listOf(card.item()), 0, 0)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future {
            val card = act(mediaItems.firstOrNull()?.mediaId ?: NOTHING)
            player.show(card)
            mutableListOf(card.item())
        }
    }

    companion object {
        private const val TAG = "Pillion.Car"
        const val ANDROID_AUTO = "com.google.android.projection.gearhead"

        const val ROOT = "root"
        const val MESSAGES = "messages"
        const val HOME = "home"
        const val APPS = "apps"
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

        /** After a press, a YES/NO button page only shows the state for this long. */
        private const val PRESS_GUARD_MS = 60_000L

        val CMD_YES = SessionCommand("ca.pillion.YES", Bundle.EMPTY)
        val CMD_NO = SessionCommand("ca.pillion.NO", Bundle.EMPTY)
        private val YES_BUTTON = CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_check).setDisplayName("Yes")
            .setSessionCommand(CMD_YES).setSlots(CommandButton.SLOT_FORWARD).build()
        private val NO_BUTTON = CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_close).setDisplayName("No")
            .setSessionCommand(CMD_NO).setSlots(CommandButton.SLOT_BACK).build()

        private const val GRID = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
        private val GREEN = Color.rgb(0x16, 0xA3, 0x4A)
        private val RED = Color.rgb(0xDC, 0x26, 0x26)
        private val AMBER = Color.rgb(0xF5, 0x9E, 0x0B)
        private val BLUE = Color.rgb(0x25, 0x63, 0xEB)
        private val SLATE = Color.rgb(0x47, 0x55, 0x69)
        private val DARK = Color.rgb(0x37, 0x41, 0x51)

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

        fun drawTile(context: Context, res: Int, colour: Int): ByteArray {
            val size = 256
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), 56f, 56f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colour })
            ContextCompat.getDrawable(context, res)?.mutate()?.let { d ->
                d.setTint(Color.WHITE)
                val pad = 60
                d.setBounds(pad, pad, size - pad, size - pad)
                d.draw(canvas)
            }
            return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }
}

/**
 * What the now-playing screen shows. Showing it says [speech]; ▶ says
 * [again] (or [speech]). [conv] and [seq] are the conversation step it asks
 * about, which the ✓ / ✗ buttons answer.
 */
data class Card(
    val id: String, val title: String, val subtitle: String, val speech: String?,
    val again: String? = null, val conv: String? = null, val seq: Int = 0,
) {
    @OptIn(UnstableApi::class)
    fun item(): MediaItem = MediaItem.Builder().setMediaId(id).setMediaMetadata(
        MediaMetadata.Builder().setTitle(title).setArtist(subtitle).setSubtitle(subtitle)
            .setDisplayTitle(title).setIsPlayable(true).setIsBrowsable(false).build()
    ).build()
}

/**
 * A "player" with nothing to play: it holds the current [Card] and is
 * "playing" while Pillion is saying it. Speech goes through the app's
 * [ca.pillion.Speaker], same as everywhere else.
 */
@OptIn(UnstableApi::class)
class CardPlayer(private val app: App, private val idle: () -> Card) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var card = Card("idle", "Pillion", "▶ reads the newest message", null)
    var speaking = false
        private set
    val current: Card get() = card
    /** Called with every card shown. */
    var onCard: ((Card) -> Unit)? = null

    fun show(c: Card, speak: Boolean = true) {
        card = c
        onCard?.invoke(c)
        if (speak) speak() else { speaking = false; invalidateState() }
    }

    private fun speak(again: Boolean = false) {
        val text = if (again) card.again ?: card.speech else card.speech
        if (text == null || !app.settings.speak) { speaking = false; invalidateState(); return }
        speaking = true
        val shown = card
        app.speaker.say(text) { if (card === shown) { speaking = false; invalidateState() } }
        invalidateState()
    }

    override fun getState(): State {
        val b = State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder().addAll(
                    Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_PREPARE,
                    Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_TIMELINE,
                ).build()
            )
        // Android Auto jumps to its now-playing screen when an app plays (or opens
        // there when it has something paused). The rider wants the big tiles, so
        // the player always looks idle and empty; Pillion still speaks.
        if (!SHOW_NOW_PLAYING) return b.setPlaybackState(Player.STATE_IDLE).build()
        val item = card.item()
        return b
            .setPlaylist(listOf(MediaItemData.Builder(card.id).setMediaItem(item).setMediaMetadata(item.mediaMetadata).build()))
            .setCurrentMediaItemIndex(0)
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(speaking, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()
    }

    companion object {
        /** Off: never show Android Auto's now-playing screen (see getState). */
        const val SHOW_NOW_PLAYING = false
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        when {
            playWhenReady && speaking -> {} // already saying it (a tap sets the card, then presses play)
            playWhenReady && card.speech == null -> show(idle()) // ▶ on the start card: newest message
            playWhenReady -> speak(again = true) // ▶: say it again, in full
            else -> { app.speaker.stop(); speaking = false }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        app.speaker.stop(); speaking = false
        return Futures.immediateVoidFuture()
    }

    // The session callback already turned the tapped item into a card.
    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()
}
