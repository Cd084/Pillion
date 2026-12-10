package ca.pillion.messages

import android.content.Context
import android.util.Log
import ca.pillion.data.AppRules
import ca.pillion.data.ChatLine
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.Executors

/** One conversation as the phone has seen it. */
@Serializable
data class Kept(val pkg: String, val group: Boolean, val lines: List<ChatLine>)

/**
 * Every conversation Pillion has seen, kept on the phone for the hours the
 * rider set per app, so the AI gets the whole back-and-forth and not only the
 * few unread messages a notification carries. Recorded whether or not the
 * rider is riding. Nothing here leaves the phone except the one conversation
 * being answered, sent with the reply request.
 */
class History(dir: File, private val keepFor: (pkg: String) -> Int) {
    constructor(context: Context, rules: AppRules) :
        this(context.filesDir, { pkg -> rules.ruleFor(pkg)?.keep_hours ?: DEFAULT_HOURS })

    private val file = File(dir, "history.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val serializer = MapSerializer(String.serializer(), Kept.serializer())
    private val writer = Executors.newSingleThreadExecutor()
    private val threads: MutableMap<String, Kept> = load()
    /** When Pillion last sent a reply in each conversation. */
    private val sentAt = mutableMapOf<String, Long>()

    private fun load(): MutableMap<String, Kept> = runCatching {
        if (file.exists()) json.decodeFromString(serializer, file.readText()).toMutableMap() else null
    }.onFailure { Log.w(TAG, "could not read history", it) }.getOrNull() ?: mutableMapOf()

    /** Hours to keep this app's messages (0 = none). */
    fun keepHours(pkg: String): Int = keepFor(pkg)

    /** A notification for conversation [id] carried these [lines]: keep the new ones. */
    @Synchronized
    fun record(id: String, pkg: String, group: Boolean, lines: List<ChatLine>) {
        if (keepHours(pkg) <= 0) { if (threads.remove(id) != null) save(); return }
        val old = threads[id]?.lines ?: emptyList()
        val added = lines.filter { it.text.isNotBlank() && !known(old, it) }
        if (added.isEmpty() && threads[id]?.group == group) return
        threads[id] = Kept(pkg, group, (old + added).sortedBy { it.ts }.takeLast(MAX_LINES))
        prune()
        save()
    }

    /** Pillion just sent [text] in conversation [id]. */
    @Synchronized
    fun sent(id: String, text: String) {
        val now = System.currentTimeMillis()
        sentAt[id] = now
        val k = threads[id] ?: return
        threads[id] = k.copy(lines = (k.lines + ChatLine("me", text, now, me = true)).takeLast(MAX_LINES))
        save()
    }

    /**
     * The app took its notification away without Pillion answering: the rider
     * most likely read the chat on the phone, and may have replied there.
     * Their reply never shows up in a notification, so mark the spot.
     */
    @Synchronized
    fun readOnPhone(id: String) {
        val k = threads[id] ?: return
        val now = System.currentTimeMillis()
        if (now - (sentAt[id] ?: 0) < SENT_GRACE_MS) return // that was Pillion's own reply
        val last = k.lines.lastOrNull() ?: return
        if (last.gap || last.me) return
        threads[id] = k.copy(lines = k.lines + ChatLine("", "", now, gap = true))
        Log.i(TAG, "read on the phone: $id")
        save()
    }

    /** Everything kept for conversation [id], oldest first (empty if nothing). */
    @Synchronized
    fun lines(id: String): List<ChatLine> {
        prune()
        return threads[id]?.lines?.dropWhile { it.gap } ?: emptyList()
    }

    @Synchronized
    fun isGroup(id: String): Boolean = threads[id]?.group == true

    /** Forget everything (the rider asked). */
    @Synchronized
    fun clear() { threads.clear(); save() }

    private fun known(old: List<ChatLine>, l: ChatLine): Boolean = old.any { o ->
        o.sender == l.sender && o.text == l.text && o.me == l.me &&
            // The same message: same time, or (for our own replies, which the app
            // shows again with its own time) close enough.
            (o.ts == l.ts || kotlin.math.abs(o.ts - l.ts) < if (l.me) ECHO_MS else REPOST_MS)
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        val iter = threads.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val cut = now - keepHours(e.value.pkg) * 3_600_000L
            val lines = e.value.lines.filter { l -> l.ts >= cut }
            if (lines.none { l -> !l.gap }) iter.remove()
            else if (lines.size != e.value.lines.size) e.setValue(e.value.copy(lines = lines))
        }
    }

    private fun save() {
        val text = json.encodeToString(serializer, threads.toMap())
        writer.execute {
            runCatching {
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            }.onFailure { Log.w(TAG, "could not save history", it) }
        }
    }

    companion object {
        private const val TAG = "Pillion.History"
        const val DEFAULT_HOURS = 24
        private const val MAX_LINES = 400
        private const val ECHO_MS = 5 * 60_000L
        private const val REPOST_MS = 2 * 60_000L
        private const val SENT_GRACE_MS = 60_000L
    }
}
