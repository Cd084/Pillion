package ca.pillion.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ca.pillion.App
import kotlinx.coroutines.launch

class PillionCarAppService : CarAppService() {
    // Sideloaded personal app: accept any Android Auto host.
    override fun createHostValidator() = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession(): Session = PillionSession()
}

class PillionSession : Session() {
    private val app get() = carContext.applicationContext as App
    private val screens get() = carContext.getCarService(ScreenManager::class.java)

    override fun onCreateScreen(intent: Intent): Screen {
        app.updateRiding()
        // While the rider is on our home or message list, jump straight to a
        // new message (or, in "read everything" mode, to its options): one less tap.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.inbox.arrived.collect { id ->
                        if (app.settings.speechMode != "all" && idle()) screens.push(NewMessageScreen(carContext, id))
                    }
                }
                app.inbox.ready.collect { id ->
                    if (app.settings.speechMode == "all" && idle()) screens.push(OptionsScreen(carContext, id))
                }
            }
        }
        val home = HomeScreen(carContext)
        val id = conversationId(intent) ?: return home
        screens.push(home)
        return home.screenFor(id)
    }

    private fun idle() = screens.top.let { it is HomeScreen || it is MessagesScreen }

    override fun onNewIntent(intent: Intent) {
        val id = conversationId(intent) ?: return
        val top = screens.top
        if ((top is OptionsScreen && top.id == id) || (top is NewMessageScreen && top.id == id)) return
        screens.popToRoot()
        screens.push(screens.top.screenFor(id))
    }

    private fun conversationId(intent: Intent): String? =
        intent.data?.takeIf { it.scheme == "pillion" }?.fragment
}

fun CarContext.icon(res: Int): CarIcon = CarIcon.Builder(IconCompat.createWithResource(this, res)).build()

fun CarContext.toast(text: String) = CarToast.makeText(this, text, CarToast.LENGTH_LONG).show()

/**
 * The big YES / NO screen. Used before sending a reply and before buttons
 * marked "ask YES/NO" (like the garage door).
 */
class ConfirmScreen(
    ctx: CarContext,
    private val title: String,
    private val message: String,
    speak: String?,
    private val onYes: ConfirmScreen.() -> Unit,
) : Screen(ctx) {
    private val app get() = carContext.applicationContext as App

    init {
        if (speak != null && app.settings.speak) app.speaker.say(speak)
    }

    override fun onGetTemplate(): Template {
        val yes = Action.Builder().setTitle("YES").setBackgroundColor(CarColor.GREEN)
            .setOnClickListener { app.speaker.stop(); onYes() }
        if (carContext.carAppApiLevel >= 4) yes.setFlags(Action.FLAG_PRIMARY)
        val no = Action.Builder().setTitle("NO").setBackgroundColor(CarColor.RED)
            .setOnClickListener { app.speaker.stop(); screenManager.pop() }
        return MessageTemplate.Builder(message)
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .addAction(yes.build())
            .addAction(no.build())
            .build()
    }
}
