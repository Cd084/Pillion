package ca.pillion.messages

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.core.app.RemoteInput
import ca.pillion.App
import ca.pillion.data.Answer
import ca.pillion.data.ChatLine
import ca.pillion.data.Option
import ca.pillion.data.SuggestRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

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

/**
 * Where the rider is in answering a message. Every step is a YES / NO choice:
 *
 *  ANNOUNCE "New message from Alex on WhatsApp.         YES → INTRO, NO → leave it
 *            Would you like to listen to it?"
 *  INTRO    the message, "I have 2 replies. Hear them?"   YES → first reply, NO → no reply
 *  OFFER    "Reply one: …. Send it?"                     YES → send, NO → next reply
 *  CLOSE    "Was either of those close?"                 YES → WHICH (or straight on), NO → questions
 *  WHICH    "Was the first one closer?"                  YES/NO picks the one to build on
 *  QUESTION a yes/no question from the AI                each answer → another question or new replies
 *  WAIT     the AI is working ("One moment")             NO → no reply
 *
 * After [ReplyFlow.MAX_ROUNDS] rounds of replies without a YES, it gives up.
 */
enum class Step { ANNOUNCE, INTRO, WAIT, OFFER, CLOSE, WHICH, QUESTION }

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
    val summary: String = "",    // from the AI when the new text is long
    // The YES / NO conversation with the rider (see Step).
    val step: Step = Step.INTRO,
    val stepSeq: Int = 0,        // unique per step, so a tap on an old screen does nothing
    val pick: Int = 0,           // which reply is on offer
    val round: Int = 1,          // rounds of replies so far
    val asked: Int = 0,          // questions asked this round
    val rejected: List<String> = emptyList(), // replies the rider said NO to
    val closeTo: String = "",    // the reply they said was close, to build on
    val touched: Long = 0,       // when it arrived or was last answered (elapsedRealtime), see [Waiting]
) {
    /** This round's replies, best first (at most two). */
    val replies: List<Option> get() = options.filter { !it.isQuestion }.take(2)

    /** The AI's yes/no question, when it asked one instead of replies. */
    val question: Option? get() = if (replies.isEmpty()) options.firstOrNull { it.isQuestion } else null

    val latest: String get() = lines.lastOrNull { !it.me }?.text ?: ""

    /** Everything they've sent since the rider last wrote. */
    val newText: String get() = lines.takeLastWhile { !it.me }.map { it.text.trim() }.filter { it.isNotEmpty() }
        // The same line sent twice in a row ("Hello?" "Hello?") is read once.
        .fold(listOf<String>()) { acc, t -> if (acc.lastOrNull()?.equals(t, ignoreCase = true) == true) acc else acc + t }
        .joinToString(" ") { if (it.last() in ".?!…") it else "$it." }
        .ifBlank { latest }

    val words: Int get() = newText.split(Regex("\\s+")).count { it.isNotBlank() }

    /** Long enough that a summary is offered first. */
    val isLong: Boolean get() = words > LONG_WORDS

    /** "Alex" or "Alex in Family". */
    val from: String get() = if (isGroup && title != sender) "$sender in $title" else sender

    /** Who a reply goes to: "Alex", or "the group Family". */
    val to: String get() = if (isGroup) "the group ${title.ifBlank { "chat" }}" else sender

    companion object { const val LONG_WORDS = 40 }
}



/** What a YES or NO led to. */
sealed interface Outcome {
    /** On to the next step of this conversation. */
    data class Next(val c: Conversation) : Outcome
    data class Sent(val to: String, val text: String) : Outcome
    /** Finished without sending: [say] tells the rider why. */
    data class Ended(val say: String) : Outcome
    /** The tap was on an old screen; the conversation has moved on. */
    data class Stale(val c: Conversation?) : Outcome
}

object ReplyFlow {
    /** Rounds of replies before giving up. */
    const val MAX_ROUNDS = 3
    /** Yes/no questions per round before the AI must offer replies. */
    const val MAX_QUESTIONS = 2
}

/** When a waiting message counts as read without being answered in Pillion. */
object Waiting {
    /** Nobody has touched it for the rider's time limit ([minutes]; 0 = no limit). */
    fun expired(touched: Long, now: Long, minutes: Int) = minutes > 0 && now - touched >= minutes * 60_000L

