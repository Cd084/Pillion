package ca.pillion.ride

import android.os.SystemClock
import android.util.Log
import ca.pillion.App
import ca.pillion.buddies.Buddies
import ca.pillion.data.BuddyGroup
import ca.pillion.data.HaButton
import ca.pillion.data.QuickMsg
import ca.pillion.messages.Conversation
import ca.pillion.messages.Outcome
import ca.pillion.messages.Speech
import ca.pillion.messages.Step
import ca.pillion.messages.Waiting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * What Pillion is saying or asking right now. [speech] is said when it's shown;
 * "Say it again" says [again] (or [speech]). [conv] and [seq] are the
 * conversation step it asks about.
 */
data class Card(
    val id: String, val title: String, val subtitle: String, val speech: String?,
    val again: String? = null, val conv: String? = null, val seq: Int = 0,
)

/**
 * The riding side of Pillion, shared by every screen: Android Auto's tiles
 * and the phone's riding screen show the same question and answer it the same
 * way, and only this class speaks it. Also the Home Assistant buttons and the
 * app switches, which both screens offer.
 */
class Ride(private val app: App, private val scope: CoroutineScope) {
    private val _card = MutableStateFlow(Card("idle", "Pillion", "No messages waiting", null))
    /** The question (or result) on show. */
    val card: StateFlow<Card> = _card
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking

    private val _buttons = MutableStateFlow<List<HaButton>>(emptyList())
    /** Home Assistant buttons, as last loaded. */
    val buttons: StateFlow<List<HaButton>> = _buttons
    private val _buttonsError = MutableStateFlow<String?>(null)
    val buttonsError: StateFlow<String?> = _buttonsError
    /** Bumps when a just-pressed button's guard ends (see [recentlyPressed]). */
    val guardEnded = MutableStateFlow(0)
    private val pressedAt = HashMap<String, Long>()
    private var follow: Job? = null

    init {
        // A new message goes on show (silently: the inbox has announced it),
        // unless the rider is busy answering another one.
        scope.launch {
            app.inbox.arrived.collect { id ->
                val c = app.inbox.get(id) ?: return@collect
                if (!busyElsewhere(id)) show(flowCard(c), speak = false)
                // Riding with the phone but the riding screen is hidden: bring it up.
                if (app.phoneRide.value && !app.rideScreenShowing) app.notifier.popUp(c)
            }
        }
        // The AI answered: say it if the rider is waiting on it, or if it's the
        // newest message and nothing else is going on.
        scope.launch {
            app.inbox.ready.collect { id ->
                val c = app.inbox.get(id) ?: return@collect
                val cur = _card.value
                when {
                    cur.conv == id && (cur.seq != c.stepSeq || c.step == Step.INTRO || c.step == Step.WAIT) -> show(flowCard(c))
                    !busyElsewhere(id) && c.step == Step.INTRO && app.inbox.items.value.firstOrNull()?.id == id -> show(flowCard(c))
                }
            }
        }
        // A buddy's quick message: said straight away, over whatever was being said.
        scope.launch {
            app.buddies.arrived.collect { m ->
                say(Buddies.speech(m, app.location.fix()))
                if (app.phoneRide.value && !app.rideScreenShowing && m.sos) app.notifier.buddy(m, null)
            }
        }
        // A conversation that's gone (sent elsewhere, dismissed) leaves the screen.
        scope.launch {
            app.inbox.items.collect { list ->
                val cur = _card.value
                if (cur.conv != null && list.none { it.id == cur.conv }) show(idle(), speak = false)
            }
        }
    }

    // ---- showing and speaking ------------------------------------------------

    fun show(c: Card, speak: Boolean = true) {
        if (c !== _card.value) app.voice.cancel()
        _card.value = c
        if (speak) say(c.speech) else { _speaking.value = false }
    }

    private fun say(text: String?) {
        if (text == null || !app.settings.speak) { _speaking.value = false; return }
        app.voice.cancel()
        _speaking.value = true
        val shown = _card.value
        app.speaker.say(text) { if (_card.value === shown) { _speaking.value = false; listenFor(shown) } }
    }

    // ---- voice answers -------------------------------------------------------

    /** Listening for a spoken YES / NO (see [Voice]). */
    val listening: StateFlow<Boolean> get() = app.voice.listening

