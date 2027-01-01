package ca.pillion.messages

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import ca.pillion.App
import ca.pillion.data.ChatLine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Watches chat notifications. Each one carries the last few messages of the
 * thread and a "reply" button we can press with our own text, the same way a
 * smartwatch replies.
 */
class MessageListener : NotificationListenerService() {

    private val lastSeen = mutableMapOf<String, String>()
    /** Notification key -> conversation id. The copy Android hands over when a
     *  notification is removed is cut down (no conversation title), so the
     *  conversation is remembered when it's posted. */
    private val convOf = mutableMapOf<String, String>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app = application as App
        if (sbn.packageName in Navigation.APPS) {
            runCatching { Navigation.posted(sbn.packageName, sbn.notification) }
            return
        }
        // Only apps this rider has switched on.
        val rule = app.rules.ruleFor(sbn.packageName)?.takeIf { it.on } ?: return
        val n0 = sbn.notification.extras
        // Blocked people: drop before anything is kept, read, announced or sent.
        if (app.rules.isBlocked(n0.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "",
                n0.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString() ?: "")) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        try {
            val conv = parse(rule.name, sbn.packageName, n) ?: return
            if (app.rules.isBlocked(conv.sender, conv.title)) return
            convOf[sbn.key] = conv.id
            // Keep the conversation even when not riding, so the AI knows what
            // was said in between.
            app.history.record(conv.id, sbn.packageName, conv.isGroup, conv.lines)
            val newest = conv.lines.last()
            if (newest.me) { // answered: by Pillion (already gone from the inbox), or outside it
                app.inbox.readElsewhere(conv.id, replied = true)
                return
            }
            if (!app.active && !app.checkCar()) return
            // Read it only inside the app's hours.
            if (!rule.readNow()) return
            val sig = "${newest.ts}|${newest.text}"
            if (lastSeen[conv.id] == sig) return // same notification re-posted
            lastSeen[conv.id] = sig
            Log.i(TAG, "message in ${conv.id}")
            app.inbox.incoming(conv)
        } catch (e: Exception) {
            Log.w(TAG, "could not read ${sbn.packageName} notification", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        if (sbn.packageName in Navigation.APPS) { Navigation.removed(sbn.packageName, sbn.notification); return }
        val id = convOf.remove(sbn.key) ?: return
        val app = application as App
        // Read, answered or cleared outside Pillion: it's no longer waiting. Some
        // apps take a notification down and put it straight back, so look again
        // in a moment.
        if (Waiting.dealtWith(reason)) app.scope.launch {
            delay(REPOST_MS)
            if (id !in convOf.values) app.inbox.readElsewhere(id)
        }
        // Tapped, or the app cleared it because the chat was opened: the rider
        // read it on the phone (and may have replied there, unseen by us).
        // Swiped away (REASON_CANCEL) doesn't count: probably not answered.
        if (reason != REASON_CLICK && reason != REASON_APP_CANCEL) return
        app.history.readOnPhone(id)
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
            // Older apps don't always set the flag: more than one other person
            // writing in the chat makes it a group too.
            isGroup = style.isGroupConversation ||
                lines.filter { !it.me }.map { it.sender }.distinct().size > 1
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
        private const val REPOST_MS = 3_000L
    }
}
