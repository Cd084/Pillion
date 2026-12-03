package ca.pillion.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ca.pillion.App
import ca.pillion.R
import ca.pillion.data.HaButton
import ca.pillion.data.Option
import ca.pillion.messages.Phase
import ca.pillion.messages.Speech
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Screen.app get() = carContext.applicationContext as App

private fun Screen.listLimit(fallback: Int = 6): Int =
    if (carContext.carAppApiLevel >= 2)
        carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
    else fallback

/** Where tapping a message goes: the Read / Reply choice, or (in "read
 *  everything" mode) straight to the options. */
fun Screen.screenFor(id: String): Screen =
    if (app.settings.speechMode == "all") OptionsScreen(carContext, id) else NewMessageScreen(carContext, id)

private fun Screen.redrawWhenInboxChanges() {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) { app.inbox.items.collect { invalidate() } }
    }
}

/** Home: Messages first, then the Home Assistant buttons. */
class HomeScreen(ctx: CarContext) : Screen(ctx) {
    private var buttons: List<HaButton>? = null
    private var error: String? = null

    init {
        redrawWhenInboxChanges()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { app.rules.rules.collect { invalidate() } }
        }
        // Refresh button states while this screen is showing.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) { load(); delay(30_000) }
            }
        }
    }

    private suspend fun load() {
        try {
            val b = app.server.buttons()
            error = null
            if (b != buttons) { buttons = b; invalidate() }
        } catch (e: Exception) {
            if (error == null || buttons == null) { error = e.message ?: "Can't reach the Pillion server"; invalidate() }
        }
    }

    override fun onGetTemplate(): Template {
        val waiting = app.inbox.items.value
        val items = ItemList.Builder()
        items.addItem(
            GridItem.Builder()
                .setTitle("Messages")
                .setText(if (waiting.isEmpty()) "None waiting" else "${waiting.size} waiting")
                .setImage(carContext.icon(R.drawable.ic_chat))
                .setOnClickListener {
                    val list = app.inbox.items.value
                    if (list.size == 1) screenManager.push(screenFor(list[0].id))
                    else screenManager.push(MessagesScreen(carContext))
                }
                .build()
        )
        val quiet = app.rules.rules.value.count { !it.readNow() }
        items.addItem(
            GridItem.Builder()
                .setTitle("Apps")
                .setText(if (quiet == 0) "All reading" else "$quiet quiet")
                .setImage(carContext.icon(R.drawable.ic_apps))
                .setOnClickListener { screenManager.push(AppsScreen(carContext)) }
                .build()
        )
        val bs = buttons
        if (bs == null && error != null) {
            items.addItem(GridItem.Builder().setTitle("Home").setText(error!!.take(40))
                .setImage(carContext.icon(R.drawable.ic_repeat))
                .setOnClickListener { lifecycleScope.launch { error = null; invalidate(); load() } }.build())
        }
        bs?.forEach { b ->
            val text = buildString {
                append(b.state.replaceFirstChar { it.uppercase() })
                b.action?.let { append(" · tap: ${it.label.lowercase()}") }
            }
            items.addItem(
                GridItem.Builder()
                    .setTitle(b.label)
                    .setText(text)
                    .setImage(carContext.icon(iconFor(b)))
                    .setOnClickListener { tap(b) }
                    .build()
            )
        }
        return GridTemplate.Builder()
            .setTitle("Pillion")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(items.build())
            .build()
    }

    private fun iconFor(b: HaButton) = when (b.entity_id.substringBefore('.')) {
        "cover" -> R.drawable.ic_garage
        "light" -> R.drawable.ic_light
        "lock" -> R.drawable.ic_lock
        "script", "scene", "button" -> R.drawable.ic_play
        else -> if ("light" in b.entity_id || "lamp" in b.entity_id) R.drawable.ic_light else R.drawable.ic_power
    }

    private fun tap(b: HaButton) {
        val action = b.action ?: run { carContext.toast("${b.label} is ${b.state}"); return }
        if (b.confirm) {
            screenManager.push(ConfirmScreen(carContext, b.label, "${action.label} ${b.label}?",
                "${action.label} ${b.label}?") {
                screenManager.pop()
                press(b)
            })
        } else press(b)
    }

    private fun press(b: HaButton) {
        lifecycleScope.launch {
            try {
                val now = app.server.press(b)
                carContext.toast("${now.label}: ${now.state}")
            } catch (e: Exception) {
                carContext.toast("${b.label}: ${e.message}")
            }
            load()
        }
    }
}

