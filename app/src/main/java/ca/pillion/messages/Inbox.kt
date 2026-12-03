package ca.pillion.messages

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.app.RemoteInput
import ca.pillion.App
import ca.pillion.data.Answer
import ca.pillion.data.ChatLine
import ca.pillion.data.Option
import ca.pillion.data.SuggestRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How to answer: the reply button inside the original notification. */
class ReplyHandle(val intent: PendingIntent, val inputs: Array<RemoteInput>) {
    fun send(context: Context, text: String) {
        val fill = Intent()
        val results = Bundle()
        inputs.forEach { results.putCharSequence(it.resultKey, text) }
        RemoteInput.addResultsToIntent(inputs, fill, results)
        intent.send(context, 0, fill)
    }
}

enum class Phase { THINKING, READY, FAILED }

data class Conversation(
    val id: String,              // app + conversation name
    val app: String,             // "WhatsApp", "Messages", "Slack"
    val title: String,           // conversation / group name
    val sender: String,          // who sent the newest message
    val isGroup: Boolean,
    val lines: List<ChatLine>,
    val reply: ReplyHandle?,
    val answers: List<Answer> = emptyList(),
    val phase: Phase = Phase.THINKING,
    val options: List<Option> = emptyList(),
    val error: String? = null,
    val seq: Int = 0,            // bumps each time new options arrive
) {
    val latest: String get() = lines.lastOrNull { !it.me }?.text ?: ""
}

/**
 * Messages waiting for an answer while riding. The notification listener puts
 * them in, the car screens show them, a tap sends the reply.
 */
class Inbox(private val app: App, private val scope: CoroutineScope) {
    private val _items = MutableStateFlow<List<Conversation>>(emptyList())
    val items: StateFlow<List<Conversation>> = _items

    /** Fires the id of a conversation whose options just became ready. */
    private val _ready = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val ready = _ready.asSharedFlow()

    private val jobs = mutableMapOf<String, Job>()

    fun get(id: String) = _items.value.firstOrNull { it.id == id }

    /** A new message arrived (or an update to a thread we already have). */
    fun incoming(c: Conversation) {
        _items.update { list -> listOf(c) + list.filter { it.id != c.id } }
        think(c.id)
    }

    fun answer(id: String, question: String, answer: String) {
        _items.update { list -> list.map { if (it.id == id) it.copy(answers = it.answers + Answer(question, answer)) else it } }
        think(id)
    }

    fun regenerate(id: String) = think(id)

    fun dismiss(id: String) {
        jobs.remove(id)?.cancel()
        _items.update { list -> list.filter { it.id != id } }
        app.notifier.cancel(id)
    }

    private fun think(id: String) {
        jobs.remove(id)?.cancel()
        set(id) { it.copy(phase = Phase.THINKING, error = null) }
        jobs[id] = scope.launch {
            val c = get(id) ?: return@launch
            val req = SuggestRequest(
                app = c.app, conversation = c.title, sender = c.sender, is_group = c.isGroup,
                messages = c.lines, location = app.location.fix(), answers = c.answers,
            )
            try {
                val s = app.server.suggest(req)
                if (s.options.isEmpty()) throw IllegalStateException(s.error ?: "no options")
                set(id) { it.copy(phase = Phase.READY, options = s.options, seq = it.seq + 1) }
                Log.i(TAG, "options for $id via ${s.provider} in ${s.seconds}s")
                get(id)?.let { conv ->
                    app.notifier.show(conv)
                    if (app.settings.speak) app.speaker.say(Speech.forOptions(conv))
                }
                _ready.tryEmit(id)
            } catch (e: Exception) {
                Log.w(TAG, "suggest failed", e)
                set(id) { it.copy(phase = Phase.FAILED, error = e.message ?: e.javaClass.simpleName) }
                get(id)?.let { conv ->
                    app.notifier.show(conv)
                    if (app.settings.speak) app.speaker.say("${conv.sender} says: ${conv.latest}. No reply options: ${conv.error}")
                }
            }
        }
    }

    /** Send a reply. Returns null on success, or what went wrong. */
    fun send(id: String, text: String): String? {
        val c = get(id) ?: return "Message is gone"
        if (c.reply == null) {
            // Simulated test message: nothing to send to.
            Log.i(TAG, "would send to ${c.title}: $text")
        } else {
            try {
                c.reply.send(app, text)
            } catch (e: PendingIntent.CanceledException) {
                return "${c.app} no longer accepts this reply"
            }
        }
        scope.launch { app.server.sent(c.app, c.title, text) }
        dismiss(id)
        return null
    }

    private fun set(id: String, f: (Conversation) -> Conversation) =
        _items.update { list -> list.map { if (it.id == id) f(it) else it } }

    companion object { private const val TAG = "Pillion.Inbox" }
}

object Speech {
    fun forOptions(c: Conversation): String = buildString {
        val from = if (c.isGroup && c.title != c.sender) "${c.sender} in ${c.title}" else c.sender
        append("$from on ${c.app}: ${c.latest}. ")
        c.options.forEachIndexed { i, o ->
            if (o.isQuestion) append("Option ${i + 1}, a question: ${o.text} ")
            else append("Option ${i + 1}: ${o.text} ")
        }
    }
}
