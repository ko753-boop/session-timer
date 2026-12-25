package com.personal.sessiontimer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundMonitorPolicyTest {

    private val monitored = setOf(
        "com.instagram.android",
        "com.sec.android.app.sbrowser",
    )

    @Test
    fun monitoredAppLaunchStartsMonitoring() {
        val windows = listOf(
            WindowSnapshot(
                id = 10,
                isApplication = true,
                packageName = "com.instagram.android",
                isActive = true,
                isFocused = true,
            )
        )

        val decision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
            eventPackage = "com.instagram.android",
            eventClassName = "com.instagram.mainactivity.InstagramMainActivity",
            eventWindowId = 10,
            monitoredPackages = monitored,
            windows = windows,
            activeRootPackage = "com.instagram.android",
        )

        assertTrue(decision is EventDecision.MonitoredVisible)
        assertEquals("com.instagram.android", (decision as EventDecision.MonitoredVisible).packageName)
    }

    @Test
    fun samsungTaskbarNonApplicationWindowIsIgnored() {
        val windows = listOf(
            WindowSnapshot(
                id = 10,
                isApplication = true,
                packageName = "com.instagram.android",
                isActive = true,
                isFocused = true,
            ),
            WindowSnapshot(
                id = 20,
                isApplication = false, // TYPE_SYSTEM (Fold Taskbar)
                packageName = "com.sec.android.app.launcher",
                isActive = false,
                isFocused = false,
            ),
        )

        val decision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
            eventPackage = "com.sec.android.app.launcher",
            eventClassName = "android.widget.FrameLayout",
            eventWindowId = 20,
            monitoredPackages = monitored,
            windows = windows,
            activeRootPackage = "com.instagram.android",
        )

        assertTrue(decision is EventDecision.Ignore)
    }

    @Test
    fun samsungOverlaysAndImeAreIgnored() {
        val overlayPackages = listOf(
            "com.android.systemui",
            "android",
            "com.samsung.android.app.cocktailbarservice",
            "com.samsung.android.honeyboard",
            "com.samsung.android.samsungpassautofill",
            "com.samsung.android.game.gametools",
            "com.google.android.inputmethod.latin",
        )

        for (pkg in overlayPackages) {
            val decision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
                eventPackage = pkg,
                eventClassName = "android.widget.LinearLayout",
                eventWindowId = -1,
                monitoredPackages = monitored,
                windows = emptyList(),
                activeRootPackage = null,
            )
            assertTrue("Expected Ignore for $pkg, got $decision", decision is EventDecision.Ignore)
        }
    }

    @Test
    fun toastEventFromOtherPackageIsIgnored() {
        val decision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
            eventPackage = "com.google.android.gms",
            eventClassName = "android.widget.Toast\$TN",
            eventWindowId = -1,
            monitoredPackages = monitored,
            windows = emptyList(),
            activeRootPackage = null,
        )

        assertTrue(decision is EventDecision.Ignore)
    }

    @Test
    fun transientPopupWhileMonitoredAppStillVisibleKeepsMonitoring() {
        // Galaxy Z Fold の分割画面やポップアップ表示時、監視対象アプリが TYPE_APPLICATION として残っていれば維持
        val windows = listOf(
            WindowSnapshot(
                id = 10,
                isApplication = true,
                packageName = "com.instagram.android",
                isActive = false,
                isFocused = false,
            ),
            WindowSnapshot(
                id = 30,
                isApplication = true,
                packageName = "com.google.android.gms",
                isActive = true,
                isFocused = true,
            ),
        )

        val decision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
            eventPackage = "com.google.android.gms",
            eventClassName = "com.google.android.gms.auth.api.credentials.PopupActivity",
            eventWindowId = 30,
            monitoredPackages = monitored,
            windows = windows,
            activeRootPackage = "com.google.android.gms",
        )

        assertTrue(decision is EventDecision.MonitoredVisible)
        assertEquals("com.instagram.android", (decision as EventDecision.MonitoredVisible).packageName)
    }

    @Test
    fun realSwitchToHomeTriggersNonTargetAndResetsAfterDebounce() {
        val homeWindows = listOf(
            WindowSnapshot(
                id = 50,
                isApplication = true,
                packageName = "com.sec.android.app.launcher",
                isActive = true,
                isFocused = true,
            )
        )

        val eventDecision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
            eventPackage = "com.sec.android.app.launcher",
            eventClassName = "com.sec.android.app.launcher.activities.LauncherActivity",
            eventWindowId = 50,
            monitoredPackages = monitored,
            windows = homeWindows,
            activeRootPackage = "com.sec.android.app.launcher",
        )
        assertTrue(eventDecision is EventDecision.NonTargetForeground)

        val debounceDecision = ForegroundMonitorPolicy.evaluateDebounceExpiry(
            monitoredPackages = monitored,
            windows = homeWindows,
            activeRootPackage = "com.sec.android.app.launcher",
            lastEventPackage = "com.sec.android.app.launcher",
            activeTargetPackage = "com.instagram.android",
        )
        assertTrue(debounceDecision is DebounceDecision.ResetSession)
        assertEquals(
            "com.sec.android.app.launcher",
            (debounceDecision as DebounceDecision.ResetSession).foregroundPackage,
        )
    }

    @Test
    fun debounceExpiryKeepsMonitoringWhenMonitoredWindowIsStillVisible() {
        val windows = listOf(
            WindowSnapshot(
                id = 10,
                isApplication = true,
                packageName = "com.sec.android.app.sbrowser",
                isActive = true,
                isFocused = true,
            )
        )

        // たとえ lastEventPackage が一時的に非対象で上書きされていても、画面上に監視対象があれば維持する
        val decision = ForegroundMonitorPolicy.evaluateDebounceExpiry(
            monitoredPackages = monitored,
            windows = windows,
            activeRootPackage = "com.sec.android.app.sbrowser",
            lastEventPackage = "com.google.android.gms",
            activeTargetPackage = "com.sec.android.app.sbrowser",
        )

        assertTrue(decision is DebounceDecision.KeepMonitoring)
        assertEquals("com.sec.android.app.sbrowser", (decision as DebounceDecision.KeepMonitoring).packageName)
    }

    @Test
    fun debounceExpiryFallbackKeepsMonitoringWhenSystemOverlayRootIsActive() {
        val decision = ForegroundMonitorPolicy.evaluateDebounceExpiry(
            monitoredPackages = monitored,
            windows = emptyList(),
            activeRootPackage = "com.android.systemui",
            lastEventPackage = "com.google.android.gms",
            activeTargetPackage = "com.instagram.android",
        )

        assertTrue(decision is DebounceDecision.KeepMonitoring)
        assertEquals("com.instagram.android", (decision as DebounceDecision.KeepMonitoring).packageName)
    }
}
