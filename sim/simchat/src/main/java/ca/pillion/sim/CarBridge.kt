package ca.pillion.sim

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * A pretend Android Auto head unit. Connects to Pillion's media service exactly the
 * way Android Auto does (browse, subscribe, tap, ▶/pause) and reports what it sees
 * to the PC hub, which draws the car screens in its console.
 */
object CarBridge {
    private val main = Handler(Looper.getMainLooper())
    private var browser: MediaBrowser? = null
    private var target = ""
    private val subscribed = mutableSetOf<String>()
    private val sentArt = mutableSetOf<String>()
    private lateinit var ctx: Context

    /** A command from the hub: {op, id?, pkg?, req}. Runs on the main thread. */
    fun command(context: Context, cmd: JSONObject) = main.post {
        ctx = context.applicationContext
        val req = cmd.optLong("req")
        val op = cmd.optString("op")
        try {
            when (op) {
                "connect" -> connect(cmd.optString("pkg", "ca.pillion.debug"), req)
                "disconnect" -> disconnect(req)
                "children" -> children(cmd.getString("id"), req)
                "play" -> play(cmd.getString("id"), req)
                "toggle" -> withBrowser(req) { b -> if (b.isPlaying) b.pause() else b.play(); ok(req, op) }
                "pause" -> withBrowser(req) { b -> b.pause(); ok(req, op) }
                // A button beside ▶ (Pillion's ✓ / ✗), by its custom action name.
                "custom" -> withBrowser(req) { b ->
                    b.sendCustomCommand(SessionCommand(cmd.getString("action"), Bundle.EMPTY), Bundle.EMPTY)
                    ok(req, op)
                }
                else -> fail(req, op, "unknown op")
            }
        } catch (e: Exception) {
            fail(req, op, e.toString())
        }
    }

    private fun connect(pkg: String, req: Long) {
        disconnect(null)
        target = pkg
        val token = SessionToken(ctx, ComponentName(pkg, "ca.pillion.car.PillionMediaService"))
        val future = MediaBrowser.Builder(ctx, token).setListener(object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int,
                                           params: androidx.media3.session.MediaLibraryService.LibraryParams?) {
                event(JSONObject().put("type", "changed").put("parent", parentId).put("count", itemCount))
            }

            override fun onMediaButtonPreferencesChanged(controller: androidx.media3.session.MediaController,
                                                         buttons: MutableList<CommandButton>) = nowPlaying(controller)

            override fun onDisconnected(controller: androidx.media3.session.MediaController) {
                event(JSONObject().put("type", "disconnected"))
                browser = null
            }
        }).buildAsync()
        future.addListener({
            try {
                val b = future.get()
                browser = b
                b.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = nowPlaying(player)
                })
                b.getLibraryRoot(null).then(req, "connect") { r ->
                    val root = r.value!!
                    nowPlaying(b)
                    val cmds = (0 until b.availableCommands.size()).map { b.availableCommands.get(it) }
                    result(req, "connect", JSONObject().put("root", root.mediaId)
                        .put("style", style(r.params?.extras))
                        .put("commands", JSONArray(cmds)))
                }
            } catch (e: Exception) {
                fail(req, "connect", "can't reach $pkg: ${e.cause ?: e}")
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    private fun disconnect(req: Long?) {
        browser?.release()
        browser = null
        subscribed.clear()
        req?.let { ok(it, "disconnect") }
    }

    private fun children(id: String, req: Long) = withBrowser(req) { b ->
        // Like Android Auto: keep listening to the lists on screen.
        if (subscribed.add(id)) b.subscribe(id, null)
        b.getChildren(id, 0, 100, null).then(req, "children") { r ->
            val items = JSONArray()
            for (item in r.value ?: emptyList()) items.put(describe(item))
            result(req, "children", JSONObject().put("id", id).put("items", items))
        }
    }

    private fun play(id: String, req: Long) = withBrowser(req) { b ->
        b.setMediaItem(MediaItem.Builder().setMediaId(id).build())
        b.prepare()
        b.play()
        ok(req, "play")
    }

    private fun nowPlaying(p: Player) {
        val m = p.mediaMetadata
        event(JSONObject().put("type", "player")
            .put("id", p.currentMediaItem?.mediaId ?: "")
            .put("title", m.title?.toString() ?: m.displayTitle?.toString() ?: "")
            .put("subtitle", (m.artist ?: m.subtitle)?.toString() ?: "")
            .put("playing", p.isPlaying)
            .put("state", p.playbackState)
            .put("buttons", JSONArray().apply {
                (p as? androidx.media3.session.MediaController)?.mediaButtonPreferences?.forEach { btn ->
                    val c = btn.sessionCommand ?: return@forEach
                    put(JSONObject().put("name", btn.displayName.toString()).put("action", c.customAction)
                        .put("slot", btn.slots.let { if (it.isEmpty) 0 else it.get(0) }).put("enabled", btn.isEnabled))
                }
            }))
    }

    private fun describe(item: MediaItem): JSONObject {
        val m = item.mediaMetadata
        val o = JSONObject().put("id", item.mediaId)
            .put("title", m.title?.toString() ?: "")
            .put("subtitle", m.subtitle?.toString() ?: m.artist?.toString() ?: "")
            .put("browsable", m.isBrowsable == true)
            .put("playable", m.isPlayable == true)
        m.extras?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE)?.let { o.put("group", it) }
        o.put("childStyle", style(m.extras))
        m.artworkData?.let { o.put("art", art(it)) }
        return o
    }

    /** Content style hints: 1 = list, 2 = grid. */
    private fun style(extras: android.os.Bundle?): JSONObject = JSONObject().apply {
        extras ?: return@apply
        if (extras.containsKey(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE))
            put("browsable", extras.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE))
        if (extras.containsKey(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE))
            put("playable", extras.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE))
    }

    /** Icons go to the hub once each, by hash. */
    private fun art(png: ByteArray): String {
        val sha = MessageDigest.getInstance("SHA-1").digest(png).joinToString("") { "%02x".format(it) }.take(16)
        if (sentArt.add(sha)) post("/car/art", JSONObject().put("sha", sha).put("png", Base64.encodeToString(png, Base64.NO_WRAP)))
        return sha
    }

    private fun withBrowser(req: Long, block: (MediaBrowser) -> Unit) {
        val b = browser ?: return fail(req, "", "not connected to Pillion")
        block(b)
    }

    private fun <T> ListenableFuture<LibraryResult<T>>.then(req: Long, op: String, ok: (LibraryResult<T>) -> Unit) =
        addListener({
            try {
                val r = get()
                if (r.resultCode != LibraryResult.RESULT_SUCCESS) fail(req, op, "result ${r.resultCode}") else ok(r)
            } catch (e: Exception) {
                fail(req, op, e.toString())
            }
        }, ContextCompat.getMainExecutor(ctx))

    private fun ok(req: Long, op: String) = result(req, op, JSONObject())
    private fun fail(req: Long, op: String, error: String) = result(req, op, JSONObject().put("error", error))
    private fun result(req: Long, op: String, body: JSONObject) = post("/car/result", body.put("req", req).put("op", op))
    private fun event(body: JSONObject) = post("/car/event", body)

    private fun post(path: String, body: JSONObject) {
        val hub = Chats.hub(ctx)
        Thread {
            try {
                Chats.http(hub + path, body)
            } catch (e: Exception) {
                Chats.note("car bridge: ${e.message}")
            }
        }.start()
    }
}
