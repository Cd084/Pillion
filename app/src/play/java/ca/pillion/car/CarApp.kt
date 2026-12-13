package ca.pillion.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.text.SpannableString
import android.text.Spanned
import androidx.car.app.model.CarLocation
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.Metadata
import androidx.car.app.model.Place
import androidx.car.app.model.PlaceListMapTemplate
import androidx.car.app.model.PlaceMarker
import ca.pillion.data.BuddySpot
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabTemplate
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ca.pillion.App
import ca.pillion.R
import ca.pillion.buddies.Buddies
import ca.pillion.data.BuddyGroup
import ca.pillion.data.HaButton
import ca.pillion.data.QuickMsg
import ca.pillion.messages.Phase
import ca.pillion.messages.Speech
import ca.pillion.messages.Step
import ca.pillion.ride.Look
import ca.pillion.ride.MicSource
import androidx.car.app.media.CarAudioRecord
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Pillion's Android Auto screens, built with the Car App Library (the Google
 * Play build: Android Auto only shows these for apps installed from Play).
 *
 * One screen with four tabs, like the phone's road screen:
 *  - **Messages**: the question on show ("Alex: Listen to it?") with YES, NO
 *    and Say it again; buddies' recent quick messages; others waiting.
 *  - **Home**: Home Assistant buttons as tiles, coloured by state.
 *  - **Apps**: switch messaging apps on and off.
 *  - **Group**: buddy groups' quick messages (tap, then YES; S.O.S. asks twice),
 *    and "Group map" for groups the user shows themselves on: Android Auto's
 *    own map with a pin per buddy ("Sam · 2.4 km behind"). Pillion is a
 *    points-of-interest (POI) app for this, since only POI and navigation
 *    apps get a map in the car.
 *    A group with a shared route gets a "Next stop" tile: it hands that stop to
 *    the car's navigation app (Google Maps, Waze...).
 *
 * What happens is all in [ca.pillion.ride.Ride], shared with the phone's road
 * screen and the GitHub build's media screens; this only draws it.
 */
class PillionCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        else HostValidator.Builder(applicationContext)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build()

    override fun onCreateSession(): Session = PillionSession()
}

class PillionSession : Session() {
    private val app get() = carContext.applicationContext as App

    override fun onCreateScreen(intent: Intent): Screen {
        app.checkCar()
        app.updateRiding()
        // Voice answers hear the rider through the car's microphone, which
        // Android Auto only gives the app on the car screen: so only while
        // Pillion is showing (with Maps on screen it gets no sound at all).
        if (carContext.carAppApiLevel >= 5) {
            val mic = CarMic(carContext)
            lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) { app.voice.carMic = mic }
                override fun onStop(owner: LifecycleOwner) { if (app.voice.carMic === mic) { app.voice.carMic = null; app.voice.cancel() } }
            })
        }
        return TabsScreen(carContext)
    }

    /** The car pop-up for a new message was tapped: back to the main screen
     *  (its Messages tab is already showing the new message). */
    override fun onNewIntent(intent: Intent) {
        carContext.getCarService(androidx.car.app.ScreenManager::class.java).popToRoot()
    }
}

private fun CarContext.toast(text: String) = CarToast.makeText(this, text, CarToast.LENGTH_LONG).show()

/** A plain icon, tinted for the car's theme. */
private fun CarContext.icon(res: Int, tint: CarColor = CarColor.DEFAULT): CarIcon =
    CarIcon.Builder(IconCompat.createWithResource(this, res)).setTint(tint).build()

/** A white symbol on a coloured square, like the phone's tiles. */
private fun CarContext.tile(res: Int, colour: Int): CarIcon =
    CarIcon.Builder(IconCompat.createWithBitmap(Look.tile(this, res, colour, 128))).build()