/** Switch messaging apps on and off for this rider. Saved on the server. */
class AppsScreen(ctx: CarContext) : Screen(ctx) {
    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { app.rules.rules.collect { invalidate() } }
        }
        lifecycleScope.launch { runCatching { app.server.apps() } }
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        // Apps that are on first; the car limits how many rows fit.
        app.rules.rules.value.sortedByDescending { it.on }.take(listLimit()).forEach { r ->
            list.addItem(
                Row.Builder()
                    .setTitle(r.name)
                    .addText(r.describe())
                    .setToggle(Toggle.Builder { on -> set(r.key, r.name, on) }.setChecked(r.on).build())
                    .build()
            )
        }
        return ListTemplate.Builder()
            .setTitle("Apps")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }

    private fun set(key: String, name: String, on: Boolean) {
        lifecycleScope.launch {
            try {
                app.server.setApp(key, on)
                carContext.toast("$name ${if (on) "on" else "off"}")
            } catch (e: Exception) {
                carContext.toast("$name: ${e.message}")
                invalidate() // put the switch back
            }
        }
    }
}

/** Several messages waiting: pick one. */
class MessagesScreen(ctx: CarContext) : Screen(ctx) {
    init { redrawWhenInboxChanges() }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder().setNoItemsMessage("Nothing waiting")
        app.inbox.items.value.take(listLimit()).forEach { c ->
            list.addItem(
                Row.Builder()
                    .setTitle("${c.sender} · ${c.app}")
                    .addText(c.latest)
                    .setOnClickListener { screenManager.push(screenFor(c.id)) }
                    .build()
            )
        }
        return ListTemplate.Builder()
            .setTitle("Messages")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}

/**
 * A message just came in: big buttons to hear it (or a summary, if it's long)
 * or go straight to replying. Nothing is read out until the rider asks.
 */
class NewMessageScreen(ctx: CarContext, val id: String) : Screen(ctx) {
    private enum class Stage { ASK, WAITING_FOR_SUMMARY, SUMMARY }
    private var stage = Stage.ASK

