package ca.pillion.sim

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "PillionSim"
private const val CHANNEL = "chats"
private const val KEY_REPLY = "reply_text"

/** One line of a fake conversation. */
data class Line(val from: String?, val text: String, val ts: Long) // from == null: me

/** A fake conversation, as the PC hub describes it. */
class Conv(val id: String, var title: String, var group: Boolean) {
    val lines = mutableListOf<Line>()
}

/** Everything Sim Chat knows. Lives as long as the process. */
object Chats {
    val convs = linkedMapOf<String, Conv>()
    @Volatile var status = "not started"
    var log = ArrayDeque<String>()

    fun note(s: String) {
        Log.i(TAG, s)
        synchronized(log) { log.addFirst(s); while (log.size > 30) log.removeLast() }
    }

    fun hub(ctx: Context) = ctx.getSharedPreferences("sim", Context.MODE_PRIVATE)
        .getString("hub", "http://10.0.2.2:8790")!!.trimEnd('/')

    fun setHub(ctx: Context, url: String) =
        ctx.getSharedPreferences("sim", Context.MODE_PRIVATE).edit().putString("hub", url.trim()).apply()

    fun channel(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Chats", NotificationManager.IMPORTANCE_HIGH))
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("hub", "Hub connection", NotificationManager.IMPORTANCE_MIN))
    }

    /** Post (or re-post) a conversation's notification, the way real chat apps do. */
    fun post(ctx: Context, c: Conv, alert: Boolean) {
        val me = Person.Builder().setName("Me").setKey("me").build()
        val style = NotificationCompat.MessagingStyle(me)
            .setGroupConversation(c.group)
        if (c.group) style.conversationTitle = c.title
        for (l in c.lines.takeLast(10)) {
            val who = l.from?.let { Person.Builder().setName(it).setKey(it).build() }
            style.addMessage(NotificationCompat.MessagingStyle.Message(l.text, l.ts, who))
        }
        val nid = c.id.hashCode()
        val replyIntent = PendingIntent.getBroadcast(ctx, nid,
            Intent(ctx, ReplyReceiver::class.java).putExtra("conv", c.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        val reply = NotificationCompat.Action.Builder(android.R.drawable.ic_menu_send, "Reply", replyIntent)
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Reply").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        val read = NotificationCompat.Action.Builder(android.R.drawable.checkbox_on_background, "Mark as read",
            PendingIntent.getBroadcast(ctx, nid + 1,
                Intent(ctx, ReplyReceiver::class.java).putExtra("conv", c.id).putExtra("read", true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .addAction(reply)
            .addAction(read)
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(false)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(nid, n)
        } catch (e: SecurityException) {
            note("no notification permission")
        }
    }

    fun clear(ctx: Context, id: String) {
        convs.remove(id)
        NotificationManagerCompat.from(ctx).cancel(id.hashCode())
    }

    /** Tiny JSON-over-HTTP helper. */
    fun http(url: String, body: JSONObject? = null, timeoutMs: Int = 10_000): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = timeoutMs
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        try {
            if (c.responseCode >= 400) throw RuntimeException("HTTP ${c.responseCode}")
            val text = c.inputStream.bufferedReader().readText()
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            c.disconnect()
        }
    }
}

/** Long-polls the PC hub for messages to "receive", and keeps running in the background. */
class HubService : Service() {
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Chats.channel(this)
        val n = NotificationCompat.Builder(this, "hub")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Sim Chat is listening to the PC")
            .setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!running) {
            running = true
            Thread(::loop, "hub-poll").start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun loop() {
        var since = -1L
        while (running) {
            val hub = Chats.hub(this)
            try {
                val r = Chats.http("$hub/chat/poll?since=$since&wait=25", timeoutMs = 35_000)
                if (since < 0) Chats.note("connected to $hub")
                Chats.status = "connected to $hub"
                since = r.optLong("seq", since)
                val events = r.optJSONArray("events") ?: continue
                for (i in 0 until events.length()) handle(events.getJSONObject(i))
            } catch (e: Exception) {
                Chats.status = "can't reach $hub (${e.message})"
                since = -1
                Thread.sleep(3_000)
            }
        }
    }

    private fun handle(e: JSONObject) {
        if (e.optString("type") == "car") {
            CarBridge.command(this, e)
            return
        }
        val id = e.getString("conv")
        when (e.optString("type")) {
            "message" -> {
                val c = Chats.convs.getOrPut(id) { Conv(id, e.optString("title", id), e.optBoolean("group")) }
                c.title = e.optString("title", c.title)
                c.group = e.optBoolean("group", c.group)
                val from = if (e.optBoolean("me")) null else e.optString("from", c.title)
                c.lines += Line(from, e.getString("text"), e.optLong("ts", System.currentTimeMillis()))
                Chats.note("${from ?: "me"} → ${c.title}: ${e.getString("text")}")
                Chats.post(this, c, alert = from != null)
            }
            "clear" -> Chats.clear(this, id)
        }
    }
}

/** The notification's Reply button: whoever pressed it (Pillion, a watch, the user) lands here. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("conv") ?: return
        val c = Chats.convs[id]
        if (intent.getBooleanExtra("read", false)) {
            Chats.note("marked read: $id")
            send(ctx, JSONObject().put("conv", id).put("read", true))
            return
        }
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString() ?: return
        Chats.note("reply to ${c?.title ?: id}: $text")
        if (c != null) {
            c.lines += Line(null, text, System.currentTimeMillis())
            Chats.post(ctx, c, alert = false) // real apps re-post with the reply in the thread
        }
        send(ctx, JSONObject().put("conv", id).put("text", text))
    }

    private fun send(ctx: Context, body: JSONObject) {
        val hub = Chats.hub(ctx)
        val pending = goAsync()
        Thread {
            try {
                Chats.http("$hub/chat/reply", body)
            } catch (e: Exception) {
                Chats.note("couldn't tell the hub: ${e.message}")
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/** A bare screen: the hub address, status and a log. `--es hub URL` sets the address. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var log: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra("hub")?.let { Chats.setHub(this, it) }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val hub = EditText(this).apply { setText(Chats.hub(this@MainActivity)); setSingleLine() }
        val save = Button(this).apply {
            text = "Save and connect"
            setOnClickListener { Chats.setHub(this@MainActivity, hub.text.toString()); start() }
        }
        status = TextView(this)
        log = TextView(this).apply { setPadding(0, pad, 0, 0) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 3, pad, pad)
            addView(TextView(context).apply { text = "Sim Chat: fake messages from the PC test rig"; textSize = 18f })
            addView(TextView(context).apply { text = "Hub address" ; setPadding(0, pad, 0, 0) })
            addView(hub); addView(save); addView(status); addView(log)
        })
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        start()
    }

    private fun start() = startForegroundService(Intent(this, HubService::class.java))

    private val tick = object : Runnable {
        override fun run() {
            status.text = Chats.status
            log.text = synchronized(Chats.log) { Chats.log.joinToString("\n") }
            status.postDelayed(this, 1_000)
        }
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        status.removeCallbacks(tick)
        super.onPause()
    }
}
