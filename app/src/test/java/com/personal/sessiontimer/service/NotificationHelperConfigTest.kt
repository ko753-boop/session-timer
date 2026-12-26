package com.personal.sessiontimer.service

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class NotificationHelperConfigTest {

    @Test
    fun notificationChannelIdsAreSeparated() {
        val channelIds = setOf(
            NotificationHelper.STATUS_CHANNEL_ID,
            NotificationHelper.PAUSED_WARNING_CHANNEL_ID,
            NotificationHelper.WARNING_CHANNEL_ID,
        )
        assertEquals(3, channelIds.size)
        assertEquals("session_status_silent_channel", NotificationHelper.STATUS_CHANNEL_ID)
        assertEquals("session_paused_warning", NotificationHelper.PAUSED_WARNING_CHANNEL_ID)
        assertEquals("session_warning_channel", NotificationHelper.WARNING_CHANNEL_ID)
    }

    @Test
    fun notificationChannelImportancesMatchBehavior() {
        assertEquals(NotificationManager.IMPORTANCE_MIN, NotificationHelper.STATUS_CHANNEL_IMPORTANCE)
        assertEquals(NotificationManager.IMPORTANCE_LOW, NotificationHelper.PAUSED_WARNING_CHANNEL_IMPORTANCE)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, NotificationHelper.WARNING_CHANNEL_IMPORTANCE)
    }

    @Test
    fun notificationIdsAreDistinct() {
        assertNotEquals(NotificationHelper.STATUS_NOTIFICATION_ID, NotificationHelper.DISABLED_NOTIFICATION_ID)
        assertNotEquals(NotificationHelper.STATUS_NOTIFICATION_ID, NotificationHelper.WARNING_NOTIFICATION_ID)
        assertNotEquals(NotificationHelper.DISABLED_NOTIFICATION_ID, NotificationHelper.WARNING_NOTIFICATION_ID)
    }
}
