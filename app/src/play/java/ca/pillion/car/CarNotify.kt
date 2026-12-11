package ca.pillion.car

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import ca.pillion.R

/**
 * Android Auto's own pop-up (a heads-up card on the car screen) for a new
 * message, like Google Messages shows. Tapping it brings Pillion's car screen
 * to the front on the Messages tab.
 */
object CarNotify {
    fun extend(context: Context, b: NotificationCompat.Builder, title: String, text: String): NotificationCompat.Builder {
        val open = CarPendingIntent.getCarApp(
            context, 4,
            Intent(Intent.ACTION_VIEW).setComponent(ComponentName(context, PillionCarAppService::class.java))
                .setData(android.net.Uri.parse("pillion://car/messages")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return b.extend(CarAppExtender.Builder()
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_chat)
            .setImportance(NotificationManagerCompat.IMPORTANCE_HIGH)
            .setContentIntent(open)
            .addAction(R.drawable.ic_chat, "Open", open)
            .build())
    }
}