    /** The rider is in the middle of choosing a reply. */
    fun partway(step: Step) = step != Step.ANNOUNCE && step != Step.INTRO

    /** The message's own notification went away because the rider opened or
     *  cleared it, or the app saw the chat being read (here or on another device). */
    fun dealtWith(reason: Int) = when (reason) {
        NotificationListenerService.REASON_CLICK,
        NotificationListenerService.REASON_CANCEL,
        NotificationListenerService.REASON_CANCEL_ALL,
        NotificationListenerService.REASON_APP_CANCEL,
        NotificationListenerService.REASON_APP_CANCEL_ALL,
        NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED -> true
        else -> false
    }
}

/**
 * Messages waiting for an answer while riding. The notification listener puts
 * them in, the car screens walk the rider through YES / NO steps (see [Step]),
 * and a YES sends the reply.
 */
class Inbox(private val app: App, private val scope: CoroutineScope) {
    private val _items = MutableStateFlow<List<Conversation>>(emptyList())
    val items: StateFlow<List<Conversation>> = _items

    /** Fires the id of a conversation whose AI answer just came back (or failed). */
    private val _ready = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val ready = _ready.asSharedFlow()

    /** Fires the id of a conversation with a new incoming message. */
    private val _arrived = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val arrived = _arrived.asSharedFlow()

    private val jobs = mutableMapOf<String, Job>()
    private val steps = AtomicInteger(1)

    init { scope.launch { while (isActive) { delay(EXPIRE_CHECK_MS); expire() } } }

    fun get(id: String) = _items.value.firstOrNull { it.id == id }

    /** A new message arrived (or an update to a thread we already have). A new
     *  message starts the YES / NO steps over: there's more to answer now. */
    fun incoming(c: Conversation) {
        // "Read everything" skips "would you like to listen to it?".
        val first = if (app.settings.speechMode == "all") Step.INTRO else Step.ANNOUNCE
        val fresh = c.copy(step = first, stepSeq = steps.getAndIncrement(), touched = SystemClock.elapsedRealtime())
        _items.update { list -> listOf(fresh) + list.filter { it.id != c.id } }
        think(c.id) // replies get ready while the rider hears the message
        app.notifier.cancel(c.id)
        app.notifier.show(fresh)
        if (app.settings.speechMode == "announce") app.speaker.say(Speech.announce(fresh)) { app.ride.announced(c.id) }
        _arrived.tryEmit(c.id)
    }

    /** The rider pressed YES or NO on step [seq] of conversation [id]. */
    fun choose(id: String, seq: Int, yes: Boolean): Outcome {
        val c = get(id) ?: return Outcome.Ended("That message has gone.")
        if (c.stepSeq != seq) return Outcome.Stale(c)
        return when (c.step) {
            Step.ANNOUNCE -> if (yes) move(id) { it.copy(step = Step.INTRO) } else end(id, "OK.")
            Step.INTRO -> when {
                !yes -> end(id, "OK, no reply.")
                c.phase == Phase.READY -> present(id)
                else -> { if (c.phase == Phase.FAILED) think(id); move(id) { it.copy(step = Step.WAIT) } }
            }
            Step.WAIT -> when {
                !yes -> end(id, "OK, no reply.")
                c.phase == Phase.FAILED -> { think(id); move(id) { it } } // "Try again?"
                else -> Outcome.Next(c)                                   // still working
            }
            Step.OFFER -> {
                val r = c.replies.getOrNull(c.pick) ?: return present(id)
                if (yes) send(id, r.text)?.let { Outcome.Ended("Couldn't send: $it") } ?: Outcome.Sent(c.to, r.text)
                else {
                    val rejected = c.rejected + r.text
                    when {
                        c.pick + 1 < c.replies.size -> move(id) { it.copy(pick = it.pick + 1, rejected = rejected) }
                        c.round >= ReplyFlow.MAX_ROUNDS -> end(id, "I couldn't find the right reply, sorry. I've left it on your phone.")
                        else -> move(id) { it.copy(step = Step.CLOSE, rejected = rejected) }
                    }
                }
            }
            Step.CLOSE -> when {
                !yes -> refine(id, "")
                c.replies.size > 1 -> move(id) { it.copy(step = Step.WHICH) }
                else -> refine(id, c.replies.firstOrNull()?.text ?: "")
            }
            Step.WHICH -> refine(id, c.replies.getOrNull(if (yes) 0 else 1)?.text ?: "")
            Step.QUESTION -> {
                val q = c.question ?: return present(id)
                set(id) { it.copy(answers = it.answers + Answer(q.text, if (yes) "Yes" else "No"), asked = it.asked + 1) }
                think(id)
                move(id) { it.copy(step = Step.WAIT) }
            }
        }
    }