/** The main screen: Messages, Home, Apps and Group tabs. */
class TabsScreen(ctx: CarContext) : Screen(ctx) {
    private val app get() = carContext.applicationContext as App
    private val ride get() = app.ride
    private var tab = MESSAGES
    private var lastCard = ride.card.value.id

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            private val jobs = mutableListOf<Job>()
            override fun onStart(owner: LifecycleOwner) {
                val s = lifecycleScope
                jobs += s.launch { app.inbox.items.collect { invalidate() } }
                jobs += s.launch {
                    ride.card.collect { c ->
                        // A result ("Sent to Alex", "Garage: opening") pops up as a toast.
                        if (c.id != lastCard && c.conv == null && c.id != "idle") carContext.toast("${c.title}${if (c.subtitle.isNotBlank()) " · ${c.subtitle}" else ""}")
                        lastCard = c.id
                        invalidate()
                    }
                }
                jobs += s.launch { ride.buttons.collect { if (tab == HOME) invalidate() } }
                jobs += s.launch { ride.listening.collect { if (tab == MESSAGES) invalidate() } }
                jobs += s.launch { app.rules.rules.collect { if (tab == APPS) invalidate() } }
                jobs += s.launch { app.buddies.groups.collect { if (tab == GROUP) invalidate() } }
                jobs += s.launch { app.buddies.maps.collect { if (tab == GROUP) invalidate() } }
                jobs += s.launch {
                    app.buddies.alerts.collect { if (it.isNotEmpty()) tab = MESSAGES; invalidate() }
                }
                // A new message: show the Messages tab.
                jobs += s.launch { app.inbox.arrived.collect { tab = MESSAGES; invalidate() } }
                s.launch { ride.loadButtons() }
            }
            override fun onStop(owner: LifecycleOwner) { jobs.forEach { it.cancel() }; jobs.clear() }
        })
    }

    /** Hand a stop to the car's navigation app. */
    private fun navigate(s: ca.pillion.data.RouteStop) {
        runCatching {
            carContext.startCarApp(Intent(CarContext.ACTION_NAVIGATE, android.net.Uri.parse("geo:${s.lat},${s.lon}")))
        }.onFailure { carContext.toast("Couldn't open navigation") }
    }

    private val rowLimit: Int get() = runCatching {
        carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
    }.getOrDefault(6)

    override fun onGetTemplate(): Template {
        val tabs = TabTemplate.Builder(object : TabTemplate.TabCallback {
            override fun onTabSelected(id: String) {
                tab = id
                if (id == HOME) lifecycleScope.launch { ride.loadButtons() }
                invalidate()
            }
        }).setHeaderAction(Action.APP_ICON)
        listOf(
            Triple(MESSAGES, "Messages", R.drawable.ic_chat),
            Triple(HOME, "Home", R.drawable.ic_garage),
            Triple(APPS, "Apps", R.drawable.ic_apps),
            Triple(GROUP, "Group", R.drawable.ic_group),
        ).forEach { (id, title, res) ->
            tabs.addTab(Tab.Builder().setContentId(id).setTitle(title).setIcon(carContext.icon(res)).build())
        }
        val content = when (tab) {
            HOME -> home()
            APPS -> apps()
            GROUP -> group()
            else -> messages()
        }
        return tabs.setTabContents(TabContents.Builder(content).build()).setActiveTabContentId(tab).build()
    }

    // ---- Messages ----------------------------------------------------------------

    private fun messages(): Template {
        val all = app.inbox.items.value
        val card = ride.card.value
        val list = ListTemplate.Builder()
        var left = rowLimit

        // Buddies' quick messages from the last few minutes (tap to hear again).
        val alerts = app.buddies.alerts.value.take(if (all.isEmpty()) 3 else 1)
        if (alerts.isNotEmpty()) {
            val items = ItemList.Builder()
            alerts.forEach { m ->
                val where = Buddies.where(m, app.location.fix())
                items.addItem(Row.Builder().setTitle("${m.from}: ${m.text}")
                    .addText(listOfNotNull(m.group, where).joinToString(" · "))
                    .setImage(carContext.tile(if (m.sos) R.drawable.ic_warning else R.drawable.ic_group, if (m.sos) Look.RED else AMBER))
                    .setOnClickListener { ride.buddyAgain(m.id) }.build())
            }
            list.addSectionedList(SectionedItemList.create(items.build(), "From your buddies"))
            left -= alerts.size
        }

        val c = card.conv?.let { app.inbox.get(it) } ?: all.firstOrNull()
        if (c == null) {
            list.addSectionedList(SectionedItemList.create(ItemList.Builder().addItem(
                Row.Builder().setTitle(if (card.id == "done") card.title else "No messages waiting")
                    .addText(if (card.id == "done") card.subtitle else "New ones are announced as they arrive")
                    .setImage(carContext.tile(R.drawable.ic_chat, Look.SLATE)).build()).build(), "Messages"))
            return list.build()
        }

        // The question on show, as YES / NO / Say it again rows.
        val heading = "${c.from}: ${Speech.screen(c)}"
        val waiting = c.step == Step.WAIT && c.phase != Phase.FAILED
        val q = ItemList.Builder()
        q.addItem(Row.Builder().setTitle(if (waiting) "Wait…" else "YES").also { r -> ride.detail(c).take(120).takeIf { it.isNotBlank() }?.let { r.addText(it) } }
            .setImage(carContext.tile(if (waiting) R.drawable.ic_repeat else R.drawable.ic_check, if (waiting) Look.SLATE else Look.GREEN))
            .setOnClickListener { ride.choose(c.id, c.stepSeq, true) }.build())
        q.addItem(Row.Builder().setTitle("NO").setImage(carContext.tile(R.drawable.ic_close, Look.RED))
            .setOnClickListener { ride.choose(c.id, c.stepSeq, false) }.build())
        q.addItem(Row.Builder().setTitle("Say it again").also { r -> if (ride.listening.value) r.addText("Listening… say yes or no") }
            .setImage(carContext.tile(R.drawable.ic_volume, Look.BLUE))
            .setOnClickListener { ride.replay(c.id) }.build())
        left -= 3
        if (c.step == Step.INTRO && c.isLong && left > 0) {
            q.addItem(Row.Builder().setTitle("Read all").setImage(carContext.tile(R.drawable.ic_volume, Look.SLATE))
                .setOnClickListener { ride.readAll(c.id) }.build())
            left--
        }
        list.addSectionedList(SectionedItemList.create(q.build(), heading))

        // Others waiting: tap one to bring it up.
        val others = all.filter { it.id != c.id }.take(left.coerceAtLeast(0))
        if (others.isNotEmpty()) {
            val items = ItemList.Builder()
            others.forEach { o ->
                items.addItem(Row.Builder().setTitle("${o.from} · ${o.app}").also { r -> o.latest.take(80).takeIf { it.isNotBlank() }?.let { r.addText(it) } }
                    .setImage(carContext.tile(R.drawable.ic_chat, Look.BLUE))
                    .setOnClickListener { ride.replay(o.id) }.build())
            }
            list.addSectionedList(SectionedItemList.create(items.build(), "Also waiting"))
        }
        return list.build()
    }

    // ---- Home ------------------------------------------------------------------------

    private fun home(): Template {
        val buttons = ride.buttons.value
        val grid = GridTemplate.Builder()
        if (buttons.isEmpty()) {
            val err = ride.buttonsError.value
            return MessageTemplate.Builder(err ?: "Add Home Assistant buttons on your settings page.")
                .setIcon(carContext.icon(R.drawable.ic_garage)).build()
        }
        val items = ItemList.Builder()
        buttons.forEach { b ->
            items.addItem(GridItem.Builder().setTitle(b.label).setText(b.state.replaceFirstChar { it.uppercase() })
                .setImage(carContext.tile(Look.iconFor(b), Look.colourFor(b)), GridItem.IMAGE_TYPE_LARGE)
                .setOnClickListener { pressed(b) }.build())
        }
        return grid.setSingleList(items.build()).build()
    }

    private fun pressed(b: HaButton) {
        val a = b.action
        when {
            // Asks first (like the garage door); not twice in a row on the same spot.
            b.confirm && a != null && !ride.recentlyPressed(b.id) -> screenManager.push(AskScreen(carContext,
                title = b.label, question = "${a.label.replaceFirstChar { it.uppercase() }} ${b.label.lowercase()}?",
                yes = "YES, ${a.label.lowercase()}", detail = "It's ${b.state}",
                onYes = { lifecycleScope.launch { ride.pressIf(b.id, a.service) } },
                onNo = { ride.leave(b.id) }))
            else -> lifecycleScope.launch { ride.tapButton(b.id) }
        }
    }

    // ---- Apps --------------------------------------------------------------------------

    private fun apps(): Template {
        val rules = app.rules.rules.value.sortedByDescending { it.on }
        if (rules.isEmpty()) return MessageTemplate.Builder("Connect Pillion to your server on the phone first.").build()
        val items = ItemList.Builder()
        rules.take(rowLimit).forEach { r ->
            items.addItem(Row.Builder().setTitle(r.name).addText(r.describe())
                .setImage(carContext.tile(R.drawable.ic_chat, if (r.on && r.readNow()) Look.GREEN else Look.SLATE))
                .setToggle(Toggle.Builder { lifecycleScope.launch { ride.toggleApp(r.key) } }.setChecked(r.on).build())
                .build())
        }
        return ListTemplate.Builder().setSingleList(items.build()).build()
    }

    // ---- Group ---------------------------------------------------------------------------

    private fun group(): Template {
        val groups = app.buddies.groups.value
        if (groups.isEmpty()) return MessageTemplate.Builder("No buddy groups. Start or join one in the Pillion app (Buddy groups).")
            .setIcon(carContext.icon(R.drawable.ic_group)).build()
        val items = ItemList.Builder()
        val fix = app.location.fix()
        groups.filter { it.share }.forEach { g ->
            val buddies = app.buddies.maps.value[g.id]?.buddies.orEmpty()
            val nearest = buddies.minByOrNull { b -> fix?.let { Buddies.distance(it.lat, it.lon, b.lat, b.lon).first } ?: 0.0 }
            items.addItem(GridItem.Builder().setTitle(if (groups.size > 1) "Map: ${g.name}" else "Group map")
                .setText(when {
                    nearest == null -> "Nobody on the road"
                    buddies.size == 1 -> "${nearest.name}, ${Buddies.near(fix, nearest, app.buddies.maps.value[g.id]?.me)}"
                    else -> "${buddies.size} on the road"
                })
                .setImage(carContext.tile(R.drawable.ic_group, Look.SLATE), GridItem.IMAGE_TYPE_LARGE)
                .setOnClickListener { screenManager.push(WhereScreen(carContext, g.id)) }.build())
        }
        groups.forEach { g ->
            val r = g.route ?: return@forEach
            val next = app.buddies.nextStop(g.id)
            val target = next?.let { ca.pillion.data.RouteStop(it.name, it.lat, it.lon) } ?: r.stops.firstOrNull() ?: return@forEach
            items.addItem(GridItem.Builder().setTitle(if (next != null) "Next stop" else "Route start")
                .setText(target.name + if (groups.size > 1) " · ${g.name}" else "")
                .setImage(carContext.tile(R.drawable.ic_route, 0xFF5B21B6.toInt()), GridItem.IMAGE_TYPE_LARGE)
                .setOnClickListener { navigate(target) }.build())
        }
        groups.forEach { g ->
            g.messages.forEach { q ->
                items.addItem(GridItem.Builder().setTitle(q.text)
                    .also { gi -> (if (groups.size > 1) g.name else if (q.position) "+ your position" else null)?.let { gi.setText(it) } }
                    .setImage(carContext.tile(if (q.sos) R.drawable.ic_warning else R.drawable.ic_group, if (q.sos) Look.RED else Look.BLUE),
                        GridItem.IMAGE_TYPE_LARGE)
                    .setOnClickListener { askQuick(g, q) }.build())
            }
        }
        return GridTemplate.Builder().setSingleList(items.build()).build()
    }

    /** Tap, then YES; S.O.S. asks twice. */
    private fun askQuick(g: BuddyGroup, q: QuickMsg) {
        val send = { lifecycleScope.launch { ride.sendQuick(g.id, q.id) }; Unit }
        val notSent = { ride.quickNotSent() }
        screenManager.push(AskScreen(carContext, g.name, ride.quickQuestion(g, q),
            yes = if (q.sos) "YES, S.O.S." else "YES, send", detail = if (q.position) "With your position" else null,
            danger = q.sos, popOnYes = !q.sos, onNo = notSent,
            onYes = {
                if (!q.sos) send()
                else screenManager.push(AskScreen(carContext, g.name, ride.quickQuestion(g, q, sure = true),
                    yes = "YES, send", danger = true, popTo = 2, onYes = send, onNo = notSent))
            }))
    }

    companion object {
        const val MESSAGES = "messages"
        const val HOME = "home"
        const val APPS = "apps"
        const val GROUP = "group"
        private val AMBER = 0xFFB45309.toInt()
    }
}

