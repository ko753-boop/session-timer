package com.personal.sessiontimer.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import com.personal.sessiontimer.data.InstalledAppsLoader
import com.personal.sessiontimer.data.SettingsRepository
import com.personal.sessiontimer.data.TimerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SessionMonitorService : AccessibilityService() {

    private enum class State {
        IDLE,
        MONITORING,
        WARNING,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var serviceScope: CoroutineScope = createServiceScope()

    private lateinit var settingsRepository: SettingsRepository

    private var state: State = State.IDLE
    private var activeTargetPackage: String? = null
    private var activeTargetLabel: String = ""
    private var isExtendedSession: Boolean = false
    private var currentSessionMinutes: Int = SettingsRepository.DEFAULT_LIMIT_MINUTES
    private var sessionStartedAtElapsedRealtimeMs: Long = 0L
    private var sessionTriggerAtElapsedRealtimeMs: Long = 0L
    private var warningReturnHomeAtElapsedRealtimeMs: Long = 0L
    private var lastEventPackage: String? = null
    private var isScreenReceiverRegistered: Boolean = false
    private var isCleanedUp: Boolean = false

    private val limitReachedRunnable = Runnable {
        onLimitTimeReached()
    }

    private val graceExpiredRunnable = Runnable {
        onGracePeriodExpired()
    }

    private val nonTargetDebounceRunnable = Runnable {
        onNonTargetDebounceExpired()
    }

    private val statusTickRunnable = object : Runnable {
        override fun run() {
            val settings = settingsRepository.current
            if (!settings.isServiceEnabled || !isScreenInteractive()) {
                return
            }

            val now = SystemClock.elapsedRealtime()
            when (state) {
                State.MONITORING -> {
                    val remainingSeconds =
                        ((sessionTriggerAtElapsedRealtimeMs - now + 999L) / 1000L).coerceAtLeast(0L)
                    val elapsedSeconds =
                        ((now - sessionStartedAtElapsedRealtimeMs) / 1000L).coerceAtLeast(0L)
                    NotificationHelper.showMonitoringNotification(
                        context = applicationContext,
                        appLabel = activeTargetLabel,
                        remainingSeconds = remainingSeconds,
                        elapsedSeconds = elapsedSeconds,
                        isExtended = isExtendedSession,
                    )
                    mainHandler.postDelayed(this, STATUS_UPDATE_INTERVAL_MS)
                }

                State.WARNING -> {
                    val remainingGraceSeconds =
                        ((warningReturnHomeAtElapsedRealtimeMs - now + 999L) / 1000L)
                            .coerceAtLeast(0L)
                            .toInt()
                    NotificationHelper.showWarningNotification(
                        context = applicationContext,
                        appLabel = activeTargetLabel,
                        elapsedMinutes = currentSessionMinutes,
                        remainingGraceSeconds = remainingGraceSeconds,
                        isExtended = isExtendedSession,
                        alertUser = false,
                    )
                    if (remainingGraceSeconds > 0) {
                        mainHandler.postDelayed(this, STATUS_UPDATE_INTERVAL_MS)
                    }
                }

                State.IDLE -> Unit
            }
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // 画面オフ時はデバウンス無しで即座にキャンセル・リセット（ONなら待機表示へ戻す）
                    mainHandler.post {
                        lastEventPackage = null
                        if (state != State.IDLE) {
                            SessionRuntimeState.appendLog("RESET: screen_off")
                        }
                        resetSession()
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    // ロック解除直後に監視対象アプリが表示されたままなら新規セッションを開始
                    mainHandler.post {
                        val settings = settingsRepository.current
                        if (!settings.isServiceEnabled) return@post
                        val foregroundPkg = findVisibleMonitoredPackage(settings.monitoredPackages)
                        if (foregroundPkg != null) {
                            lastEventPackage = foregroundPkg
                            handleTargetPackageForeground(foregroundPkg, settings, "user_present")
                        } else if (state == State.IDLE) {
                            NotificationHelper.showStandbyNotification(applicationContext)
                        }
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        selfDisabling = false
        isCleanedUp = false
        serviceScope.cancel()
        serviceScope = createServiceScope()
        settingsRepository = SettingsRepository.getInstance(applicationContext)
        NotificationHelper.ensureChannels(applicationContext)
        NotificationHelper.cancelDisabledNotification(applicationContext)
        SessionRuntimeState.updateServiceConnected(true)
        SessionRuntimeState.appendLog("SERVICE_CONNECTED")

        registerScreenStateReceiver()
        observeSettingsChanges()
        updateStandbyOrClearNotification(settingsRepository.current)
        SessionTimerTileService.requestTileUpdate(applicationContext)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }

        val eventPkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return

        val settings = settingsRepository.current
        if (!settings.isServiceEnabled) {
            if (state != State.IDLE) {
                SessionRuntimeState.appendLog("RESET: master_switch_off")
                resetSession(clearNotification = true)
            } else {
                NotificationHelper.cancelAllNotifications(applicationContext)
            }
            return
        }

        if (!isScreenInteractive()) {
            if (state != State.IDLE) {
                SessionRuntimeState.appendLog("RESET: screen_non_interactive")
            }
            resetSession()
            return
        }

        val eventClassName = event.className?.toString()
        if (
            eventPkg !in settings.monitoredPackages &&
            ForegroundMonitorPolicy.isIgnoredSystemOrOverlayEvent(eventPkg, eventClassName)
        ) {
            return
        }

        val windows = captureWindowSnapshots()
        val activeRootPkg = readActiveRootPackage()
        val decision = ForegroundMonitorPolicy.evaluateWindowStateEvent(
            eventPackage = eventPkg,
            eventClassName = eventClassName,
            eventWindowId = event.windowId,
            monitoredPackages = settings.monitoredPackages,
            windows = windows,
            activeRootPackage = activeRootPkg,
        )

        when (decision) {
            is EventDecision.Ignore -> return

            is EventDecision.MonitoredVisible -> {
                lastEventPackage = decision.packageName
                handleTargetPackageForeground(decision.packageName, settings, decision.reason)
            }

            is EventDecision.NonTargetForeground -> {
                lastEventPackage = decision.packageName
                handleNonTargetPackageEvent(decision.packageName)
            }
        }
    }

    override fun onInterrupt() {
        // サービス中断時は進行中タイマーを安全にリセット
        mainHandler.post {
            SessionRuntimeState.appendLog("RESET: service_interrupted")
            resetSession()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        SessionRuntimeState.appendLog("SERVICE_UNBIND")
        cleanup(showDisabledNotice = true)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        SessionRuntimeState.appendLog("SERVICE_DESTROY")
        cleanup(showDisabledNotice = true)
        super.onDestroy()
    }

    private fun observeSettingsChanges() {
        serviceScope.launch {
            settingsRepository.settings.collect { settings ->
                if (!settings.isServiceEnabled) {
                    if (state != State.IDLE) {
                        SessionRuntimeState.appendLog("RESET: settings_disabled")
                    }
                    resetSession(clearNotification = true)
                } else {
                    val currentTarget = activeTargetPackage
                    if (currentTarget != null && currentTarget !in settings.monitoredPackages) {
                        SessionRuntimeState.appendLog("RESET: target_unchecked ($currentTarget)")
                        resetSession(clearNotification = false)
                    } else if (state == State.IDLE) {
                        NotificationHelper.showStandbyNotification(applicationContext)
                    }
                }
            }
        }
    }

    private fun updateStandbyOrClearNotification(settings: TimerSettings) {
        if (settings.isServiceEnabled) {
            NotificationHelper.showStandbyNotification(applicationContext)
        } else {
            NotificationHelper.cancelAllNotifications(applicationContext)
        }
    }

    private fun registerScreenStateReceiver() {
        if (isScreenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isScreenReceiverRegistered = true
    }

    private fun unregisterScreenStateReceiver() {
        if (!isScreenReceiverRegistered) return
        runCatching { unregisterReceiver(screenStateReceiver) }
        isScreenReceiverRegistered = false
    }

    private fun handleTargetPackageForeground(
        packageName: String,
        settings: TimerSettings,
        reason: String,
    ) {
        // 非対象遷移の1.5秒デバウンスが動いていればキャンセル
        mainHandler.removeCallbacks(nonTargetDebounceRunnable)

        val appLabel = InstalledAppsLoader.resolveAppLabel(applicationContext, packageName)
        activeTargetPackage = packageName
        activeTargetLabel = appLabel

        if (state == State.IDLE) {
            SessionRuntimeState.appendLog("START: $packageName ($reason)")
            startMonitoringTimer(
                packageName = packageName,
                appLabel = appLabel,
                durationMinutes = settings.limitMinutes,
                isExtended = false,
            )
        }
        // MONITORING または WARNING 中に対象アプリへ戻った場合はセッションを維持
    }

    private fun handleNonTargetPackageEvent(nonTargetPackage: String) {
        if (state == State.IDLE) return

        // 音量バーや通知シェードの一時的な割り込みで誤リセットしないよう1.5秒のデバウンス
        SessionRuntimeState.appendLog("DEBOUNCE_START: $nonTargetPackage")
        mainHandler.removeCallbacks(nonTargetDebounceRunnable)
        mainHandler.postDelayed(
            nonTargetDebounceRunnable,
            SettingsRepository.NON_TARGET_DEBOUNCE_MS
        )
    }

    private fun onNonTargetDebounceExpired() {
        if (state == State.IDLE) return

        if (!isScreenInteractive()) {
            SessionRuntimeState.appendLog("RESET: debounce_screen_off")
            resetSession()
            return
        }

        val settings = settingsRepository.current
        if (!settings.isServiceEnabled) {
            SessionRuntimeState.appendLog("RESET: debounce_disabled")
            resetSession(clearNotification = true)
            return
        }

        // 1.5秒経過時点で実際に画面に表示中のアプリウィンドウを確認し、対象外が続いていればリセット確定
        val decision = ForegroundMonitorPolicy.evaluateDebounceExpiry(
            monitoredPackages = settings.monitoredPackages,
            windows = captureWindowSnapshots(),
            activeRootPackage = readActiveRootPackage(),
            lastEventPackage = lastEventPackage,
            activeTargetPackage = activeTargetPackage,
        )

        when (decision) {
            is DebounceDecision.KeepMonitoring -> {
                lastEventPackage = decision.packageName
                SessionRuntimeState.appendLog("DEBOUNCE_KEEP: ${decision.reason}")
            }

            is DebounceDecision.ResetSession -> {
                SessionRuntimeState.appendLog("RESET: ${decision.reason}")
                resetSession()
            }
        }
    }

    private fun startMonitoringTimer(
        packageName: String,
        appLabel: String,
        durationMinutes: Int,
        isExtended: Boolean,
    ) {
        mainHandler.removeCallbacks(limitReachedRunnable)
        mainHandler.removeCallbacks(graceExpiredRunnable)
        mainHandler.removeCallbacks(nonTargetDebounceRunnable)
        mainHandler.removeCallbacks(statusTickRunnable)
        NotificationHelper.cancelWarningNotification(applicationContext)

        val durationMs = durationMinutes * 60_000L
        val now = SystemClock.elapsedRealtime()
        val triggerAt = now + durationMs

        state = State.MONITORING
        activeTargetPackage = packageName
        activeTargetLabel = appLabel
        isExtendedSession = isExtended
        currentSessionMinutes = durationMinutes
        sessionStartedAtElapsedRealtimeMs = now
        sessionTriggerAtElapsedRealtimeMs = triggerAt

        SessionRuntimeState.updatePhase(
            SessionPhase.Monitoring(
                packageName = packageName,
                appLabel = appLabel,
                isExtended = isExtended,
                triggerAtElapsedRealtimeMs = triggerAt,
            )
        )

        NotificationHelper.showMonitoringNotification(
            context = applicationContext,
            appLabel = appLabel,
            remainingSeconds = durationMs / 1000L,
            elapsedSeconds = 0L,
            isExtended = isExtended,
        )

        mainHandler.postDelayed(limitReachedRunnable, durationMs)
        mainHandler.postDelayed(statusTickRunnable, STATUS_UPDATE_INTERVAL_MS)
    }

    private fun onLimitTimeReached() {
        if (state != State.MONITORING) return

        val settings = settingsRepository.current
        if (!settings.isServiceEnabled || !isScreenInteractive()) {
            SessionRuntimeState.appendLog("RESET: limit_inactive")
            resetSession()
            return
        }

        val foregroundPkg = resolveMonitoredForegroundPackage(settings)
        if (foregroundPkg == null) {
            SessionRuntimeState.appendLog("RESET: limit_not_foreground")
            resetSession()
            return
        }

        val appLabel = InstalledAppsLoader.resolveAppLabel(applicationContext, foregroundPkg)
        activeTargetPackage = foregroundPkg
        activeTargetLabel = appLabel

        val graceSeconds = settings.graceSeconds
        val graceMs = graceSeconds * 1000L
        val returnHomeAt = SystemClock.elapsedRealtime() + graceMs
        state = State.WARNING
        warningReturnHomeAtElapsedRealtimeMs = returnHomeAt
        SessionRuntimeState.appendLog("WARNING: $foregroundPkg (${graceSeconds}s)")

        mainHandler.removeCallbacks(statusTickRunnable)
        NotificationHelper.cancelStatusNotification(applicationContext)

        NotificationHelper.showWarningNotification(
            context = applicationContext,
            appLabel = appLabel,
            elapsedMinutes = currentSessionMinutes,
            remainingGraceSeconds = graceSeconds,
            isExtended = isExtendedSession,
            alertUser = true,
        )

        SessionRuntimeState.updatePhase(
            SessionPhase.Warning(
                packageName = foregroundPkg,
                appLabel = appLabel,
                returnHomeAtElapsedRealtimeMs = returnHomeAt,
            )
        )

        mainHandler.removeCallbacks(graceExpiredRunnable)
        mainHandler.postDelayed(graceExpiredRunnable, graceMs)
        mainHandler.postDelayed(statusTickRunnable, STATUS_UPDATE_INTERVAL_MS)
    }

    private fun onGracePeriodExpired() {
        if (state != State.WARNING) return

        val settings = settingsRepository.current
        val shouldGoHome = settings.isServiceEnabled &&
            isScreenInteractive() &&
            resolveMonitoredForegroundPackage(settings) != null

        if (shouldGoHome) {
            SessionRuntimeState.appendLog("GO_HOME: ${activeTargetPackage ?: "unknown"}")
            performGlobalAction(GLOBAL_ACTION_HOME)
        } else {
            SessionRuntimeState.appendLog("GRACE_SKIP: not_foreground")
        }

        resetSession()
    }

    private fun extendActiveSession() {
        val settings = settingsRepository.current
        if (!settings.isServiceEnabled || !isScreenInteractive()) {
            resetSession()
            return
        }

        val targetPkg = activeTargetPackage?.takeIf { it in settings.monitoredPackages }
            ?: resolveMonitoredForegroundPackage(settings)

        if (targetPkg == null) {
            resetSession()
            return
        }

        val appLabel = InstalledAppsLoader.resolveAppLabel(applicationContext, targetPkg)
        SessionRuntimeState.appendLog("EXTEND: $targetPkg (+${SettingsRepository.EXTEND_MINUTES}m)")
        startMonitoringTimer(
            packageName = targetPkg,
            appLabel = appLabel,
            durationMinutes = SettingsRepository.EXTEND_MINUTES,
            isExtended = true,
        )
    }

    private fun pauseMonitoring() {
        SessionRuntimeState.appendLog("PAUSE_FROM_NOTIFICATION")
        settingsRepository.setServiceEnabled(false)
        resetSession(clearNotification = true)
    }

    private fun resetSession(clearNotification: Boolean = !settingsRepository.current.isServiceEnabled) {
        mainHandler.removeCallbacks(limitReachedRunnable)
        mainHandler.removeCallbacks(graceExpiredRunnable)
        mainHandler.removeCallbacks(nonTargetDebounceRunnable)
        mainHandler.removeCallbacks(statusTickRunnable)

        state = State.IDLE
        activeTargetPackage = null
        activeTargetLabel = ""
        isExtendedSession = false
        sessionStartedAtElapsedRealtimeMs = 0L
        sessionTriggerAtElapsedRealtimeMs = 0L
        warningReturnHomeAtElapsedRealtimeMs = 0L
        SessionRuntimeState.updatePhase(SessionPhase.Idle)

        if (clearNotification) {
            NotificationHelper.cancelAllNotifications(applicationContext)
        } else {
            NotificationHelper.cancelWarningNotification(applicationContext)
            NotificationHelper.showStandbyNotification(applicationContext)
        }
    }

    private fun findVisibleMonitoredPackage(monitoredPackages: Set<String>): String? {
        return ForegroundMonitorPolicy.findVisibleMonitoredPackage(
            monitoredPackages = monitoredPackages,
            windows = captureWindowSnapshots(),
            activeRootPackage = readActiveRootPackage(),
        )
    }

    private fun resolveMonitoredForegroundPackage(settings: TimerSettings): String? {
        val decision = ForegroundMonitorPolicy.evaluateDebounceExpiry(
            monitoredPackages = settings.monitoredPackages,
            windows = captureWindowSnapshots(),
            activeRootPackage = readActiveRootPackage(),
            lastEventPackage = lastEventPackage,
            activeTargetPackage = activeTargetPackage,
        )
        return (decision as? DebounceDecision.KeepMonitoring)?.packageName
    }

    private fun captureWindowSnapshots(): List<WindowSnapshot> {
        return runCatching {
            val rawWindows: List<AccessibilityWindowInfo> =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val all = ArrayList<AccessibilityWindowInfo>()
                    val sparse = windowsOnAllDisplays
                    for (i in 0 until sparse.size()) {
                        all.addAll(sparse.valueAt(i))
                    }
                    all
                } else {
                    windows.orEmpty()
                }

            rawWindows.map { window ->
                val pkg = runCatching {
                    window.root?.packageName?.toString()?.takeIf { it.isNotBlank() }
                }.getOrNull()
                WindowSnapshot(
                    id = window.id,
                    isApplication = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                    packageName = pkg,
                    isActive = window.isActive,
                    isFocused = window.isFocused,
                )
            }
        }.onFailure { error ->
            SessionRuntimeState.appendLog("WINDOW_READ_ERR: ${error.javaClass.simpleName}")
        }.getOrDefault(emptyList())
    }

    private fun readActiveRootPackage(): String? {
        return runCatching {
            rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isInteractive
    }

    private fun disableFromTile() {
        SessionRuntimeState.appendLog("DISABLE_FROM_TILE")
        cleanup(showDisabledNotice = true)
        disableSelf()
        mainHandler.postDelayed({ selfDisabling = false }, SELF_DISABLE_SETTLE_MS)
    }

    private fun stopTimersAndClearState() {
        mainHandler.removeCallbacks(limitReachedRunnable)
        mainHandler.removeCallbacks(graceExpiredRunnable)
        mainHandler.removeCallbacks(nonTargetDebounceRunnable)
        mainHandler.removeCallbacks(statusTickRunnable)

        state = State.IDLE
        activeTargetPackage = null
        activeTargetLabel = ""
        isExtendedSession = false
        sessionStartedAtElapsedRealtimeMs = 0L
        sessionTriggerAtElapsedRealtimeMs = 0L
        warningReturnHomeAtElapsedRealtimeMs = 0L
        SessionRuntimeState.updatePhase(SessionPhase.Idle)
    }

    private fun cleanup(showDisabledNotice: Boolean) {
        if (isCleanedUp) return
        isCleanedUp = true

        unregisterScreenStateReceiver()
        serviceScope.cancel()
        val wasCurrentInstance = instance === this
        if (wasCurrentInstance) {
            instance = null
            SessionRuntimeState.updateServiceConnected(false)
        }

        val performCleanup = {
            stopTimersAndClearState()
            if (showDisabledNotice) {
                // 新しいサービスインスタンスが既に再接続済みなら停止中通知で上書きしない
                if (instance == null) {
                    NotificationHelper.showDisabledNotification(applicationContext)
                }
            } else {
                NotificationHelper.cancelAllNotifications(applicationContext)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            performCleanup()
        } else {
            mainHandler.post(performCleanup)
        }

        SessionTimerTileService.requestTileUpdate(applicationContext)
    }

    companion object {
        private const val STATUS_UPDATE_INTERVAL_MS = 1000L
        private const val SELF_DISABLE_SETTLE_MS = 1500L

        private fun createServiceScope(): CoroutineScope =
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        @Volatile
        private var instance: SessionMonitorService? = null

        @Volatile
        private var selfDisabling: Boolean = false

        fun isServiceRunning(): Boolean = instance != null && !selfDisabling

        fun isSelfDisabling(): Boolean = selfDisabling

        fun requestDisableSelf(context: Context): Boolean {
            val service = instance ?: return false
            selfDisabling = true
            NotificationHelper.showDisabledNotification(context.applicationContext)
            service.mainHandler.post {
                service.disableFromTile()
            }
            return true
        }

        fun requestExtendSession() {
            val service = instance ?: return
            service.mainHandler.post {
                service.extendActiveSession()
            }
        }

        fun requestPauseMonitoring() {
            val service = instance ?: return
            service.mainHandler.post {
                service.pauseMonitoring()
            }
        }
    }
}
