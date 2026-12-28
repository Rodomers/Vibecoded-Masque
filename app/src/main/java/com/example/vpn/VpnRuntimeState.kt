package com.example.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.example.core.GoNativeRuntimeGuard
import com.example.data.model.LogLevel
import com.example.data.model.TunnelLogEntry
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reactive runtime state shared across UI screens, Quick Settings Tile, and Home Screen Widgets.
 * Synchronizes seamlessly with the isolated `:vpn` process via package-scoped IPC broadcasts
 * and an atomic runtime snapshot file.
 */
object VpnRuntimeState {
    private const val MAX_LOG_ENTRIES = 120

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var externalUiSyncCallback: ((Context) -> Unit)? = null

    @Volatile
    private var coreSwitchReadyCallback: ((Context, Long) -> Unit)? = null

    @Volatile
    private var lastVpnPid: Int = -1

    private val ipcReceiverRegistered = AtomicBoolean(false)
    private val serviceAlive = AtomicBoolean(false)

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

    private val _loadedGoRuntimeFamily = MutableStateFlow(GoNativeRuntimeGuard.GoRuntimeFamily.NONE)
    val loadedGoRuntimeFamily: StateFlow<GoNativeRuntimeGuard.GoRuntimeFamily> = _loadedGoRuntimeFamily.asStateFlow()

    fun init(
        context: Context,
        onExternalUiSync: (Context) -> Unit,
        onCoreSwitchReady: (Context, Long) -> Unit = { _, _ -> }
    ) {
        val appCtx = context.applicationContext
        appContext = appCtx
        externalUiSyncCallback = onExternalUiSync
        coreSwitchReadyCallback = onCoreSwitchReady

        if (!VpnProcessIpc.isVpnProcess(appCtx)) {
            registerIpcReceiver(appCtx)
            hydrateFromSnapshot(appCtx)
        }
    }

