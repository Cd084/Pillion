package ca.pillion.messages

import android.service.notification.NotificationListenerService.REASON_APP_CANCEL
import android.service.notification.NotificationListenerService.REASON_CANCEL
import android.service.notification.NotificationListenerService.REASON_CLICK
import android.service.notification.NotificationListenerService.REASON_PACKAGE_BANNED
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaitingTest {
    private val min = 60_000L

    @Test
    fun countsAsReadAfterTheLimit() {
        assertFalse(Waiting.expired(touched = 0, now = 30 * min - 1, minutes = 30))
        assertTrue(Waiting.expired(touched = 0, now = 30 * min, minutes = 30))
    }

    @Test
    fun noLimitNeverExpires() = assertFalse(Waiting.expired(touched = 0, now = 10_000 * min, minutes = 0))

    @Test
    fun anAnswerInProgressIsPartway() {
        assertFalse(Waiting.partway(Step.ANNOUNCE))
        assertFalse(Waiting.partway(Step.INTRO))
        assertTrue(Waiting.partway(Step.OFFER))
        assertTrue(Waiting.partway(Step.WAIT))
    }

    @Test
    fun onlyTheRiderOrTheAppClearingItCounts() {
        listOf(REASON_CLICK, REASON_CANCEL, REASON_APP_CANCEL).forEach { assertTrue(Waiting.dealtWith(it)) }
        assertFalse(Waiting.dealtWith(REASON_PACKAGE_BANNED))
    }
}