    /** "New message from Alex… would you like to listen to it?" has been said
     *  (by the inbox): listen for the answer if that message is on show. */
    fun announced(id: String) {
        val cur = _card.value
        if (cur.conv == id) listenFor(cur)
    }

    /** After a YES / NO question has been said: listen for the answer, if the
     *  rider turned voice answers on. Unclear words get one "Say yes or no." */
    private fun listenFor(card: Card, retry: Boolean = true) {
        if (!app.settings.voiceAnswers || !app.active) return
        val c = card.conv?.let { app.inbox.get(it) } ?: return
        if (c.step == Step.WAIT || c.stepSeq != card.seq) return
        app.voice.listen { heard, text ->
            if (_card.value !== card) return@listen
            when (heard) {
                Heard.YES -> answer(true)
                Heard.NO -> answer(false)
                Heard.AGAIN -> again()
                null -> if (text.isNotBlank() && retry) {
                    _speaking.value = true
                    app.speaker.say("Say yes or no.") { if (_card.value === card) { _speaking.value = false; listenFor(card, retry = false) } }
                }
            }
        }
    }

    /** "Say it again" / ▶: the question again, in full (or the newest message). */
    fun again() {
        val c = _card.value
        if (c.speech == null && c.again == null) show(idle()) else say(c.again ?: c.speech)
    }

    fun stop() { app.speaker.stop(); app.voice.cancel(); _speaking.value = false }

    /** What's on show when nothing else is: the newest message, or that there's none. */
    fun idle(): Card {
        val c = app.inbox.items.value.firstOrNull()
            ?: return Card("idle", "Pillion", "No messages waiting", "No messages waiting.")
        return flowCard(c)
    }

    /** The rider is partway through answering a different message. */
    private fun busyElsewhere(id: String): Boolean {
        val other = _card.value.conv?.takeIf { it != id } ?: return false
        val c = app.inbox.get(other) ?: return false
        return Waiting.partway(c.step)
    }

    // ---- the YES / NO steps ----------------------------------------------------

    /** The card for the step [c] is on. */
    fun flowCard(c: Conversation, prefix: String = "", again: Boolean = false): Card {
        val title = Speech.screen(c)
        val full = Speech.step(c, again = true)
        return Card("step:${c.stepSeq}:${c.id}", "${c.from}: $title", detail(c),
            prefix + if (again) full else Speech.step(c), again = full, conv = c.id, seq = c.stepSeq)
    }

    /** The words under the question: the message, or the reply on offer. */
    fun detail(c: Conversation): String = when (c.step) {
        Step.INTRO -> c.newText.take(300)
        Step.OFFER -> c.replies.getOrNull(c.pick)?.text ?: ""
        Step.WHICH -> c.replies.firstOrNull()?.text ?: ""
        else -> "${c.from} · ${c.app}"
    }

    /** YES or NO to step [seq] of conversation [id] (a tile or button for that step). */
    fun choose(id: String, seq: Int, yes: Boolean) = show(outcome(app.inbox.choose(id, seq, yes)))

    /** YES or NO to whatever is on show. */
    fun answer(yes: Boolean) {
        val cur = _card.value
        val id = cur.conv ?: return show(idle())
        choose(id, cur.seq, yes)
    }

    /** Say conversation [id]'s question again, in full. */
    fun replay(id: String) {
        val c = app.inbox.get(id) ?: return show(gone())
        show(flowCard(c, again = true))
    }

