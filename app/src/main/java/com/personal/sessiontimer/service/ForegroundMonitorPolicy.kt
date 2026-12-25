package com.personal.sessiontimer.service

data class WindowSnapshot(
    val id: Int,
    val isApplication: Boolean,
    val packageName: String?,
    val isActive: Boolean,
    val isFocused: Boolean,
)

sealed interface EventDecision {
    data class Ignore(val reason: String) : EventDecision
    data class MonitoredVisible(val packageName: String, val reason: String) : EventDecision
    data class NonTargetForeground(val packageName: String, val reason: String) : EventDecision
}

sealed interface DebounceDecision {
    data class KeepMonitoring(val packageName: String, val reason: String) : DebounceDecision
    data class ResetSession(val foregroundPackage: String?, val reason: String) : DebounceDecision
}

object ForegroundMonitorPolicy {

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    private val IGNORED_SYSTEM_OR_OVERLAY_PACKAGES = setOf(
        SYSTEM_UI_PACKAGE,
        "android",
        // Samsung One UI オーバーレイ・IME・自動入力・補助UI
        "com.samsung.android.app.cocktailbarservice",
        "com.samsung.android.honeyboard",
        "com.samsung.android.samsungpassautofill",
        "com.samsung.android.samsungpass",
        "com.samsung.android.game.gametools",
        "com.samsung.android.game.gos",
        "com.samsung.android.sidegesturepad",
        "com.samsung.android.app.smartcapture",
        "com.samsung.android.app.routines",
        // 代表的な IME
        "com.google.android.inputmethod.latin",
    )

    fun isIgnoredSystemOrOverlayEvent(packageName: String, className: String?): Boolean {
        if (packageName in IGNORED_SYSTEM_OR_OVERLAY_PACKAGES) {
            return true
        }
        val normalizedClass = className?.lowercase().orEmpty()
        if (normalizedClass.isNotEmpty()) {
            if (
                normalizedClass.contains("toast") ||
                normalizedClass.contains("inputmethod") ||
                normalizedClass.contains("softinputwindow") ||
                normalizedClass.contains("autofill")
            ) {
                return true
            }
        }
        return false
    }

    fun resolveMatchedWindow(windowId: Int, windows: List<WindowSnapshot>): WindowSnapshot? {
        if (windowId < 0) return null
        return windows.firstOrNull { it.id == windowId }
    }

    /**
     * 画面上に表示されている TYPE_APPLICATION ウィンドウ群の中から監視対象パッケージを探す。
     * Galaxy Z Fold などの大画面タスクバー・マルチウィンドウ・ポップアップ表示時でも
     * 監視対象アプリが画面に表示されていれば検出できる。
     */
    fun findVisibleMonitoredPackage(
        monitoredPackages: Set<String>,
        windows: List<WindowSnapshot>,
        activeRootPackage: String?,
    ): String? {
        if (monitoredPackages.isEmpty()) return null

        val appWindows = windows.filter { it.isApplication }
        val prioritized = appWindows.sortedByDescending { it.isActive || it.isFocused }
        for (window in prioritized) {
            val pkg = window.packageName?.takeIf { it.isNotBlank() } ?: continue
            if (pkg in monitoredPackages) {
                return pkg
            }
        }

        if (appWindows.isEmpty() || appWindows.any { it.packageName.isNullOrBlank() }) {
            val rootPkg = activeRootPackage?.takeIf { it.isNotBlank() }
            if (rootPkg != null && rootPkg in monitoredPackages) {
                return rootPkg
            }
        }

        return null
    }

    fun evaluateWindowStateEvent(
        eventPackage: String,
        eventClassName: String?,
        eventWindowId: Int,
        monitoredPackages: Set<String>,
        windows: List<WindowSnapshot>,
        activeRootPackage: String?,
    ): EventDecision {
        // 1. 既知のシステムUI・IME・オーバーレイ・Toastは無視（監視対象として明示選択された場合を除く）
        if (eventPackage !in monitoredPackages && isIgnoredSystemOrOverlayEvent(eventPackage, eventClassName)) {
            return EventDecision.Ignore("ignored_overlay:$eventPackage")
        }

        // 2. イベント発生元ウィンドウが TYPE_APPLICATION 以外（TYPE_SYSTEM / TYPE_INPUT_METHOD 等）なら無視
        val matchedWindow = resolveMatchedWindow(eventWindowId, windows)
        if (matchedWindow != null && !matchedWindow.isApplication) {
            return EventDecision.Ignore("non_app_window:$eventPackage")
        }

        // 3. イベント自体が監視対象アプリなら最前面として扱う
        if (eventPackage in monitoredPackages) {
            return EventDecision.MonitoredVisible(eventPackage, "event_target:$eventPackage")
        }

        // 4. 非対象イベントでも、画面上の TYPE_APPLICATION ウィンドウに監視対象が残っていれば維持
        val visibleMonitored = findVisibleMonitoredPackage(
            monitoredPackages = monitoredPackages,
            windows = windows,
            activeRootPackage = activeRootPackage,
        )
        if (visibleMonitored != null) {
            return EventDecision.MonitoredVisible(
                packageName = visibleMonitored,
                reason = "still_visible_during:$eventPackage",
            )
        }

        return EventDecision.NonTargetForeground(
            packageName = eventPackage,
            reason = "non_target:$eventPackage",
        )
    }

    fun evaluateDebounceExpiry(
        monitoredPackages: Set<String>,
        windows: List<WindowSnapshot>,
        activeRootPackage: String?,
        lastEventPackage: String?,
        activeTargetPackage: String?,
    ): DebounceDecision {
        val visibleMonitored = findVisibleMonitoredPackage(
            monitoredPackages = monitoredPackages,
            windows = windows,
            activeRootPackage = activeRootPackage,
        )
        if (visibleMonitored != null) {
            return DebounceDecision.KeepMonitoring(
                packageName = visibleMonitored,
                reason = "visible_app_window:$visibleMonitored",
            )
        }

        val visibleAppPackages = windows
            .filter { it.isApplication }
            .sortedByDescending { it.isActive || it.isFocused }
            .mapNotNull { it.packageName?.takeIf { p -> p.isNotBlank() } }

        if (visibleAppPackages.isNotEmpty()) {
            return DebounceDecision.ResetSession(
                foregroundPackage = visibleAppPackages.first(),
                reason = "non_target_visible:${visibleAppPackages.joinToString(",")}",
            )
        }

        val rootPkg = activeRootPackage?.takeIf { it.isNotBlank() }
        if (rootPkg != null) {
            if (rootPkg in monitoredPackages) {
                return DebounceDecision.KeepMonitoring(rootPkg, "active_root:$rootPkg")
            }
            if (
                isIgnoredSystemOrOverlayEvent(rootPkg, null) &&
                activeTargetPackage != null &&
                activeTargetPackage in monitoredPackages
            ) {
                return DebounceDecision.KeepMonitoring(activeTargetPackage, "system_overlay_root:$rootPkg")
            }
            return DebounceDecision.ResetSession(rootPkg, "non_target_root:$rootPkg")
        }

        val fallbackPkg = lastEventPackage?.takeIf { it.isNotBlank() }
        return if (fallbackPkg != null && fallbackPkg in monitoredPackages) {
            DebounceDecision.KeepMonitoring(fallbackPkg, "fallback_last_event:$fallbackPkg")
        } else {
            DebounceDecision.ResetSession(fallbackPkg, "fallback_non_target:${fallbackPkg ?: "null"}")
        }
    }
}
