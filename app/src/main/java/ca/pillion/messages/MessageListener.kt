package ca.pillion.messages

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import ca.pillion.App
import ca.pillion.data.ChatLine

/**
 * Watches chat notifications. Each one carries the last few messages of the
 * thread and a "reply" button we can press with our own text, the same way a
 * smartwatch replies.
 */
class MessageListener : NotificationListenerService() {

    private val lastSeen = mutableMapOf<String, String>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app = application as App
        if (sbn.packageName in Navigation.APPS) {
            runCatching { Navigation.posted(sbn.packageName, sbn.notification) }
            return
        }
        if (!app.active && !app.checkCar()) return
        // Only apps this rider has switched on, and only inside their hours.
        val appName = app.rules.readNow(sbn.packageName) ?: return
        val n0 = sbn.notification.extras
        // Blocked people: drop before anything is read, announced or sent.
        if (app.rules.isBlocked(n0.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "",
                n0.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString() ?: "")) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        try {
            val conv = parse(appName, sbn.packageName, n) ?: return
            val newest = conv.lines.last()
            val sig = "${newest.ts}|${newest.text}"
            if (lastSeen[conv.id] == sig) return // same notification re-posted
            lastSeen[conv.id] = sig
            if (newest.me) return // our own reply echoed back
            if (app.rules.isBlocked(conv.sender, conv.title)) return
            Log.i(TAG, "message in ${conv.id}")
            app.inbox.incoming(conv)
        } catch (e: Exception) {
            Log.w(TAG, "could not read ${sbn.packageName} notification", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName in Navigation.APPS) Navigation.removed(sbn.packageName, sbn.notification)
    }

    private fun parse(appName: String, pkg: String, n: Notification): Conversation? {
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val lines: List<ChatLine>
        val title: String
        val isGroup: Boolean
        if (style != null && style.messages.isNotEmpty()) {
            val myName = style.user.name?.toString()
            lines = (style.historicMessages + style.messages).map { m ->
                val who = m.person?.name?.toString()
                val me = m.person == null || (who != null && who == myName)
                ChatLine(sender = if (me) "me" else who ?: "", text = m.text?.toString() ?: "", ts = m.timestamp, me = me)
            }.filter { it.text.isNotBlank() }
            isGroup = style.isGroupConversation
            title = style.conversationTitle?.toString()
                ?: lines.lastOrNull { !it.me }?.sender
                ?: n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return null
        } else {
            // App didn't use MessagingStyle: fall back to the plain title/text,
            // but only for something that can be answered (not "Device pairing" notices).
            if (findReply(n) == null) return null
            val t = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return null
            val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return null
            lines = listOf(ChatLine(sender = t, text = text, ts = n.`when`))
            isGroup = false
            title = t
        }
        if (lines.isEmpty()) return null
        val sender = lines.lastOrNull { !it.me }?.sender?.ifBlank { title } ?: title
        return Conversation(
            id = "$pkg|$title", app = appName, title = title, sender = sender,
            isGroup = isGroup, lines = lines.takeLast(15), reply = findReply(n),
        )
    }

    /** The notification's reply button, wherever the app put it. */
    private fun findReply(n: Notification): ReplyHandle? {
        val actions = buildList {
            for (i in 0 until NotificationCompat.getActionCount(n)) NotificationCompat.getAction(n, i)?.let { add(it) }
            addAll(NotificationCompat.WearableExtender(n).actions)
        }
        val usable = actions.filter { a -> a.actionIntent != null && a.remoteInputs?.any { it.allowFreeFormInput } == true }
        val best = usable.firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY } ?: usable.firstOrNull()
        return best?.let { ReplyHandle(it.actionIntent!!, it.remoteInputs!!.filter(RemoteInput::getAllowFreeFormInput).toTypedArray()) }
    }

    companion object {
        private const val TAG = "Pillion.Listener"
    }
}