    /** A long message: read all of it, not the summary. */
    fun readAll(id: String) {
        val c = app.inbox.get(id) ?: return show(gone())
        show(flowCard(c).copy(speech = Speech.message(c) + " " + Speech.step(c).substringAfter(Speech.lead(c)).trim()))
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

    private fun gone() = Card("gone", "Dealt with", "This message has gone", null)

    // ---- Home Assistant ------------------------------------------------------------

    suspend fun loadButtons() {
        runCatching { app.server.buttons() }
            .onSuccess { _buttons.value = it; _buttonsError.value = null }
            .onFailure { Log.w(TAG, "buttons", it); _buttonsError.value = it.message ?: "Can't reach Home Assistant" }
    }

    /** Pressed in the last minute: a YES/NO page only shows its state, so the
     *  opposite ("YES, close") never sits where the rider just tapped "YES, open". */
    fun recentlyPressed(id: String) = SystemClock.elapsedRealtime() - (pressedAt[id] ?: 0) < PRESS_GUARD_MS

    /** A tap on a button that doesn't ask first: do it now (or say its state). */
    suspend fun tapButton(id: String) {
        val b = fresh(id) ?: return show(unreachable())
        if (b.action == null || b.confirm) show(Card("ha:$id", b.label, "Is ${b.state}", "${b.label} is ${b.state}."))
        else press(b)
    }

    /** YES on "open the garage?": only do what the rider said YES to, even if things moved since. */
    suspend fun pressIf(id: String, service: String) {
        val b = fresh(id) ?: return show(unreachable())
        if (b.action?.service != service) show(Card("ha:$id", b.label, "Already ${b.state}", "${b.label} is already ${b.state}."))
        else press(b)
    }

    fun leave(id: String) = show(Card("ha:$id", "Left alone", _buttons.value.firstOrNull { it.id == id }?.label ?: "", "OK."))

    private suspend fun fresh(id: String): HaButton? {
        loadButtons()
        return _buttons.value.firstOrNull { it.id == id }
    }

    private suspend fun press(b: HaButton) {
        try {
            val now = app.server.press(b)
            pressedAt[b.id] = SystemClock.elapsedRealtime()
            _buttons.value = _buttons.value.map { if (it.id == now.id) now else it }
            followUp()
            show(Card("ha:${b.id}", now.label, now.state.replaceFirstChar { it.uppercase() }, "${now.label}: ${now.state}."))
        } catch (e: Exception) {
            show(Card("ha:${b.id}", b.label, "Failed: ${e.message}", "${b.label} failed."))
        }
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
                if (i >= 2 && _buttons.value.none { it.state.endsWith("ing") }) break
            }
            guardEnded.value++
        }
    }

    private fun unreachable() = Card("ha", "Can't reach Home Assistant", "", "Can't reach Home Assistant.")

    // ---- buddy groups ------------------------------------------------------------------

    /** "Send Stopping for fuel to Sunday Ride?" (and for S.O.S., "Are you sure?"). */
    fun quickQuestion(g: BuddyGroup, q: QuickMsg, sure: Boolean = false): String = when {
        q.sos && sure -> "Are you sure? Everyone in ${g.name} gets an S.O.S. with your position."
        q.sos -> "Send S.O.S. to ${g.name}?"
        else -> "Send \"${q.text}\" to ${g.name}?"
    }

    /** YES (twice for S.O.S.) to a quick message: send it. */
    suspend fun sendQuick(groupId: String, msgId: String) {
        val g = app.buddies.group(groupId)
        val q = g?.messages?.firstOrNull { it.id == msgId }
        if (g == null || q == null) return show(Card("quick", "That's changed", "The group's messages changed", "That message has changed."))
        val err = app.buddies.send(g, q)
        show(if (err == null) Card("quick-sent", "Sent to ${g.name}", q.text, "Sent to ${g.name}.")
             else Card("quick", "Couldn't send", err, "Couldn't send it. $err"))
    }

    fun quickNotSent() = show(Card("quick", "Not sent", "", "OK, not sent."))

    /** Say a buddy's quick message again. */
    fun buddyAgain(id: Long) {
        val m = app.buddies.alert(id) ?: return
        say(Buddies.speech(m, app.location.fix()))
    }

    // ---- apps ----------------------------------------------------------------------------

    /** Turn an app's messages on or off. */
    suspend fun toggleApp(key: String) {
        val r = app.rules.rules.value.firstOrNull { it.key == key } ?: return
        try {
            app.server.setApp(r.key, !r.on)
            val now = if (r.on) "off" else "on"
            show(Card("app:$key", "${r.name} $now", if (r.on) "Its messages won't be read" else "Its messages will be read", "${r.name} $now."))
        } catch (e: Exception) {
            show(Card("app:$key", r.name, "Couldn't change: ${e.message}", "Couldn't change ${r.name}."))
        }
    }

    companion object {
        private const val TAG = "Pillion.Ride"
        private const val PRESS_GUARD_MS = 60_000L
    }
}
