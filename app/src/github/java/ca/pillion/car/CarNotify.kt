package ca.pillion.car

import android.content.Context
import androidx.core.app.NotificationCompat

/** The GitHub build is a media app in the car: Android Auto doesn't show its
 *  notifications, so nothing to add (the Play build adds a car pop-up). */
object CarNotify {
    fun extend(context: Context, b: NotificationCompat.Builder, title: String, text: String): NotificationCompat.Builder = b
}