/**
 * The group map in the car: Android Auto draws the map (Pillion is a
 * points-of-interest app), with a pin and a row per buddy ("Sam · 2.4 km
 * behind on the route") and one for the route's next stop (tap: navigate).
 *
 * The car limits how often a screen may change, apart from refreshes that keep
 * the same rows. So the rows stay in the order buddies first appear, and a
 * buddy who drops off keeps their row (and last pin) until the screen closes.
 */
class WhereScreen(ctx: CarContext, private val groupId: String) : Screen(ctx) {
    private val app get() = carContext.applicationContext as App
    /** Buddies seen while this screen is open, in the order they first appeared. */
    private val seen = LinkedHashMap<String, BuddySpot>()
    private var loaded = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var job: Job? = null
            override fun onStart(owner: LifecycleOwner) {
                job = lifecycleScope.launch { app.buddies.maps.collect { if (it[groupId] != null) loaded = true; invalidate() } }
                lifecycleScope.launch { app.buddies.loadMap(groupId) }
            }
            override fun onStop(owner: LifecycleOwner) { job?.cancel() }
        })
    }

    override fun onGetTemplate(): Template {
        val g = app.buddies.group(groupId)
        val map = app.buddies.maps.value[groupId]
        val mine = map?.me
        val fix = app.location.fix()
        val here = fix?.let { it.lat to it.lon } ?: mine?.let { it.lat to it.lon }
        val live = map?.buddies.orEmpty()
        val liveIds = live.map { it.id }.toSet()
        live.sortedBy { it.name.lowercase() }.forEach { seen[it.id] = it }
        val title = g?.name ?: "Group map"
        // Every row needs a distance, so without a position there's only the list.
        if (here == null) return listTemplate(title, live)

        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_PLACE_LIST)
        }.getOrDefault(6)
        val items = ItemList.Builder()
        var rows = 0
        // The next stop once on the route; before that, the start if it's near
        // (a far one would zoom the map out past the buddies).
        val next = g?.route?.let { r ->
            app.buddies.nextStop(groupId)?.let { Triple("Next stop", ca.pillion.data.RouteStop(it.name, it.lat, it.lon), it.metres) }
                ?: r.stops.firstOrNull()?.let { s ->
                    val m = Buddies.distance(here.first, here.second, s.lat, s.lon).first
                    if (m <= START_NEAR_M) Triple("Route start", s, m) else null
                }
        }
        if (next != null) {
            val (label, stop, metres) = next
            items.addItem(Row.Builder().setTitle(label)
                .addText(distanceText(metres, "· ${stop.name}"))
                .setMetadata(place(stop.lat, stop.lon, PlaceMarker.Builder()
                    .setIcon(carContext.icon(R.drawable.ic_route), PlaceMarker.TYPE_ICON)
                    .setColor(CarColor.createCustom(ROUTE, ROUTE)).build()))
                .setOnClickListener { navigate(stop) }.build())
            rows++
        }
        if (seen.isEmpty() && rows == 0) items.setNoItemsMessage("Nobody who shows where they are is on the road right now.")
        seen.values.take((limit - rows).coerceAtLeast(0)).forEach { b ->
            val n = Buddies.nearParts(fix, b, mine)
            val gone = b.id !in liveIds
            val metres = n.metres ?: Buddies.distance(here.first, here.second, b.lat, b.lon).first
            val words = when {
                gone -> "· last seen here"
                n.metres != null -> n.words
                else -> "· ${n.words}"
            }
            items.addItem(Row.Builder().setTitle(b.name)
                .addText(distanceText(metres, words))
                .setMetadata(place(b.lat, b.lon, PlaceMarker.Builder()
                    .setLabel(initials(b.name))
                    .setColor(if (gone) CarColor.DEFAULT else colourFor(b.id)).build()))
                .build())
        }
        return PlaceListMapTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setCurrentLocationEnabled(true)
            .setOnContentRefreshListener { lifecycleScope.launch { app.buddies.loadMap(groupId) } }
            .also { if (!loaded) it.setLoading(true) else it.setItemList(items.build()) }
            .build()
    }

    /** The list, for when there's no position yet to measure from. */
    private fun listTemplate(title: String, live: List<BuddySpot>): Template {
        val items = ItemList.Builder()
        if (live.isEmpty()) items.setNoItemsMessage("Nobody who shows where they are is on the road right now.")
        live.sortedBy { it.name.lowercase() }.take(6).forEach { b ->
            items.addItem(Row.Builder().setTitle(b.name).addText(Buddies.near(null, b, null))
                .setImage(carContext.tile(R.drawable.ic_group, Look.BLUE)).build())
        }
        return ListTemplate.Builder().setSingleList(items.build()).setTitle(title).setHeaderAction(Action.BACK).build()
    }

    private fun navigate(s: ca.pillion.data.RouteStop) {
        runCatching {
            carContext.startCarApp(Intent(CarContext.ACTION_NAVIGATE, android.net.Uri.parse("geo:${s.lat},${s.lon}")))
        }.onFailure { carContext.toast("Couldn't open navigation") }
    }

    companion object {
        private val ROUTE = 0xFF5B21B6.toInt()
        private const val START_NEAR_M = 100_000.0
        private val PINS = intArrayOf(0xFF1D4ED8.toInt(), 0xFFB45309.toInt(), 0xFF047857.toInt(),
            0xFFBE123C.toInt(), 0xFF0E7490.toInt(), 0xFF7C3AED.toInt(), 0xFF4D7C0F.toInt())

        /** Same buddy, same colour. */
        fun colourFor(id: String): CarColor = PINS[Math.floorMod(id.hashCode(), PINS.size)].let { CarColor.createCustom(it, it) }

        /** Up to 3 letters for the pin: "Sam Lee" -> "SL", "Alex" -> "AL". */
        fun initials(name: String): String {
            val words = name.trim().split(' ').filter { it.isNotEmpty() }
            val s = if (words.size > 1) words.take(3).joinToString("") { it.take(1) } else name.trim().take(2)
            return s.uppercase().ifEmpty { "?" }
        }

        private fun place(lat: Double, lon: Double, marker: PlaceMarker) =
            Metadata.Builder().setPlace(Place.Builder(CarLocation.create(lat, lon)).setMarker(marker).build()).build()

        /** "2.4 km behind on the route", with the distance in the car's units. */
        private fun distanceText(metres: Double, words: String): CharSequence {
            val d = if (metres < 1000) Distance.create(Math.round(metres / 50) * 50.0, Distance.UNIT_METERS)
                    else Distance.create(Math.round(metres / 100) / 10.0, Distance.UNIT_KILOMETERS)
            return SpannableString("  $words").apply {
                setSpan(DistanceSpan.create(d), 0, 1, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            }
        }
    }
}

