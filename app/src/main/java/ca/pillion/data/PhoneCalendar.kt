package ca.pillion.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * The calendars already on the phone: Google, Outlook (when the Outlook app
 * syncs its calendar), shared calendars... Read only, and only sent to the
 * Pillion server with a message so the AI knows what the rider has on.
 */
class PhoneCalendar(private val context: Context) {
    data class Cal(val id: Long, val name: String, val account: String)

    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
        PackageManager.PERMISSION_GRANTED

    fun calendars(): List<Cal> {
        if (!allowed()) return emptyList()
        val out = mutableListOf<Cal>()
        runCatching {
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Calendars.ACCOUNT_NAME),
                "${CalendarContract.Calendars.VISIBLE} = 1", null,
                "${CalendarContract.Calendars.ACCOUNT_NAME}, ${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME}",
            )?.use { c ->
                while (c.moveToNext()) out += Cal(c.getLong(0), c.getString(1) ?: "Calendar", c.getString(2) ?: "")
            }
        }.onFailure { Log.w(TAG, "calendar list failed", it) }
        return out
    }

    /** Events from 6 h ago to 14 h ahead; the server trims to the rider's window. */
    fun events(hidden: Set<Long>): List<CalEvent> {
        if (!allowed()) return emptyList()
        val now = System.currentTimeMillis()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().let {
            ContentUris.appendId(it, now - 6 * HOUR); ContentUris.appendId(it, now + 14 * HOUR); it.build()
        }
        val out = mutableListOf<CalEvent>()
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
                    CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
                    CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Instances.ACCESS_LEVEL, CalendarContract.Instances.SELF_ATTENDEE_STATUS,
                    CalendarContract.Instances.STATUS,
                ),
                "${CalendarContract.Instances.VISIBLE} = 1", null, "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                while (c.moveToNext() && out.size < 40) {
                    if (c.getLong(5) in hidden) continue
                    if (c.getInt(9) == CalendarContract.Events.STATUS_CANCELED) continue
                    if (c.getInt(8) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
                    val access = c.getInt(7)
                    out += CalEvent(
                        title = c.getString(0) ?: "",
                        start = c.getLong(1), end = c.getLong(2), all_day = c.getInt(3) == 1,
                        location = c.getString(4) ?: "", calendar = c.getString(6) ?: "",
                        private = access == CalendarContract.Events.ACCESS_PRIVATE ||
                            access == CalendarContract.Events.ACCESS_CONFIDENTIAL,
                    )
                }
            }
        }.onFailure { Log.w(TAG, "calendar read failed", it) }
        return out
    }

    private companion object {
        const val TAG = "Pillion.Calendar"
        const val HOUR = 3_600_000L
    }
}
