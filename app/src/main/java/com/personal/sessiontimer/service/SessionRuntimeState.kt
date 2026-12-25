package com.personal.sessiontimer.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface SessionPhase {
    data object Idle : SessionPhase
    data class Monitoring(
        val packageName: String,
        val appLabel: String,
        val isExtended: Boolean,
        val triggerAtElapsedRealtimeMs: Long,
    ) : SessionPhase

    data class Warning(
        val packageName: String,
        val appLabel: String,
        val returnHomeAtElapsedRealtimeMs: Long,
    ) : SessionPhase
}

object SessionRuntimeState {
    private const val MAX_LOG_ENTRIES = 40

    private val _phase = MutableStateFlow<SessionPhase>(SessionPhase.Idle)
    val phase: StateFlow<SessionPhase> = _phase.asStateFlow()

    private val _isServiceConnected = MutableStateFlow(false)
    val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

    private val _eventLogs = MutableStateFlow<List<String>>(emptyList())
    val eventLogs: StateFlow<List<String>> = _eventLogs.asStateFlow()

    private val logLock = Any()

    fun updatePhase(newPhase: SessionPhase) {
        _phase.value = newPhase
    }

    fun updateServiceConnected(connected: Boolean) {
        _isServiceConnected.value = connected
        if (!connected) {
            _phase.value = SessionPhase.Idle
        }
    }

    fun appendLog(message: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$timestamp $message"
        synchronized(logLock) {
            val updated = ArrayList<String>((_eventLogs.value.size + 1).coerceAtMost(MAX_LOG_ENTRIES))
            updated.add(line)
            val existing = _eventLogs.value
            val takeCount = (MAX_LOG_ENTRIES - 1).coerceAtMost(existing.size)
            for (i in 0 until takeCount) {
                updated.add(existing[i])
            }
            _eventLogs.value = updated
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            _eventLogs.value = emptyList()
        }
    }
}