/**
 * The car's microphone for voice answers (Car API 5+): 16 kHz mono PCM. Read
 * returns -1 once the rider closes the microphone on the car screen.
 */
class CarMic(private val ctx: CarContext) : MicSource {
    private var rec: CarAudioRecord? = null
    @android.annotation.SuppressLint("MissingPermission")
    override fun start(): Boolean = runCatching {
        CarAudioRecord.create(ctx).also { it.startRecording(); rec = it }
        true
    }.getOrElse { android.util.Log.w("Pillion.Voice", "car mic", it); false }
    override fun read(buf: ByteArray): Int = rec?.read(buf, 0, minOf(buf.size, CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)) ?: -1
    override fun stop() { rec?.let { runCatching { it.stopRecording() } }; rec = null }
}

/**
 * A big YES / NO question ("Open the garage?", "Send S.O.S. to Sunday Ride?").
 * NO and back both mean no. [popTo]: how many screens YES closes.
 */
class AskScreen(
    ctx: CarContext,
    private val title: String,
    private val question: String,
    private val yes: String,
    private val detail: String? = null,
    private val danger: Boolean = false,
    private val popOnYes: Boolean = true,
    private val popTo: Int = 1,
    private val onYes: () -> Unit,
    private val onNo: () -> Unit,
) : Screen(ctx) {
    private val app get() = carContext.applicationContext as App
    private var answered = false

    init {
        app.speaker.say(question)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { if (!answered) onNo() }
        })
    }

    override fun onGetTemplate(): Template {
        val y = Action.Builder().setTitle(yes).setBackgroundColor(if (danger) CarColor.RED else CarColor.GREEN)
            .setFlags(Action.FLAG_PRIMARY)
            .setOnClickListener {
                answered = true
                app.speaker.stop()
                onYes()
                if (popOnYes) repeat(popTo) { screenManager.pop() }
            }.build()
        val n = Action.Builder().setTitle("NO")
            .setOnClickListener { answered = true; app.speaker.stop(); onNo(); screenManager.pop() }.build()
        return MessageTemplate.Builder(question + (detail?.let { "\n$it" } ?: ""))
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .addAction(y)
            .addAction(n)
            .build()
    }
}