    fun dismiss(id: String) {
        jobs.remove(id)?.cancel()
        _items.update { list -> list.filter { it.id != id } }
        app.notifier.cancel(id)
    }

    /** Messages left alone for the rider's time limit count as read. */
    fun expire() {
        val now = SystemClock.elapsedRealtime()
        _items.value.filter { Waiting.expired(it.touched, now, app.settings.waitMinutes) }.forEach {
            Log.i(TAG, "time limit, counts as read: ${it.id}")
            dismiss(it.id)
        }
    }

    /** Conversation [id] was read or cleared outside Pillion. An answer the
     *  rider is in the middle of stays, unless they've [replied] there. */
    fun readElsewhere(id: String, replied: Boolean = false) {
        val c = get(id) ?: return
        if (!replied && Waiting.partway(c.step)) return
        Log.i(TAG, "${if (replied) "answered" else "read"} outside Pillion: $id")
        dismiss(id)
    }

    private fun end(id: String, say: String): Outcome { dismiss(id); return Outcome.Ended(say) }

    /** Go to the next step: [f] changes the conversation, and the step gets a new number. */
    private fun move(id: String, f: (Conversation) -> Conversation): Outcome {
        set(id) { f(it).copy(stepSeq = steps.getAndIncrement(), touched = SystemClock.elapsedRealtime()) }
        return get(id)?.let { Outcome.Next(it) } ?: Outcome.Ended("That message has gone.")
    }

    /** The AI's answer is in: offer the first reply, or ask its question. */
    private fun present(id: String): Outcome = move(id, ::presented)

    private fun presented(c: Conversation): Conversation = when {
        c.replies.isNotEmpty() -> c.copy(step = Step.OFFER, pick = 0)
        c.question != null -> c.copy(step = Step.QUESTION)
        else -> c.copy(step = Step.WAIT, phase = Phase.FAILED, error = "no replies")
    }

    /** None of this round's replies were right: ask the AI to try again,
     *  building on [closeTo] (the one that was close) if there was one. */
    private fun refine(id: String, closeTo: String): Outcome {
        set(id) { it.copy(closeTo = closeTo, round = it.round + 1, asked = 0) }
        think(id)
        return move(id) { it.copy(step = Step.WAIT) }
    }

    private fun think(id: String) {
        jobs.remove(id)?.cancel()
        set(id) { it.copy(phase = Phase.THINKING, error = null) }
        jobs[id] = scope.launch {
            val c = get(id) ?: return@launch
            val first = c.round == 1 && c.answers.isEmpty()
            // The whole conversation the phone kept, else what the notification carried.
            val kept = app.history.lines(c.id)
            val req = SuggestRequest(
                app = c.app, conversation = c.title, sender = c.sender, is_group = c.isGroup,
                messages = kept.ifEmpty { c.lines }, history = kept.isNotEmpty(), location = app.location.fix(), answers = c.answers,
                calendar = app.calendar.events(app.settings.hiddenCalendars),
                stage = if (first) "first" else "next", rejected = c.rejected, close_to = c.closeTo,
                must_reply = c.asked >= ReplyFlow.MAX_QUESTIONS,
                nav = Navigation.current(),
            )
            try {
                val s = app.server.suggest(req)
                if (s.options.isEmpty()) throw IllegalStateException(s.error ?: "no options")
                set(id) {
                    val n = it.copy(phase = Phase.READY, options = s.options, seq = it.seq + 1,
                        summary = s.summary.ifBlank { it.summary })
                    // The rider is waiting on this: go straight to the reply or question.
                    if (n.step == Step.WAIT) presented(n).copy(stepSeq = steps.getAndIncrement()) else n
                }
                Log.i(TAG, "options for $id via ${s.provider} in ${s.seconds}s")
                get(id)?.let { app.notifier.show(it) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e.message == "blocked") { dismiss(id); return@launch } // the server knows them as blocked
                Log.w(TAG, "suggest failed", e)
                set(id) { it.copy(phase = Phase.FAILED, error = e.message ?: e.javaClass.simpleName) }
                get(id)?.let { app.notifier.show(it) }
            }
            _ready.tryEmit(id)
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
        app.history.sent(c.id, text)
        scope.launch { app.server.sent(c.app, c.title, text) }
        dismiss(id)
        return null
    }

    private fun set(id: String, f: (Conversation) -> Conversation) =
        _items.update { list -> list.map { if (it.id == id) f(it) else it } }

    companion object {
        private const val TAG = "Pillion.Inbox"
        private const val EXPIRE_CHECK_MS = 30_000L
    }
}

/** Everything Pillion says, in one place. */
object Speech {
    /** "New message from Alex on WhatsApp. Would you like to listen to it?" */
    fun announce(c: Conversation): String {
        val named = c.isGroup && c.title != c.sender
        val what = "New ${if (c.isLong) "long " else ""}${if (c.isGroup && !named) "group " else ""}message"
        val who = if (named) "${c.sender} in the group ${c.title}" else c.sender
        return "$what from $who on ${c.app}. Would you like to listen to it?"
    }

