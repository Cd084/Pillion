package ca.pillion.buddies

import android.content.Context
import android.os.SystemClock
import android.util.Log
import ca.pillion.App
import ca.pillion.data.BuddyGroup
import ca.pillion.data.BuddyMsg
import ca.pillion.data.BuddySpot
import ca.pillion.data.Fix
import ca.pillion.data.GroupMap
import ca.pillion.data.GroupRoute
import ca.pillion.data.Place
import ca.pillion.data.RouteStop
import ca.pillion.data.QuickDraft
import ca.pillion.data.QuickMsg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Buddy groups: the user's groups and their quick messages, sending them, and
 * hearing the ones buddies send.
 *
 * On the road the phone waits on the server for buddy messages (a long poll),
 * so one arrives within a second or two and is read out straight away. Off
 * the road it checks every few minutes, only if the user is in a group, and
 * shows a notification instead.
 *
 * The group map: on the road the phone says where it is, every 15 seconds if
 * the user shows theirs on any group's map (otherwise once a minute, only so
 * the server can tell when buddies travel together), and fetches those maps.
 * Leaving the road takes the user off the maps straight away.
 */
class Buddies(private val app: App, private val scope: CoroutineScope) {
    private val prefs = app.getSharedPreferences("pillion_buddies", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val listSer = ListSerializer(BuddyGroup.serializer())

    private val _groups = MutableStateFlow(
        prefs.getString("groups", null)?.let { runCatching { json.decodeFromString(listSer, it) }.getOrNull() } ?: emptyList()
    )
    /** The user's groups, as last loaded (kept for no-signal moments). */
    val groups: StateFlow<List<BuddyGroup>> = _groups

    private val _alerts = MutableStateFlow<List<BuddyMsg>>(emptyList())
    /** Quick messages from buddies in the last [SHOW_MS], newest first, until dismissed. */
    val alerts: StateFlow<List<BuddyMsg>> = _alerts

    private val _arrived = MutableSharedFlow<BuddyMsg>(extraBufferCapacity = 8)
    /** A buddy's quick message arrived while on the road: say it. */
    val arrived = _arrived.asSharedFlow()

    private val _maps = MutableStateFlow<Map<String, GroupMap>>(emptyMap())
    /** Group maps by group id, as last fetched (on the road, or while a map is open). */
    val maps: StateFlow<Map<String, GroupMap>> = _maps

    private val _routes = MutableStateFlow<Map<String, GroupRoute>>(emptyMap())
    /** Groups' shared routes with their lines, as loaded. */
    val routes: StateFlow<Map<String, GroupRoute>> = _routes

    /** What was last sent, for the screens: group id, text, when (elapsed ms). */
    @Volatile var lastSent: Triple<String, String, Long>? = null

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var last: Long = prefs.getLong("last", -1)
    private var groupsLoaded = 0L

    fun start() { scope.launch { loop() }; scope.launch { whereLoop() } }

    /** On or off the road changed (or settings did): check now. */
    fun wake() { groupsLoaded = 0; wake.trySend(Unit) }

    fun group(id: String) = _groups.value.firstOrNull { it.id == id }

    suspend fun refresh() {
        runCatching { app.server.groups() }
            .onSuccess { g ->
                val before = _groups.value.associateBy { it.id }
                _groups.value = g
                prefs.edit().putString("groups", json.encodeToString(listSer, g)).apply()
                // Someone else set a new route for one of the groups: say so on the road.
                g.filter { !it.owner && it.route != null && before[it.id] != null &&
                           before[it.id]?.route?.updated != it.route.updated }.forEach { gr ->
                    if (app.active && app.settings.speak)
                        app.speaker.say("New route for ${gr.name}: ${routeText(gr.route!!)}.", add = true)
                }
                _routes.update { r -> r.filterKeys { id -> g.any { it.id == id && it.route?.updated == r[id]?.updated } } }
            }
            .onFailure { Log.w(TAG, "groups", it) }
        groupsLoaded = SystemClock.elapsedRealtime()
    }

    /** Send a quick message. Returns null when sent, or what went wrong. */
    suspend fun send(g: BuddyGroup, q: QuickMsg): String? = try {
        app.server.groupSend(g.id, q, app.location.fix())
        lastSent = Triple(g.id, q.text, SystemClock.elapsedRealtime())
        null
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(TAG, "send", e)
        e.message ?: "couldn't reach the server"
    }

    /** Start, join or change a group, leave or end one: then reload the list.
     *  Throws with the server's reason ("no group has that code"). */
    suspend fun create(name: String, messages: List<QuickDraft>, firstRide: Long? = null): BuddyGroup =
        app.server.createGroup(name, messages, firstRide).also { changed() }
    suspend fun join(code: String): BuddyGroup = app.server.joinGroup(code).also { changed() }
    suspend fun update(id: String, name: String? = null, messages: List<QuickDraft>? = null, newCode: Boolean = false,
                       firstRide: Long? = null): BuddyGroup =
        app.server.updateGroup(id, name, messages, newCode, firstRide).also { changed() }
    suspend fun end(id: String) { app.server.endGroup(id); changed() }
    /** Show me on the group's map (while on the road), and how far away buddies may be. */
    suspend fun setMine(id: String, share: Boolean? = null, mapKm: Int? = null): BuddyGroup =
        app.server.setMine(id, share, mapKm).also { changed() }

    /** Fetch one group's map now (an open map screen does this every few seconds). */
    suspend fun loadMap(id: String): GroupMap? = runCatching { app.server.groupMap(id) }
        .onSuccess { m ->
            _maps.update { it + (id to m) }
            if (m.route_updated != group(id)?.route?.updated) refresh()
            if (m.route_updated != null && _routes.value[id]?.updated != m.route_updated) loadRoute(id)
        }
        .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "map", it) }
        .getOrNull()

    /** A group's route with its line (loaded once per change). */
    suspend fun loadRoute(id: String): GroupRoute? {
        val want = group(id)?.route ?: run { _routes.update { it - id }; return null }
        _routes.value[id]?.takeIf { it.updated == want.updated }?.let { return it }
        return runCatching { app.server.groupRoute(id) }
            .onSuccess { r -> _routes.update { if (r == null) it - id else it + (id to r) } }
            .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "route", it) }
            .getOrNull()
    }

    /** The group's owner sets or removes its route. Throws with the server's reason. */
    suspend fun setRoute(id: String, name: String, stops: List<RouteStop>, avoid: List<String>): BuddyGroup =
        app.server.setRoute(id, name, stops, avoid).also { changed(); loadRoute(id) }
    suspend fun aiRoute(id: String, ask: String, start: RouteStop?): GroupRoute = app.server.aiRoute(id, ask, start)
    suspend fun clearRoute(id: String): BuddyGroup =
        app.server.clearRoute(id).also { _routes.update { m -> m - id }; changed() }
    suspend fun places(q: String): List<Place> = app.server.places(q, app.location.fix())

    /** Where the user is on a group's route: the next stop ahead (null when
     *  off the route, or not on the road). */
    fun nextStop(id: String) = _maps.value[id]?.me?.next_stop

    /** Anyone showing on a group map the user shows theirs on. */
    val sharing get() = _groups.value.any { it.share }
    suspend fun remove(id: String, who: String) { app.server.removeFromGroup(id, who); changed() }

    private suspend fun changed() { refresh(); wake.trySend(Unit) }

    fun dismiss(id: Long) = _alerts.update { list -> list.filter { it.id != id } }

    fun alert(id: Long) = _alerts.value.firstOrNull { it.id == id }

    private suspend fun loop() {
        while (scope.isActive) {
            val onRoad = app.active
            if (app.settings.serverUrl.isBlank() || app.settings.token.isBlank()) { pause(IDLE_MS); continue }
            val age = SystemClock.elapsedRealtime() - groupsLoaded
            if (groupsLoaded == 0L || age > if (onRoad) ROAD_GROUPS_MS else IDLE_GROUPS_MS) refresh()
            if (_groups.value.isEmpty()) { pause(if (onRoad) 60_000 else IDLE_MS); continue }
            try {
                val r = app.server.groupInbox(last, if (onRoad) LONG_POLL_S else 0)
                // A fresh install starts from now: nothing old is read out.
                if (last >= 0) r.messages.forEach(::deliver)
                last = r.last
                prefs.edit().putLong("last", last).apply()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "inbox", e)
                pause(15_000)
                continue
            }
            prune()
            if (!app.active) pause(IDLE_MS)
        }
    }

    private var saidWhere = 0L

    /** On the road: where the phone is, so the server can tell when buddies are
     *  travelling together (that keeps the group going) and for the group maps.
     *  Every 15 s when the user is on a group map, otherwise once a minute. */
    private suspend fun whereLoop() {
        var wasOnRoad = false
        while (scope.isActive) {
            val onRoad = app.active && _groups.value.isNotEmpty() && app.settings.serverUrl.isNotBlank()
            if (onRoad) {
                val now = SystemClock.elapsedRealtime()
                if (saidWhere == 0L || now - saidWhere >= if (sharing) MAP_MS else HERE_MS) {
                    app.location.fix()?.let { fix ->
                        saidWhere = now
                        runCatching { app.server.here(fix) }.onSuccess { Log.i(TAG, "position sent") }
                            .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "here", it) }
                    }
                }
                _groups.value.filter { it.share || it.route != null }.forEach { loadMap(it.id) }
            } else if (wasOnRoad) {
                saidWhere = 0L
                _maps.value = emptyMap()
                runCatching { app.server.gone() }.onFailure { if (it is CancellationException) throw it; Log.w(TAG, "gone", it) }
            }
            wasOnRoad = onRoad
            delay(MAP_MS)
        }
    }

    private suspend fun pause(ms: Long) { withTimeoutOrNull(ms) { wake.receive() } }

    private fun deliver(m: BuddyMsg) {
        Log.i(TAG, "quick message ${m.id} in ${m.group}")
        _alerts.update { list -> (listOf(m) + list.filter { it.id != m.id }).take(MAX_ALERTS) }
        if (app.active) _arrived.tryEmit(m) else app.notifier.buddy(m, where(m, app.location.fix()))
    }

    private fun prune() {
        val cut = System.currentTimeMillis() - SHOW_MS
        _alerts.update { list -> list.filter { it.ts >= cut } }
    }

    companion object {
        private const val TAG = "Pillion.Buddies"
        private const val LONG_POLL_S = 25
        private const val HERE_MS = 60_000L
        private const val MAP_MS = 15_000L
        private const val IDLE_MS = 3 * 60_000L
        private const val ROAD_GROUPS_MS = 2 * 60_000L
        private const val IDLE_GROUPS_MS = 15 * 60_000L
        const val SHOW_MS = 15 * 60_000L
        private const val MAX_ALERTS = 6

        /** "Sam in Sunday Ride: Stopping for fuel. Sam is 2.3 kilometres north of you." */
        fun speech(m: BuddyMsg, me: Fix?): String {
            val w = where(m, me)?.let { " ${m.from} is $it." } ?: if (m.lat != null) " Their position is on your phone." else ""
            return if (m.sos) {
                val one = "S.O.S. from ${m.from} in ${m.group}! ${m.text.trimEnd('.', '!')}.$w"
                "$one … $one"
            } else "${m.from} in ${m.group}: ${m.text.trimEnd('.', '!')}.$w"
        }

        /** Where the buddy was, from [me]: "2.3 km north of you", "right by you". */
        fun where(m: BuddyMsg, me: Fix?): String? {
            val lat = m.lat ?: return null
            val lon = m.lon ?: return null
            me ?: return null
            return describe(me.lat, me.lon, lat, lon)
        }

        /** A buddy on the map, from [me], for a screen: "2.4 km behind", "800 m
         *  north", "right by you"; with ", 3 min ago" when it's old. Ahead or
         *  behind when the user is moving, otherwise a compass direction. */
        fun near(me: Fix?, b: BuddySpot, mine: BuddySpot? = null): String {
            val n = nearParts(me, b, mine)
            return n.metres?.let { "${dist(it)} ${n.words}" } ?: n.words
        }

        /** [near] in two parts, for the car map: a distance it shows in the car's
         *  units, and the words after it ("behind on the route"). No distance
         *  for "off the route" and "right by you". */
        data class Near(val metres: Double?, val words: String)

        fun nearParts(me: Fix?, b: BuddySpot, mine: BuddySpot? = null): Near {
            val ago = if (b.age >= 90) ", ${b.age / 60} min ago" else ""
            // On a group route: ahead or behind along it, or off it.
            if (mine?.along_m != null && b.along_m != null && !mine.off_route) {
                if (b.off_route) return Near(null, "off the route$ago")
                val d = b.along_m - mine.along_m
                if (abs(d) < 150) return Near(null, "right by you$ago")
                return Near(abs(d), "${if (d > 0) "ahead" else "behind"} on the route$ago")
            }
            me ?: return Near(null, if (b.off_route) "off the route$ago" else "on the road$ago")
            val (metres, bearing) = distance(me.lat, me.lon, b.lat, b.lon)
            if (metres < 150) return Near(null, "right by you$ago")
            val heading = me.bearing?.takeIf { (me.speed_mps ?: 0.0) >= 3.0 }
            val dir = if (heading != null) {
                val turn = (bearing - heading + 540) % 360 - 180
                when {
                    abs(turn) <= 45 -> "ahead"
                    abs(turn) >= 135 -> "behind"
                    turn > 0 -> "to your right"
                    else -> "to your left"
                }
            } else compass(bearing)
            return Near(metres, "$dir$ago")
        }

        private fun dist(metres: Double) = when {
            metres < 1000 -> "${(metres / 50).roundToInt() * 50} m"
            metres < 10_000 -> "${"%.1f".format(metres / 1000)} km"
            else -> "${(metres / 1000).roundToInt()} km"
        }

        /** "3 stops, 412 km, about 5 hours" (for screens; speech reads it fine). */
        fun routeText(r: GroupRoute): String {
            val parts = mutableListOf("${r.stops.size} stops")
            r.distance_m?.let { parts += dist(it) }
            r.duration_s?.let { s ->
                val m = (s / 60).roundToInt()
                parts += if (m >= 60) "about ${m / 60} h${if (m % 60 >= 1) " ${m % 60} min" else ""}" else "about $m min"
            }
            return parts.joinToString(", ")
        }

        /** "Avoids highways and tolls", or "" */
        fun avoidText(r: GroupRoute): String {
            val words = mapOf("highways" to "highways", "tolls" to "tolls", "ferries" to "ferries")
            val a = r.avoid.mapNotNull { words[it] }
            if (a.isEmpty()) return ""
            if (r.avoid_ignored == true) return "Couldn't avoid ${a.joinToString(" and ")} (the main route service was down)"
            return "Avoids " + (if (a.size > 1) a.dropLast(1).joinToString(", ") + " and " + a.last() else a[0]) +
                (if ("highways" in r.avoid && r.has_highway == true) " where it can" else "")
        }

        /** Metres and compass bearing (degrees) from one point to another. */
        fun distance(myLat: Double, myLon: Double, lat: Double, lon: Double): Pair<Double, Double> {
            val r = 6_371_000.0
            val p1 = Math.toRadians(myLat); val p2 = Math.toRadians(lat)
            val dp = p2 - p1; val dl = Math.toRadians(lon - myLon)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            val metres = 2 * r * atan2(sqrt(a), sqrt(1 - a))
            val bearing = (Math.toDegrees(atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))) + 360) % 360
            return metres to bearing
        }

        private fun compass(bearing: Double) =
            listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")[
                ((bearing + 22.5) / 45).toInt() % 8]

        fun describe(myLat: Double, myLon: Double, lat: Double, lon: Double): String {
            val r = 6_371_000.0
            val p1 = Math.toRadians(myLat); val p2 = Math.toRadians(lat)
            val dp = p2 - p1; val dl = Math.toRadians(lon - myLon)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            val metres = 2 * r * atan2(sqrt(a), sqrt(1 - a))
            if (metres < 150) return "right by you"
            val bearing = (Math.toDegrees(atan2(sin(dl) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl))) + 360) % 360
            val dir = listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")[
                ((bearing + 22.5) / 45).toInt() % 8]
            val dist = when {
                metres < 1000 -> "${(metres / 50).roundToInt() * 50} metres"
                metres < 10_000 -> "${"%.1f".format(metres / 1000)} kilometres"
                else -> "${(metres / 1000).roundToInt()} kilometres"
            }
            return "$dist $dir of you"
        }
    }
}
