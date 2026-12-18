package com.example.vpn

import com.example.data.model.LogLevel
import com.example.data.model.TunnelLogEntry
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-scoped reactive runtime state shared between MasqueVpnService and ViewModels.
 */
object VpnRuntimeState {
    private const val MAX_LOG_ENTRIES = 120

    private val _connectionState = MutableStateFlow(VpnConnectionState.DISCONNECTED)
    val connectionState: StateFlow<VpnConnectionState> = _connectionState.asStateFlow()

    private val _activeProfileName = MutableStateFlow<String?>(null)
    val activeProfileName: StateFlow<String?> = _activeProfileName.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _trafficStats = MutableStateFlow(TunnelTrafficStats())
    val trafficStats: StateFlow<TunnelTrafficStats> = _trafficStats.asStateFlow()

    private val _logs = MutableStateFlow<List<TunnelLogEntry>>(emptyList())
    val logs: StateFlow<List<TunnelLogEntry>> = _logs.asStateFlow()

    fun setState(state: VpnConnectionState, profileName: String? = _activeProfileName.value, error: String? = null) {
        _connectionState.value = state
        _activeProfileName.value = profileName
        _lastError.value = error
        if (state == VpnConnectionState.DISCONNECTED) {
            _trafficStats.value = TunnelTrafficStats()
        }
    }

    fun updateStats(stats: TunnelTrafficStats) {
        _trafficStats.value = stats
    }

    fun appendLog(level: LogLevel, message: String) {
        // Never allow raw PEM private keys, Basic auth, or bearer tokens into logs
        val sanitized = message
            .replace(Regex("(Bearer|Basic)\\s+\\S+", RegexOption.IGNORE_CASE), "$1 ***")
            .replace(Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"), "[REDACTED KEY]")

        _logs.update { current ->
            (current + TunnelLogEntry(level = level, message = sanitized)).takeLast(MAX_LOG_ENTRIES)
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