    init {
        redrawWhenInboxChanges()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.inbox.items.collect {
                    val c = app.inbox.get(id)
                    if (stage == Stage.WAITING_FOR_SUMMARY && c != null && c.phase != Phase.THINKING) summaryNow()
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val c = app.inbox.get(id)
            ?: return MessageTemplate.Builder("This message has been dealt with.")
                .setTitle("Done").setHeaderAction(Action.BACK).build()
        val body = when (stage) {
            Stage.ASK -> if (c.isLong) "Long message, ${c.words} words\n\n${c.newText.take(160)}…" else c.newText
            Stage.WAITING_FOR_SUMMARY -> "Getting the summary…"
            Stage.SUMMARY -> c.summary
        }
        val strip = ActionStrip.Builder()
        val buttons = when {
            stage == Stage.ASK && c.isLong -> {
                strip.addAction(Action.Builder().setTitle("Reply").setOnClickListener { reply() }.build())
                listOf(big("Summary") { summary() }, big("Read all", primary = false) { readAll() })
            }
            stage == Stage.ASK -> listOf(big("Read it") { readAll() }, big("Reply", primary = false) { reply() })
            else -> listOf(big("Read all") { readAll() }, big("Reply", primary = false) { reply() })
        }
        strip.addAction(Action.Builder().setTitle("Skip").setOnClickListener { skip() }.build())
        val t = MessageTemplate.Builder(body.ifBlank { "(no text)" })
            .setTitle("${c.from} · ${c.app}")
            .setHeaderAction(Action.BACK)
            .setActionStrip(strip.build())
        buttons.forEach { t.addAction(it) }
        return t.build()
    }

    private fun big(title: String, primary: Boolean = true, onClick: () -> Unit): Action {
        val a = Action.Builder().setTitle(title).setOnClickListener(onClick)
        if (primary && carContext.carAppApiLevel >= 4) a.setFlags(Action.FLAG_PRIMARY)
        return a.build()
    }

    /** Hear the whole message, then the options. */
    private fun readAll() {
        val c = app.inbox.get(id) ?: return
        app.speaker.stop()
        screenManager.pop()
        screenManager.push(OptionsScreen(carContext, id, intro = Speech.message(c), speakFirst = true))
    }

    /** Straight to the options (read out, but not the message). */
    private fun reply() {
        app.speaker.stop()
        screenManager.pop()
        screenManager.push(OptionsScreen(carContext, id, speakFirst = true))
    }

    private fun summary() {
        val c = app.inbox.get(id) ?: return
        if (c.phase == Phase.THINKING) {
            // The summary comes with the reply options; usually only seconds away.
            stage = Stage.WAITING_FOR_SUMMARY
            if (app.settings.speak) app.speaker.say("Getting the summary.")
            invalidate()
        } else summaryNow()
    }

    private fun summaryNow() {
        val c = app.inbox.get(id) ?: return
        if (c.summary.isBlank()) { readAll(); return } // AI gave none (or failed): read it all
        stage = Stage.SUMMARY
        if (app.settings.speak) app.speaker.say(Speech.summary(c))
        invalidate()
    }

    private fun skip() {
        app.speaker.stop()
        app.inbox.dismiss(id)
        screenManager.pop()
    }
}

/**
 * The reply options for one conversation. [intro] (e.g. the message) is said
 * first; the options are read out as soon as they're ready, and again whenever
 * new ones arrive (after "Other options" or answering a question).
 */
class OptionsScreen(
    ctx: CarContext,
    val id: String,
    private val intro: String? = null,
    speakFirst: Boolean = false,
) : Screen(ctx) {
    private var spokenSeq = if (speakFirst) -1 else app.inbox.get(id)?.seq ?: -1

    init {
        redrawWhenInboxChanges()
        if (intro != null && app.settings.speak) app.speaker.say(intro)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.inbox.items.collect {
                    val c = app.inbox.get(id) ?: return@collect
                    // In "read everything" mode the inbox already speaks them.
                    if (c.phase == Phase.THINKING || c.seq <= spokenSeq || app.settings.speechMode != "announce") return@collect
                    spokenSeq = c.seq
                    app.speaker.say(Speech.options(c), add = true)
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val c = app.inbox.get(id)
            ?: return MessageTemplate.Builder("This message has been dealt with.")
                .setTitle("Done").setHeaderAction(Action.BACK).build()
        val title = "${c.sender} · ${c.app}"

        if (c.phase == Phase.FAILED) {
            return MessageTemplate.Builder("${c.latest}\n\nNo replies: ${c.error}")
                .setTitle(title)
                .setHeaderAction(Action.BACK)
                .addAction(Action.Builder().setTitle("Try again").setOnClickListener { app.inbox.regenerate(id) }.build())
                .addAction(Action.Builder().setTitle("Skip").setOnClickListener { skip() }.build())
                .build()
        }

        val strip = ActionStrip.Builder()
            .addAction(Action.Builder().setIcon(carContext.icon(R.drawable.ic_repeat)).setOnClickListener {
                app.inbox.get(id)?.let { app.speaker.say(Speech.forOptions(it)) }
            }.build())
            .addAction(Action.Builder().setTitle("Skip").setOnClickListener { skip() }.build())
            .build()
        val t = ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK).setActionStrip(strip)

        if (c.phase == Phase.THINKING) return t.setLoading(true).build()

        val list = ItemList.Builder()
        val room = listLimit() - 2 // the message itself + "Other options"
        list.addItem(Row.Builder().setTitle(c.latest.ifBlank { "(no text)" }).build())
        c.options.take(room.coerceAtLeast(1)).forEachIndexed { i, o ->
            list.addItem(
                Row.Builder()
                    .setTitle("${i + 1}. ${if (o.isQuestion) "Ask: " else ""}${o.label}")
                    .addText(if (o.isQuestion) o.answers.joinToString(" / ") else o.text)
                    .setOnClickListener { pick(c.sender, o) }
                    .build()
            )
        }
        list.addItem(Row.Builder().setTitle("Other options").setOnClickListener { app.inbox.regenerate(id) }.build())
        return t.setSingleList(list.build()).build()
    }

    private fun pick(sender: String, o: Option) {
        app.speaker.stop()
        if (o.isQuestion) {
            screenManager.push(AnswerScreen(carContext, id, o))
        } else {
            screenManager.push(ConfirmScreen(carContext, "Send to $sender?", o.text, "Send: ${o.text}?") {
                val err = app.inbox.send(id, o.text)
                carContext.toast(err ?: "Sent")
                screenManager.popToRoot()
            })
        }
    }

    private fun skip() {
        app.speaker.stop()
        app.inbox.dismiss(id)
        screenManager.pop()
    }
}

/** The AI asked something: pick an answer, then new options are made. */
class AnswerScreen(ctx: CarContext, private val id: String, private val q: Option) : Screen(ctx) {
    init {
        if (app.settings.speak) app.speaker.say("${q.text} " + q.answers.joinToString(", or ") + "?")
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        q.answers.take(listLimit()).forEach { a ->
            list.addItem(Row.Builder().setTitle(a).setOnClickListener {
                app.speaker.stop()
                app.inbox.answer(id, q.text, a)
                screenManager.pop()
            }.build())
        }
        return ListTemplate.Builder()
            .setTitle(q.label)
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}