    /** "Alex says: ..." (everything since the rider last wrote) */
    fun message(c: Conversation) = "${c.from} says: ${c.newText}"

    /** The message, or for a long one its summary. */
    fun lead(c: Conversation) =
        if (c.isLong && c.summary.isNotBlank()) "${c.from} sent a long message. ${c.summary}" else message(c)

    private val ORD = listOf("one", "two", "three", "four")
    private fun ord(i: Int) = ORD.getOrElse(i) { "${i + 1}" }
    private fun q(s: String) = s.trim().trimEnd('.', '?', '!') + "?"

    /** What to say for the step the conversation is on. [again] is ▶ / "Hear again":
     *  it can say more (both replies again before "was either close?"). */
    fun step(c: Conversation, again: Boolean = false): String = when (c.step) {
        Step.ANNOUNCE -> announce(c)
        Step.INTRO -> lead(c) + " " + when (c.phase) {
            Phase.THINKING -> "Getting replies. Want to hear them when they're ready?"
            Phase.FAILED -> "I couldn't get replies. Try again?"
            Phase.READY -> when (c.replies.size) {
                0 -> "I have a question first. Ready?"
                1 -> "I have a reply. Hear it?"
                else -> "I have ${c.replies.size} replies. Hear them?"
            }
        }
        // The error itself is on the screen; out loud it's just "try again?".
        Step.WAIT -> if (c.phase == Phase.FAILED) "I couldn't get replies. Try again?" else "One moment."
        Step.OFFER -> {
            val r = c.replies.getOrNull(c.pick)
            val lead = if (c.pick == 0 && c.round > 1 && !again) "New replies. " else ""
            val to = if (c.isGroup) ", to the whole group" else ""
            if (r == null) "No reply." else "${lead}Reply ${ord(c.pick)}$to: ${r.text.trim()} … Send it?"
        }
        Step.CLOSE -> {
            val all = if (again) c.replies.mapIndexed { i, r -> "Reply ${ord(i)} was: ${r.text.trim()}" }.joinToString(" … ") + " … " else ""
            all + if (c.replies.size > 1) "Was either of those close to what you want?" else "Was that close to what you want?"
        }
        Step.WHICH -> "Was the first one closer? ${c.replies.firstOrNull()?.text?.trim() ?: ""}"
        Step.QUESTION -> q(c.question?.text ?: "Is that right")
    }

    /** The question as a short screen heading. The tiles under it just say YES / NO. */
    fun screen(c: Conversation): String = when (c.step) {
        Step.ANNOUNCE -> "Listen to it?"
        Step.INTRO -> when (c.phase) {
            Phase.FAILED -> "No replies. Try again?"
            else -> if (c.replies.size == 1) "Hear the reply?" else "Hear the replies?"
        }
        Step.WAIT -> if (c.phase == Phase.FAILED) "No replies. Try again?" else "One moment…"
        Step.OFFER -> "Send reply ${c.pick + 1}${if (c.isGroup) " to the group" else ""}? ${c.replies.getOrNull(c.pick)?.label ?: ""}"
        Step.CLOSE -> if (c.replies.size > 1) "Was either close?" else "Was it close?"
        Step.WHICH -> "Was the first one closer?"
        Step.QUESTION -> q(c.question?.text ?: "")
    }
}