    private fun registerIpcReceiver(context: Context) {
        if (!ipcReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(VpnProcessIpc.ACTION_VPN_STATE_UPDATE)
            addAction(VpnProcessIpc.ACTION_VPN_LOG_APPEND)
            addAction(VpnProcessIpc.ACTION_VPN_STATS_UPDATE)
            addAction(VpnProcessIpc.ACTION_VPN_CORE_SWITCH_READY)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                when (intent?.action) {
                    VpnProcessIpc.ACTION_VPN_STATE_UPDATE -> {
                        val stateName = intent.getStringExtra(VpnProcessIpc.EXTRA_STATE)
                        val state = runCatching { VpnConnectionState.valueOf(stateName.orEmpty()) }
                            .getOrDefault(VpnConnectionState.DISCONNECTED)
                        val profileName = intent.getStringExtra(VpnProcessIpc.EXTRA_PROFILE_NAME)
                            ?.takeIf { it.isNotBlank() }
                        val error = intent.getStringExtra(VpnProcessIpc.EXTRA_ERROR)
                            ?.takeIf { it.isNotBlank() }
                        val alive = intent.getBooleanExtra(VpnProcessIpc.EXTRA_SERVICE_ALIVE, false)
                        val pid = intent.getIntExtra(VpnProcessIpc.EXTRA_VPN_PID, -1)
                        val familyName = intent.getStringExtra(VpnProcessIpc.EXTRA_GO_FAMILY)
                        val family = runCatching {
                            GoNativeRuntimeGuard.GoRuntimeFamily.valueOf(familyName.orEmpty())
                        }.getOrDefault(GoNativeRuntimeGuard.GoRuntimeFamily.NONE)

                        serviceAlive.set(alive)
                        if (pid > 0) lastVpnPid = pid
                        if (family != GoNativeRuntimeGuard.GoRuntimeFamily.NONE || !alive) {
                            _loadedGoRuntimeFamily.value = if (alive) family else GoNativeRuntimeGuard.GoRuntimeFamily.NONE
                        }
                        setState(state, profileName ?: _activeProfileName.value, error)
                    }

                    VpnProcessIpc.ACTION_VPN_LOG_APPEND -> {
                        val levelName = intent.getStringExtra(VpnProcessIpc.EXTRA_LOG_LEVEL)
                        val level = runCatching { LogLevel.valueOf(levelName.orEmpty()) }
                            .getOrDefault(LogLevel.INFO)
                        val msg = intent.getStringExtra(VpnProcessIpc.EXTRA_LOG_MESSAGE).orEmpty()
                        if (msg.isNotBlank()) {
                            appendLog(level, msg)
                        }
                    }

                    VpnProcessIpc.ACTION_VPN_STATS_UPDATE -> {
                        val raw = intent.getStringExtra(VpnProcessIpc.EXTRA_STATS_JSON)
                        VpnProcessIpc.statsFromJsonString(raw)?.let(::updateStats)
                    }

                    VpnProcessIpc.ACTION_VPN_CORE_SWITCH_READY -> {
                        val pendingId = intent.getLongExtra(VpnProcessIpc.EXTRA_PENDING_PROFILE_ID, -1L)
                        val appCtx = appContext ?: ctx.applicationContext
                        runCatching { coreSwitchReadyCallback?.invoke(appCtx, pendingId) }
                    }
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    private fun hydrateFromSnapshot(context: Context) {
        val snapshot = VpnProcessIpc.readSnapshot(context) ?: return
        val alive = snapshot.serviceAlive && VpnProcessIpc.isVpnProcessAlive(context, snapshot.vpnPid)
        if (alive) {
            serviceAlive.set(true)
            lastVpnPid = snapshot.vpnPid
            _loadedGoRuntimeFamily.value = snapshot.goRuntimeFamily
            _trafficStats.value = snapshot.stats
            setState(snapshot.state, snapshot.profileName, snapshot.error)
        } else {
            serviceAlive.set(false)
            lastVpnPid = -1
            _loadedGoRuntimeFamily.value = GoNativeRuntimeGuard.GoRuntimeFamily.NONE
            if (snapshot.state == VpnConnectionState.ERROR && !snapshot.error.isNullOrBlank()) {
                setState(VpnConnectionState.ERROR, snapshot.profileName, snapshot.error)
            } else {
                setState(VpnConnectionState.DISCONNECTED, snapshot.profileName, null)
            }
        }
    }

    fun onVpnProcessExitedForSwitch() {
        serviceAlive.set(false)
        lastVpnPid = -1
        _loadedGoRuntimeFamily.value = GoNativeRuntimeGuard.GoRuntimeFamily.NONE
    }

    fun setServiceAlive(alive: Boolean) {
        serviceAlive.set(alive)
        if (!alive) {
            val cur = _connectionState.value
            if (cur == VpnConnectionState.DISCONNECTING ||
                cur == VpnConnectionState.CONNECTING ||
                cur == VpnConnectionState.CONNECTED
            ) {
                setState(VpnConnectionState.DISCONNECTED, _activeProfileName.value, null)
            }
        }
    }

    fun isServiceAlive(): Boolean {
        val ctx = appContext
        if (ctx != null && !VpnProcessIpc.isVpnProcess(ctx)) {
            if (!VpnProcessIpc.isVpnProcessAlive(ctx, lastVpnPid)) {
                serviceAlive.set(false)
                return false
            }
        }
        return serviceAlive.get()
    }

    /**
     * Reconciles UI state if the OS killed `:vpn`, if a native core crashed inside `:vpn`,
     * or if state was ever left stuck in DISCONNECTING.
     */
    fun reconcileIfServiceDead() {
        val ctx = appContext
        if (ctx != null && !VpnProcessIpc.isVpnProcess(ctx)) {
            val vpnAlive = VpnProcessIpc.isVpnProcessAlive(ctx, lastVpnPid)
            if (!vpnAlive) {
                serviceAlive.set(false)
                lastVpnPid = -1
                _loadedGoRuntimeFamily.value = GoNativeRuntimeGuard.GoRuntimeFamily.NONE
                val crashedSummary = VpnCrashLoopGuard.consumeUncleanNativeCrash(ctx)
                if (crashedSummary != null) {
                    val msg = "Изолированный VPN-процесс ($crashedSummary) аварийно завершился. Приложение стабильно — выберите другой профиль или ядро."
                    appendLog(LogLevel.ERROR, msg)
                    setState(VpnConnectionState.ERROR, _activeProfileName.value, msg)
                    return
                }
                val cur = _connectionState.value
                if (cur != VpnConnectionState.DISCONNECTED && cur != VpnConnectionState.ERROR) {
                    setState(VpnConnectionState.DISCONNECTED, _activeProfileName.value, null)
                }
                return
            }
        }

        val cur = _connectionState.value
        if (!serviceAlive.get() && cur != VpnConnectionState.DISCONNECTED && cur != VpnConnectionState.ERROR) {
            setState(VpnConnectionState.DISCONNECTED, _activeProfileName.value, null)
        }
    }

    fun forceResetToDisconnected() {
        serviceAlive.set(false)
        setState(VpnConnectionState.DISCONNECTED, _activeProfileName.value, null)
    }

    fun setState(
        state: VpnConnectionState,
        profileName: String? = _activeProfileName.value,
        error: String? = null
    ) {
        _connectionState.value = state
        _activeProfileName.value = profileName
        _lastError.value = error
        if (state == VpnConnectionState.DISCONNECTED) {
            _trafficStats.value = TunnelTrafficStats()
        }
        val ctx = appContext
        if (ctx != null) {
            runCatching { externalUiSyncCallback?.invoke(ctx) }
        }
    }

    fun updateStats(stats: TunnelTrafficStats) {
        _trafficStats.value = stats
    }

    private val BEARER_OR_BASIC_REGEX = Regex("(Bearer|Basic)\\s+\\S+", RegexOption.IGNORE_CASE)
    private val PEM_KEY_REGEX = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----")
    private val MLKEM_KEY_REGEX = Regex("mlkem768x25519plus\\.\\S+", RegexOption.IGNORE_CASE)
    private val QUERY_SECRET_REGEX = Regex(
        "([?&](?:token|password|key|pbk|sid|encryption|auth)=)[^&\\s]+",
        RegexOption.IGNORE_CASE
    )
    private val SECRET_KV_REGEX = Regex(
        "(private_?key|pre_?shared_?key|preshared_?key|password|auth_?token|access_?token|token)(\\s*[:=]\\s*)([^\\s,;\"'}&]+)",
        RegexOption.IGNORE_CASE
    )

    internal fun sanitizeLogMessage(message: String): String {
        return message
            .replace(BEARER_OR_BASIC_REGEX, "$1 ***")
            .replace(PEM_KEY_REGEX, "[REDACTED KEY]")
            .replace(MLKEM_KEY_REGEX, "mlkem768x25519plus.[REDACTED]")
            .replace(QUERY_SECRET_REGEX, "$1[REDACTED]")
            .replace(SECRET_KV_REGEX, "$1$2[REDACTED]")
    }

    private val VERBOSE_UI_INFO_PREFIXES = listOf(
        "sing-box профиль:",
        "TUN-интерфейс создан",
        "Автовыбор:",
        "Маршрутизация ",
        "Резервная маршрутизация ",
        "Вручную выбрано ",
        "VLESS с шифрованием ",
        "Нативная библиотека загружена:",
        "Передача конфига в ",
        "DNS ",
        "Разрешение DNS ",
        "Получен ROUTE_ADVERTISEMENT",
        "HTTP/1.1 ROUTE_ADVERTISEMENT",
        "AmneziaWG INI",
        "AmneziaWG UAPI",
        "UAPI:",
        "Приложение свернуто/закрыто"
    )

    private val VERBOSE_CORE_NOISE_MARKERS = listOf(
        "autoDetectInterfaceControl",
        "LocalDNS",
        "getInterfaces",
        "findConnectionOwner",
        "Интерфейс по умолчанию",
        "TUN открыт",
        "Диагностика (6с)",
        "CommandClient",
        "updateDefaultInterface",
        "ConnectionOwner",
        "Ошибка мониторинга сети",
        "Физический интерфейс по умолчанию",
        "inbound/",
        "outbound/",
        "router:",
        "dns:",
        "connection:",
        "network:"
    )

    /**
     * Keeps the in-app tunnel log clean by filtering out low-level core/platform diagnostics
     * (which remain available in Android Studio Logcat in debug builds).
     */
    internal fun shouldDisplayInUiLog(level: LogLevel, message: String): Boolean {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return false

        val isCorePrefixed = trimmed.startsWith("[sing-box]") || trimmed.startsWith("[Xray]")
        if (isCorePrefixed) {
            if (level == LogLevel.INFO) return false
            if (VERBOSE_CORE_NOISE_MARKERS.any { trimmed.contains(it, ignoreCase = true) }) {
                return false
            }
            return true
        }

        if (level == LogLevel.INFO) {
            if (VERBOSE_UI_INFO_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }) {
                return false
            }
        }
        return true
    }

    fun appendLog(level: LogLevel, message: String) {
        val sanitized = sanitizeLogMessage(message)
        if (!shouldDisplayInUiLog(level, sanitized)) return
        _logs.update { current ->
            (current + TunnelLogEntry(level = level, message = sanitized)).takeLast(MAX_LOG_ENTRIES)
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
