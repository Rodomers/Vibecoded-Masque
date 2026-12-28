package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.MasqueVpnApp
import com.example.R
import com.example.core.CoreEventCallbacks
import com.example.core.GoNativeRuntimeGuard
import com.example.core.MasqueCoreEngine
import com.example.core.MasqueTunnelConfig
import com.example.core.SocketProtector
import com.example.core.TunFactory
import com.example.core.TunParams
import com.example.core.VpnProfileSpec
import com.example.data.model.CoreSettings
import com.example.data.model.LogLevel
import com.example.data.model.SplitTunnelMode
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.DatagramSocket
import java.net.Socket

/**
 * Isolated Android [VpnService] running in dedicated `:vpn` process.
 *
 * Key safety invariants:
 * 1. NEVER touches Room DB or DataStore (all config arrives via [VpnProcessIpc.StartPayload]).
 * 2. Calls [startForegroundWithNotification] synchronously inside [onStartCommand] on
 *    [ACTION_CONNECT] / [ACTION_RECONNECT] so Android can NEVER throw
 *    `ForegroundServiceDidNotStartInTimeException`.
 * 3. Supports [ACTION_STOP_AND_EXIT] to cleanly terminate ONLY `:vpn` when switching between
 *    incompatible Go native runtimes (`libam-go.so` <-> `libgojni.so`).
 */
class MasqueVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnJob: Job? = null

    private val tunLock = Any()

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var tunnelEstablishedForAttempt: Boolean = false

    @Volatile
    private var userWantsConnected: Boolean = false

    @Volatile
    private var currentActiveNetwork: Network? = null

    @Volatile
    private var currentState: VpnConnectionState = VpnConnectionState.DISCONNECTED

    @Volatile
    private var currentProfileName: String? = null

    @Volatile
    private var lastStats: TunnelTrafficStats = TunnelTrafficStats()

    @Volatile
    private var isInForeground: Boolean = false

    @Volatile
    private var activeBackgroundWatchdog: Boolean = true

    @Volatile
    private var lastNotificationUpdateElapsedMs: Long = 0L

    @Volatile
    private var lastNotificationText: String = ""

    @Volatile
    private var screenOffElapsedMs: Long = 0L

    @Volatile
    private var lastNetworkRefreshElapsedMs: Long = 0L

    private val perNetworkLinkSignature = java.util.concurrent.ConcurrentHashMap<Network, String>()
    private val pendingBackgroundLogs = ArrayDeque<Pair<LogLevel, String>>()
    private val pendingLogsLock = Any()
    private val networkReadySignal = MutableStateFlow(true)
    private val networkRegainCounter = MutableStateFlow(0L)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var powerReceiver: BroadcastReceiver? = null

    private val app: MasqueVpnApp
        get() = application as MasqueVpnApp

    private val coreEngine: MasqueCoreEngine
        get() = app.coreEngine

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.example.util.AppLocaleManager.wrapContext(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                VpnProcessIpc.writeUserWantsConnected(this, false)
                stopVpnTunnel(exitProcessAfterStop = false)
                return START_NOT_STICKY
            }
            ACTION_STOP_AND_EXIT -> {
                VpnProcessIpc.writeUserWantsConnected(this, false)
                stopVpnTunnel(exitProcessAfterStop = true)
                return START_NOT_STICKY
            }
            ACTION_CONNECT, ACTION_RECONNECT -> {
                // CRITICAL: Must promote to foreground SYNCHRONOUSLY inside onStartCommand
                // right after Context.startForegroundService() to avoid ForegroundServiceDidNotStartInTimeException.
                val quickPayload = VpnProcessIpc.readStartPayload(this)
                val initialProfileName = quickPayload?.profile?.name ?: getString(R.string.app_name)
                val initialSubtitle = quickPayload?.profile?.let {
                    "${it.vpnProtocol.shortBadge} · ${it.serverHost}:${it.serverPort}"
                } ?: getString(R.string.status_connecting)
                startForegroundWithNotification(
                    title = getString(R.string.notification_vpn_connecting, initialProfileName),
                    subtitle = initialSubtitle
                )

                VpnProcessIpc.writeUserWantsConnected(this, true)
                VpnCrashLoopGuard.resetProcessTrip()
                startVpnTunnel()
                return START_STICKY
            }
            ACTION_HEALTH_CHECK -> {
                // Returning to the app: flush any logs buffered while screen was off and push
                // fresh stats — NEVER call server.resetNetwork() on a healthy tunnel (that force-closes
                // active gRPC/HTTP2 streams with ClientConn.Close!).
                flushPendingBackgroundLogs()
                if (currentState == VpnConnectionState.CONNECTED && userWantsConnected) {
                    VpnProcessIpc.broadcastStats(this, lastStats)
                    val cm = getSystemService(ConnectivityManager::class.java)
                    val best = if (cm != null) findBestPhysicalNetwork(cm) else null
                    val prev = currentActiveNetwork
                    if (best != null && prev != null && best != prev && shouldSwitchToCandidate(cm!!, prev, best)) {
                        currentActiveNetwork = best
                        triggerEngineNetworkRefresh(
                            reason = "Обнаружена смена сети после возврата — обновление маршрута",
                            hardReset = true
                        )
                    }
                }
                return if (userWantsConnected) START_STICKY else START_NOT_STICKY
            }
            null -> {
                // System restarted `:vpn` after LMK/OEM background kill.
                // Guard against native crash loops first, then restore automatically if user had VPN ON.
                val crashedSummary = VpnCrashLoopGuard.consumeUncleanNativeCrash(this)
                if (crashedSummary != null) {
                    VpnProcessIpc.writeUserWantsConnected(this, false)
                    val msg = "Аварийное завершение нативного ядра $crashedSummary — автовосстановление отключено для защиты от циклического вылета."
                    reportLog(LogLevel.ERROR, msg)
                    reportState(VpnConnectionState.ERROR, currentProfileName, msg, serviceAlive = false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                val wantsRestore = VpnProcessIpc.readUserWantsConnected(this)
                val quickPayload = VpnProcessIpc.readStartPayload(this)
                val vpnPrepared = runCatching { prepare(this) == null }.getOrDefault(false)
                if (wantsRestore && quickPayload != null && vpnPrepared) {
                    val initialProfileName = quickPayload.profile.name.ifBlank { getString(R.string.app_name) }
                    startForegroundWithNotification(
                        title = getString(R.string.notification_vpn_connecting, initialProfileName),
                        subtitle = getString(R.string.notification_vpn_reconnecting, initialProfileName)
                    )
                    reportLog(
                        LogLevel.WARN,
                        "VPN-служба перезапущена системой в фоне — автоматическое восстановление туннеля…"
                    )
                    VpnCrashLoopGuard.resetProcessTrip()
                    startVpnTunnel()
                    return START_STICKY
                }
                reportState(VpnConnectionState.DISCONNECTED, currentProfileName, null, serviceAlive = false)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> return if (userWantsConnected) START_STICKY else START_NOT_STICKY
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep VPN alive when the user swipes the app away from Recents!
        if (userWantsConnected) {
            reportLog(LogLevel.INFO, "Приложение свернуто/закрыто из списка задач — VPN продолжает работу в фоне")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        VpnProcessIpc.writeUserWantsConnected(this, false)
        reportLog(LogLevel.WARN, "Системное разрешение VPN отозвано")
        stopVpnTunnel(exitProcessAfterStop = false)
        super.onRevoke()
    }

    override fun onDestroy() {
        userWantsConnected = false
        unregisterNetworkMonitor()
        unregisterPowerMonitor()
        closeTunInterface()
        vpnJob?.cancel()
        vpnJob = null
        if (currentState != VpnConnectionState.ERROR) {
            reportState(VpnConnectionState.DISCONNECTED, currentProfileName, null, serviceAlive = false)
        }
        val engineToStop = coreEngine
        val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanupScope.launch {
            try {
                runCatching {
                    withTimeoutOrNull(1_000L) { engineToStop.stopTunnel() }
                }
            } finally {
                cleanupScope.cancel()
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpnTunnel() {
        userWantsConnected = true
        val previousJob = vpnJob
        vpnJob = serviceScope.launch {
            if (previousJob != null) {
                runCatching {
                    withTimeoutOrNull(2_000L) { previousJob.cancelAndJoin() }
                }
            }
            runCatching { withTimeoutOrNull(1_200L) { coreEngine.stopTunnel() } }
            closeTunInterface()

            val payload = VpnProcessIpc.readStartPayload(this@MasqueVpnService)
            if (payload == null) {
                userWantsConnected = false
                val msg = "Не выбран VPN-профиль для подключения"
                reportLog(LogLevel.ERROR, "Подключение отменено: $msg")
                reportState(VpnConnectionState.ERROR, null, msg, serviceAlive = false)
                stopForegroundCompat()
                stopSelf()
                return@launch
            }

            val profile = payload.profile
            val settings = payload.settings
            val splitMode = payload.splitMode
            val splitPackages = payload.splitPackages
            currentProfileName = profile.name

            // Safety net: if `:vpn` somehow already loaded the incompatible Go runtime family,
            // exit cleanly and let the UI process immediately spawn a fresh `:vpn` process!
            val neededFamily = VpnProcessIpc.requiredGoFamilyForProfile(profile, settings)
            val loadedFamily = GoNativeRuntimeGuard.current()
            if (loadedFamily != GoNativeRuntimeGuard.GoRuntimeFamily.NONE &&
                neededFamily != GoNativeRuntimeGuard.GoRuntimeFamily.NONE &&
                loadedFamily != neededFamily
            ) {
                reportLog(
                    LogLevel.INFO,
                    "Перезапуск изолированного VPN-процесса для смены ядра (${loadedFamily.label} → ${neededFamily.label})…"
                )
                userWantsConnected = false
                reportState(VpnConnectionState.CONNECTING, profile.name, null, serviceAlive = false)
                VpnProcessIpc.broadcastCoreSwitchReady(this@MasqueVpnService, payload.profileId)
                stopForegroundCompat()
                stopSelf()
                scheduleProcessExit()
                return@launch
            }

            registerNetworkMonitor()
            registerPowerMonitor()

            val profilesDir = File(filesDir, "profiles").apply { mkdirs() }.absolutePath
            var attempt = 0

            while (isActive && userWantsConnected) {
                attempt++
                // Re-read payload on reconnect in case settings changed
                val latestPayload = VpnProcessIpc.readStartPayload(this@MasqueVpnService) ?: payload
                val curProfile = latestPayload.profile
                val curSettings = latestPayload.settings
                val curSplitMode = latestPayload.splitMode
                val curSplitPackages = latestPayload.splitPackages
                currentProfileName = curProfile.name
                activeBackgroundWatchdog = curSettings.backgroundWatchdog

                reportState(VpnConnectionState.CONNECTING, curProfile.name, null, serviceAlive = true)
                val subtitle = if (attempt == 1) {
                    "${curProfile.vpnProtocol.shortBadge} · ${curProfile.serverHost}:${curProfile.serverPort}"
                } else {
                    "Восстановление соединения (попытка #$attempt)…"
                }
                updateNotification(
                    title = getString(R.string.notification_vpn_connecting, curProfile.name),
                    subtitle = subtitle
                )

                // Wait for a physical internet network before dialing if currently offline
                if (!hasPhysicalInternetNow()) {
                    networkReadySignal.value = false
                    reportLog(
                        LogLevel.WARN,
                        "Нет доступа к сети — ожидание появления Wi-Fi или мобильного интернета…"
                    )
                    updateNotification(
                        title = getString(R.string.notification_vpn_connecting, curProfile.name),
                        subtitle = "Ожидание интернета…"
                    )
                    networkReadySignal.first { it }
                    if (!isActive || !userWantsConnected) break
                    delay(800L)
                    reportLog(LogLevel.INFO, "Сеть восстановлена — переподключаем VPN…")
                }

                val tunnelConfig = MasqueTunnelConfig(
                    profile = curProfile,
                    settings = curSettings,
                    profilesDirPath = profilesDir
                )

                val protector = object : SocketProtector {
                    override fun protectTcp(socket: Socket): Boolean {
                        val protected = protect(socket)
                        return protected || !tunnelEstablishedForAttempt
                    }

                    override fun protectUdp(socket: DatagramSocket): Boolean {
                        val protected = protect(socket)
                        return protected || !tunnelEstablishedForAttempt
                    }

                    override fun protectFd(fd: Int): Boolean {
                        val protected = protect(fd)
                        return protected || !tunnelEstablishedForAttempt
                    }
                }

                val tunFactory = object : TunFactory {
                    override fun establishTun(params: TunParams): ParcelFileDescriptor? {
                        closeTunInterface()
                        val established = buildTunInterface(
                            profile = curProfile,
                            settings = curSettings,
                            splitMode = curSplitMode,
                            splitPackages = curSplitPackages,
                            params = params
                        )
                        if (established != null) {
                            synchronized(tunLock) {
                                tunInterface = established
                                tunnelEstablishedForAttempt = true
                            }
                            reportLog(
                                LogLevel.INFO,
                                "TUN-интерфейс создан (IP: ${params.ipv4Cidr}, MTU: ${params.mtu}, режим приложений: ${curSplitMode.code}, выбрано: ${curSplitPackages.size})"
                            )
                        } else {
                            reportLog(LogLevel.ERROR, "VpnService.Builder.establish() вернул null")
                        }
                        return established
                    }

                    override fun onTunDetached(pfd: ParcelFileDescriptor) {
                        synchronized(tunLock) {
                            if (tunInterface === pfd) {
                                tunInterface = null
                            }
                        }
                    }
                }

                var lastErrorMessage: String? = null
                var wasConnectedInAttempt = false
                // Acquire a short bounded wake lock ONLY for handshake establishment so CPU stays awake
                // during TLS/QUIC/WG negotiation in Doze, then release immediately once connected or failed.
                var handshakeWakeLock: PowerManager.WakeLock? = acquireShortWakeLock("handshake", 15_000L)

                val callbacks = object : CoreEventCallbacks {
                    override fun onLog(level: LogLevel, message: String) {
                        reportLog(level, message)
                    }

                    override fun onStatsUpdated(stats: TunnelTrafficStats) {
                        reportStats(stats)
                        // Skip noisy 1s notification updates while screen is off (saves battery & binder IPC)
                        if (isScreenInteractive()) {
                            updateNotification(
                                title = getString(R.string.notification_vpn_connected, curProfile.name),
                                subtitle = "${stats.activeTransport} · ↓${formatRate(stats.rxBytesPerSec)} ↑${formatRate(stats.txBytesPerSec)}",
                                force = false
                            )
                        }
                    }

                    override fun onConnected(activeTransport: String, assignedIp: String) {
                        wasConnectedInAttempt = true
                        attempt = 0
                        releaseWakeLockQuietly(handshakeWakeLock)
                        handshakeWakeLock = null
                        VpnCrashLoopGuard.clearInFlight(this@MasqueVpnService)
                        reportState(VpnConnectionState.CONNECTED, curProfile.name, null, serviceAlive = true)
                        reportLog(
                            LogLevel.SUCCESS,
                            "Туннель активен ($activeTransport · IP: $assignedIp)"
                        )
                        updateNotification(
                            title = getString(R.string.notification_vpn_connected, curProfile.name),
                            subtitle = "$activeTransport · $assignedIp",
                            force = true
                        )
                    }

                    override fun onError(message: String) {
                        lastErrorMessage = message
                        reportLog(LogLevel.ERROR, message)
                        if (!curSettings.autoReconnect || isFatalNonRetryableError(message)) {
                            VpnProcessIpc.writeUserWantsConnected(this@MasqueVpnService, false)
                            reportState(VpnConnectionState.ERROR, curProfile.name, message, serviceAlive = false)
                        }
                    }
                }

                // Persist synchronous cross-process crash marker BEFORE touching native JNI
                VpnCrashLoopGuard.markNativeStartAttempt(
                    context = this@MasqueVpnService,
                    protocolName = curProfile.vpnProtocol.displayName,
                    profileName = curProfile.name
                )
                try {
                    coreEngine.startTunnel(tunFactory, tunnelConfig, protector, callbacks)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    lastErrorMessage = msg
                    reportLog(LogLevel.ERROR, "Сбой цикла туннеля: $msg")
                } finally {
                    releaseWakeLockQuietly(handshakeWakeLock)
                    handshakeWakeLock = null
                    VpnCrashLoopGuard.clearInFlight(this@MasqueVpnService)
                    closeTunInterface()
                }

                if (!isActive || !userWantsConnected) break

                val fatal = lastErrorMessage?.let(::isFatalNonRetryableError) == true
                if (!curSettings.autoReconnect || fatal) {
                    VpnProcessIpc.writeUserWantsConnected(this@MasqueVpnService, false)
                    if (lastErrorMessage != null) {
                        reportState(VpnConnectionState.ERROR, curProfile.name, lastErrorMessage, serviceAlive = false)
                    } else {
                        reportState(VpnConnectionState.DISCONNECTED, curProfile.name, null, serviceAlive = false)
                    }
                    break
                }

                val backoffSeconds = computeReconnectBackoffSeconds(if (wasConnectedInAttempt) 1 else attempt)
                reportState(VpnConnectionState.CONNECTING, curProfile.name, null, serviceAlive = true)
                reportLog(
                    LogLevel.WARN,
                    "Соединение потеряно. Автовосстановление через ${backoffSeconds}с…"
                )
                updateNotification(
                    title = getString(R.string.notification_vpn_connecting, curProfile.name),
                    subtitle = getString(R.string.notification_vpn_reconnecting, curProfile.name)
                )
                val marker = networkRegainCounter.value
                withTimeoutOrNull(backoffSeconds * 1_000L) {
                    networkRegainCounter.first { it > marker }
                }
            }

            unregisterNetworkMonitor()
            unregisterPowerMonitor()
            closeTunInterface()
            if (!userWantsConnected && currentState != VpnConnectionState.ERROR) {
                reportState(VpnConnectionState.DISCONNECTED, currentProfileName, null, serviceAlive = false)
            }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun stopVpnTunnel(exitProcessAfterStop: Boolean) {
        userWantsConnected = false
        unregisterNetworkMonitor()
        unregisterPowerMonitor()

        if (!exitProcessAfterStop &&
            currentState == VpnConnectionState.DISCONNECTED &&
            vpnJob == null &&
            tunInterface == null
        ) {
            reportState(VpnConnectionState.DISCONNECTED, currentProfileName, null, serviceAlive = false)
            stopForegroundCompat()
            stopSelf()
            return
        }

        if (!exitProcessAfterStop) {
            reportState(VpnConnectionState.DISCONNECTING, currentProfileName, null, serviceAlive = true)
            reportLog(LogLevel.INFO, "Остановка VPN-туннеля…")
        }

        // Close TUN immediately first so blocking tunIn.read() unblocks right away
        closeTunInterface()
        val jobToStop = vpnJob
        vpnJob = null
        jobToStop?.cancel()

        val engineToStop = coreEngine
        val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stopScope.launch {
            try {
                if (jobToStop != null) {
                    runCatching {
                        withTimeoutOrNull(1_200L) { jobToStop.cancelAndJoin() }
                    }
                }
                withTimeoutOrNull(1_000L) {
                    engineToStop.stopTunnel()
                }
            } finally {
                closeTunInterface()
                if (!exitProcessAfterStop) {
                    reportState(VpnConnectionState.DISCONNECTED, currentProfileName, null, serviceAlive = false)
                    reportLog(LogLevel.INFO, "Туннель отключён")
                } else {
                    // Keep state CONNECTING while UI spawns the fresh `:vpn` process
                    reportState(VpnConnectionState.CONNECTING, currentProfileName, null, serviceAlive = false)
                }
                runCatching { stopForegroundCompat() }
                runCatching { stopSelf() }
                if (exitProcessAfterStop) {
                    scheduleProcessExit()
                }
                stopScope.cancel()
            }
        }
    }

    private fun scheduleProcessExit() {
        val exitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        exitScope.launch {
            try {
                delay(150L)
                Process.killProcess(Process.myPid())
            } finally {
                exitScope.cancel()
            }
        }
    }

    private fun reportState(
        state: VpnConnectionState,
        profileName: String?,
        error: String?,
        serviceAlive: Boolean
    ) {
        currentState = state
        if (profileName != null) currentProfileName = profileName
        if (state == VpnConnectionState.DISCONNECTED) {
            lastStats = TunnelTrafficStats()
        }
        VpnProcessIpc.broadcastState(
            context = this,
            state = state,
            profileName = profileName ?: currentProfileName,
            error = error,
            serviceAlive = serviceAlive,
            goFamily = GoNativeRuntimeGuard.current(),
            stats = lastStats
        )
    }

    private fun reportLog(level: LogLevel, message: String) {
        if (com.example.BuildConfig.DEBUG) {
            when (level) {
                LogLevel.ERROR -> android.util.Log.e("VbPN-VPN", message)
                LogLevel.WARN -> android.util.Log.w("VbPN-VPN", message)
                else -> android.util.Log.i("VbPN-VPN", message)
            }
        } else if (level == LogLevel.ERROR || level == LogLevel.WARN) {
            val sanitized = VpnRuntimeState.sanitizeLogMessage(message)
            if (level == LogLevel.ERROR) {
                android.util.Log.e("VbPN-VPN", sanitized)
            } else {
                android.util.Log.w("VbPN-VPN", sanitized)
            }
        }
        if (!VpnRuntimeState.shouldDisplayInUiLog(level, message)) return
        // Avoid waking the UI process via cross-process sendBroadcast() on every log line while
        // the screen is off — buffer in memory and flush once when the screen turns on / app resumes.
        if (isScreenInteractive()) {
            flushPendingBackgroundLogs()
            VpnProcessIpc.broadcastLog(this, level, message)
        } else {
            synchronized(pendingLogsLock) {
                while (pendingBackgroundLogs.size >= 100) {
                    pendingBackgroundLogs.removeFirst()
                }
                pendingBackgroundLogs.addLast(level to message)
            }
        }
    }

    private fun flushPendingBackgroundLogs() {
        val drained = synchronized(pendingLogsLock) {
            if (pendingBackgroundLogs.isEmpty()) return
            val copy = pendingBackgroundLogs.toList()
            pendingBackgroundLogs.clear()
            copy
        }
        drained.forEach { (lvl, msg) ->
            VpnProcessIpc.broadcastLog(this, lvl, msg)
        }
    }

    private fun reportStats(stats: TunnelTrafficStats) {
        lastStats = stats
        // Avoid waking the UI process every second via broadcast IPC while the screen is off
        if (isScreenInteractive()) {
            VpnProcessIpc.broadcastStats(this, stats)
        }
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return true
        return runCatching { pm.isInteractive }.getOrDefault(true)
    }

    private fun acquireShortWakeLock(tagSuffix: String, timeoutMs: Long): PowerManager.WakeLock? {
        return runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return@runCatching null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VbPN:$tagSuffix").apply {
                setReferenceCounted(false)
                acquire(timeoutMs.coerceIn(2_000L, 20_000L))
            }
        }.getOrNull()
    }

    private fun releaseWakeLockQuietly(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock == null) return
        runCatching {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun triggerEngineNetworkRefresh(reason: String, hardReset: Boolean) {
        if (currentState != VpnConnectionState.CONNECTED || !userWantsConnected) return
        val now = SystemClock.elapsedRealtime()
        val minCooldownMs = if (hardReset) 2_000L else 5_000L
        if (now - lastNetworkRefreshElapsedMs < minCooldownMs) return
        lastNetworkRefreshElapsedMs = now
        reportLog(LogLevel.INFO, reason)
        serviceScope.launch {
            val wl = acquireShortWakeLock("net_refresh", 8_000L)
            try {
                runCatching { coreEngine.onNetworkChanged(hasNetwork = true, hardReset = hardReset) }
            } finally {
                releaseWakeLockQuietly(wl)
            }
        }
    }

    private fun registerPowerMonitor() {
        unregisterPowerMonitor()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                when (action) {
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        val pm = getSystemService(PowerManager::class.java)
                        val isIdle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            pm?.isDeviceIdleMode == true
                        } else {
                            false
                        }
                        if (!isIdle && activeBackgroundWatchdog && hasPhysicalInternetNow()) {
                            // Only reset engine if the physical network actually switched during Doze;
                            // calling resetNetwork() unconditionally force-closes live HTTP/2 gRPC streams.
                            val cm = getSystemService(ConnectivityManager::class.java)
                            val best = if (cm != null) findBestPhysicalNetwork(cm) else null
                            val prev = currentActiveNetwork
                            if (best != null && prev != null && best != prev && shouldSwitchToCandidate(cm!!, prev, best)) {
                                currentActiveNetwork = best
                                triggerEngineNetworkRefresh(
                                    reason = "Выход из Doze-режима (сеть изменилась) — обновление маршрута туннеля",
                                    hardReset = true
                                )
                            }
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOffElapsedMs = SystemClock.elapsedRealtime()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        val offSince = screenOffElapsedMs
                        screenOffElapsedMs = 0L
                        flushPendingBackgroundLogs()
                        val sleptMs = if (offSince > 0L) SystemClock.elapsedRealtime() - offSince else 0L
                        if (sleptMs >= 30_000L && activeBackgroundWatchdog && hasPhysicalInternetNow()) {
                            val cm = getSystemService(ConnectivityManager::class.java)
                            val best = if (cm != null) findBestPhysicalNetwork(cm) else null
                            val prev = currentActiveNetwork
                            if (best != null && prev != null && best != prev && shouldSwitchToCandidate(cm!!, prev, best)) {
                                currentActiveNetwork = best
                                triggerEngineNetworkRefresh(
                                    reason = "Пробуждение после простоя (сеть изменилась) — обновление маршрута",
                                    hardReset = true
                                )
                            }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }
            powerReceiver = receiver
        }
    }

    private fun unregisterPowerMonitor() {
        val rec = powerReceiver ?: return
        powerReceiver = null
        runCatching { unregisterReceiver(rec) }
    }

    @Suppress("DEPRECATION")
    private fun findBestPhysicalNetwork(cm: ConnectivityManager): Network? {
        return runCatching {
            var bestNet: Network? = null
            var bestScore = -1
            for (net in cm.allNetworks.orEmpty()) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val lp = cm.getLinkProperties(net)
                val ifName = lp?.interfaceName.orEmpty()
                if (ifName.startsWith("tun", ignoreCase = true)) continue
                val score = VpnProcessIpc.rankPhysicalNetwork(
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                )
                if (score > bestScore) {
                    bestScore = score
                    bestNet = net
                }
            }
            bestNet
        }.getOrNull()
    }

    private fun computeLinkSignature(lp: LinkProperties): String {
        val ips = lp.linkAddresses.mapNotNull { it.address?.hostAddress }
        val dns = lp.dnsServers.mapNotNull { it.hostAddress }
        return VpnProcessIpc.computeStableLinkSignature(lp.interfaceName, ips, dns)
    }

    private fun registerNetworkMonitor() {
        unregisterNetworkMonitor()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        currentActiveNetwork = findBestPhysicalNetwork(cm)
        currentActiveNetwork?.let { net ->
            cm.getLinkProperties(net)?.let { lp ->
                perNetworkLinkSignature[net] = computeLinkSignature(lp)
            }
        }
        networkReadySignal.value = hasPhysicalInternetNow()

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = currentActiveNetwork
                val best = findBestPhysicalNetwork(cm) ?: network
                val wasOffline = !networkReadySignal.value
                networkReadySignal.value = true
                networkRegainCounter.value = networkRegainCounter.value + 1L

                val shouldSwitch = previous == null || (best != previous && shouldSwitchToCandidate(cm, previous, best))
                if (shouldSwitch) {
                    currentActiveNetwork = best
                }

                // Always keep setUnderlyingNetworks(null) so Android follows the active default
                // physical network instead of pinning the VPN to a stale Wi-Fi/cellular handle.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(null) }
                }

                // Only refresh if we came back from offline OR the primary physical network genuinely switched
                // (ignore standby secondary networks appearing while Wi-Fi remains primary!).
                if (wasOffline || (previous != null && shouldSwitch)) {
                    val eventMsg = if (wasOffline) {
                        "Сеть восстановлена — мгновенное обновление маршрута без отключения VPN"
                    } else {
                        "Смена сети (Wi-Fi ↔ LTE) — плавное переключение без разрыва TUN"
                    }
                    triggerEngineNetworkRefresh(eventMsg, hardReset = true)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return
                val previous = currentActiveNetwork
                val best = findBestPhysicalNetwork(cm) ?: return
                if (previous != null && best != previous && shouldSwitchToCandidate(cm, previous, best)) {
                    currentActiveNetwork = best
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                        runCatching { setUnderlyingNetworks(null) }
                    }
                    triggerEngineNetworkRefresh(
                        reason = "Переключение приоритетной сети — обновление маршрута туннеля",
                        hardReset = true
                    )
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val sig = computeLinkSignature(linkProperties)
                val prevSig = perNetworkLinkSignature.put(network, sig)
                // Ignore secondary/standby interfaces completely; only react if PRIMARY interface IP/DNS changed
                val primary = currentActiveNetwork ?: findBestPhysicalNetwork(cm)
                if (primary != null && network != primary) return
                val prevIpPart = prevSig?.substringBeforeLast('|', "").orEmpty()
                val newIpPart = sig.substringBeforeLast('|', "")
                if (prevIpPart.isNotBlank() && newIpPart.isNotBlank() && prevIpPart != newIpPart && hasPhysicalInternetNow()) {
                    // Only reset sockets when the primary interface's IP address actually changed
                    triggerEngineNetworkRefresh(
                        reason = "Изменился IP интерфейса (${linkProperties.interfaceName ?: "net"}) — обновление маршрута",
                        hardReset = true
                    )
                }
            }

            override fun onLost(network: Network) {
                perNetworkLinkSignature.remove(network)
                val previous = currentActiveNetwork
                val nextBest = findBestPhysicalNetwork(cm)
                currentActiveNetwork = nextBest
                if (previous == network && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(null) }
                }
                val stillOnline = nextBest != null || hasPhysicalInternetNow()
                networkReadySignal.value = stillOnline
                if (!stillOnline && userWantsConnected) {
                    reportLog(
                        LogLevel.WARN,
                        "Интернет временно пропал — VPN остаётся активным и восстановится сразу при появлении сети"
                    )
                    val activeName = currentProfileName ?: "VbPN"
                    updateNotification(
                        title = getString(R.string.notification_vpn_connected, activeName),
                        subtitle = getString(R.string.notification_vpn_waiting_network),
                        force = true
                    )
                } else if (stillOnline && userWantsConnected && previous == network && nextBest != null) {
                    triggerEngineNetworkRefresh(
                        reason = "Переключение на резервную сеть — обновление маршрута туннеля",
                        hardReset = true
                    )
                }
            }
        }

        networkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun shouldSwitchToCandidate(
        cm: ConnectivityManager,
        current: Network?,
        candidate: Network
    ): Boolean {
        if (current == null) return true
        if (current == candidate) return false
        val currentCaps = runCatching { cm.getNetworkCapabilities(current) }.getOrNull()
        val candidateCaps = runCatching { cm.getNetworkCapabilities(candidate) }.getOrNull() ?: return false
        val currentAlive = currentCaps != null &&
            currentCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            currentCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val currentTier = transportTier(currentCaps)
        val candidateTier = transportTier(candidateCaps)
        val candidateValidated = candidateCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return VpnProcessIpc.shouldSwitchPrimaryNetwork(
            currentAlive = currentAlive,
            currentTransportTier = currentTier,
            candidateTransportTier = candidateTier,
            candidateValidated = candidateValidated
        )
    }

    private fun transportTier(caps: NetworkCapabilities?): Int {
        if (caps == null) return 0
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 40
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 30
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
            else -> 10
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Drop buffered background logs under memory pressure; do NOT call Libbox.setMemoryLimit(true)
        // because sing-box's 30 MiB / GOGC=10 iOS limit causes severe CPU GC thrashing on Android.
        if (level >= TRIM_MEMORY_BACKGROUND) {
            synchronized(pendingLogsLock) {
                pendingBackgroundLogs.clear()
            }
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        perNetworkLinkSignature.clear()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun hasPhysicalInternetNow(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        return runCatching {
            val active = cm.activeNetwork
            if (active != null) {
                val caps = cm.getNetworkCapabilities(active)
                if (caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    return@runCatching true
                }
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
        }.getOrDefault(true)
    }

    private fun isFatalNonRetryableError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("401") ||
            lower.contains("403") ||
            lower.contains("407") ||
            lower.contains("отклонил авторизацию") ||
            lower.contains("требует ядро") ||
            lower.contains("добавьте файл") ||
            lower.contains("app/libs/") ||
            lower.contains("cores/libs/") ||
            lower.contains("downloadvpncores") ||
            lower.contains("mtls-сертификат") ||
            lower.contains("не найден на сервере") ||
            lower.contains("не поддерживается") ||
            lower.contains("не найден в ") ||
            lower.contains("не найден метод") ||
            lower.contains("несовместимый libbox") ||
            lower.contains("unknown field") ||
            lower.contains("bad config") ||
            lower.contains("parse config") ||
            lower.contains("no such method") ||
            lower.contains("другое go-ядро") ||
            lower.contains("аварийного сбоя") ||
            lower.contains("ошибка разбора конфига") ||
            lower.contains("код ошибки") ||
            lower.contains("вернуло код ошибки") ||
            lower.contains("awgturnon") ||
            lower.contains("wgturnon") ||
            lower.contains("dlopen failed") ||
            lower.contains("unsatisfiedlinkerror") ||
            lower.contains("не удалось загрузить нативную библиотеку")
    }

    private fun computeReconnectBackoffSeconds(attempt: Int): Long {
        return when {
            attempt <= 1 -> 1L
            attempt == 2 -> 2L
            attempt == 3 -> 4L
            attempt == 4 -> 8L
            else -> 12L
        }
    }

    private fun buildTunInterface(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        splitMode: SplitTunnelMode,
        splitPackages: List<String>,
        params: TunParams
    ): ParcelFileDescriptor? {
        return runCatching {
            val builder = Builder()
                .setSession("VbPN · ${profile.name}")
                .setMtu(params.mtu.coerceIn(1200, 1500))
                .setBlocking(params.blocking)

            // Match official org.amnezia.awg.backend.GoBackend.configureAndStartTunnel:
            // only call allowFamily when no default route is installed.
            if (!params.hasDefaultRoute) {
                runCatching { builder.allowFamily(OsConstants.AF_INET) }
                runCatching { builder.allowFamily(OsConstants.AF_INET6) }
            }

            val (ipv4Addr, ipv4Prefix) = parseCidr(
                params.ipv4Cidr.ifBlank { profile.clientIpv4 },
                "10.8.0.2",
                24
            )
            builder.addAddress(ipv4Addr, ipv4Prefix)
            if (params.ipv4Routes.isNotEmpty()) {
                params.ipv4Routes.forEach { cidr ->
                    val (rAddr, rPrefix) = parseCidr(cidr, "0.0.0.0", 0)
                    runCatching { builder.addRoute(rAddr, rPrefix) }
                }
            } else if (params.hasDefaultRoute) {
                builder.addRoute("0.0.0.0", 0)
            }

            val effectiveIpv6 = params.ipv6Cidr?.takeIf { it.isNotBlank() } ?: profile.clientIpv6
            if (settings.enableIpv6 && effectiveIpv6.isNotBlank()) {
                val (ipv6Addr, ipv6Prefix) = parseCidr(effectiveIpv6, "fd00::2", 128)
                runCatching {
                    builder.addAddress(ipv6Addr, ipv6Prefix)
                    if (params.ipv6Routes.isNotEmpty()) {
                        params.ipv6Routes.forEach { cidr ->
                            val (rAddr, rPrefix) = parseCidr(cidr, "::", 0)
                            runCatching { builder.addRoute(rAddr, rPrefix) }
                        }
                    } else if (params.hasDefaultRoute) {
                        builder.addRoute("::", 0)
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                params.ipv4ExcludeRoutes.forEach { cidr ->
                    val (eAddr, ePrefix) = parseCidr(cidr, "", -1)
                    if (eAddr.isNotBlank() && ePrefix in 0..32) {
                        runCatching {
                            builder.excludeRoute(
                                android.net.IpPrefix(java.net.InetAddress.getByName(eAddr), ePrefix)
                            )
                        }
                    }
                }
                if (settings.enableIpv6) {
                    params.ipv6ExcludeRoutes.forEach { cidr ->
                        val (eAddr, ePrefix) = parseCidr(cidr, "", -1)
                        if (eAddr.isNotBlank() && ePrefix in 0..128) {
                            runCatching {
                                builder.excludeRoute(
                                    android.net.IpPrefix(java.net.InetAddress.getByName(eAddr), ePrefix)
                                )
                            }
                        }
                    }
                }
            }

            val rawDns = when {
                params.dnsServersOverride.isNotEmpty() -> params.dnsServersOverride.joinToString(",")
                profile.dnsServers.isNotBlank() -> profile.dnsServers
                else -> settings.dnsServers
            }
            val dnsList = com.example.core.CoreConfigGenerators.parseDnsList(rawDns, allowIpv6 = settings.enableIpv6)
            dnsList.forEach { dns ->
                runCatching { builder.addDnsServer(dns) }
            }

            when (splitMode) {
                SplitTunnelMode.ALL -> {
                    runCatching { builder.addDisallowedApplication(packageName) }
                }
                SplitTunnelMode.BYPASS -> {
                    runCatching { builder.addDisallowedApplication(packageName) }
                    splitPackages.forEach { pkg ->
                        if (pkg != packageName) {
                            runCatching { builder.addDisallowedApplication(pkg) }
                        }
                    }
                }
                SplitTunnelMode.INCLUDE -> {
                    val filtered = splitPackages.filter { it != packageName }
                    if (filtered.isEmpty()) {
                        runCatching { builder.addDisallowedApplication(packageName) }
                    } else {
                        filtered.forEach { pkg ->
                            runCatching { builder.addAllowedApplication(pkg) }
                        }
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            val established = builder.establish()
            if (established != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                runCatching { setUnderlyingNetworks(null) }
            }
            established
        }.getOrNull()
    }

    private fun parseCidr(raw: String, defaultIp: String, defaultPrefix: Int): Pair<String, Int> {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return defaultIp to defaultPrefix
        val parts = trimmed.split("/")
        val ip = parts[0].trim().ifBlank { defaultIp }
        val prefix = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: defaultPrefix
        return ip to prefix
    }

    private fun closeTunInterface() {
        val pfd = synchronized(tunLock) {
            tunnelEstablishedForAttempt = false
            val cur = tunInterface
            tunInterface = null
            cur
        }
        runCatching { pfd?.close() }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_vpn_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_vpn_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MasqueVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_vbpn)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.notification_action_disconnect), disconnectIntent)
            .build()
    }

    private fun startForegroundWithNotification(title: String, subtitle: String) {
        val notification = buildNotification(title, subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isInForeground = true
    }

    private fun updateNotification(title: String, subtitle: String, force: Boolean = true) {
        if (!isInForeground) return
        val combined = "$title|$subtitle"
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (combined == lastNotificationText) return
            if (now - lastNotificationUpdateElapsedMs < 2_500L) return
        }
        lastNotificationText = combined
        lastNotificationUpdateElapsedMs = now
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(title, subtitle))
    }

    private fun stopForegroundCompat() {
        if (isInForeground) {
            isInForeground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun formatRate(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_000_000L -> "%.1f МБ/с".format(bytesPerSec / 1_000_000.0)
        bytesPerSec >= 1_000L -> "%.1f КБ/с".format(bytesPerSec / 1_000.0)
        else -> "$bytesPerSec Б/с"
    }

    companion object {
        private const val CHANNEL_ID = "masque_vpn_tunnel"
        private const val NOTIFICATION_ID = 48401

        const val ACTION_CONNECT = "com.example.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.example.vpn.ACTION_DISCONNECT"
        const val ACTION_RECONNECT = "com.example.vpn.ACTION_RECONNECT"
        const val ACTION_STOP_AND_EXIT = "com.example.vpn.ACTION_STOP_AND_EXIT"
        const val ACTION_HEALTH_CHECK = "com.example.vpn.ACTION_HEALTH_CHECK"
        const val EXTRA_PROFILE_ID = "extra_profile_id"

        fun requestHealthCheckIfAlive(context: Context) {
            if (!VpnProcessIpc.isVpnProcessAlive(context)) return
            val intent = Intent(context, MasqueVpnService::class.java).apply {
                action = ACTION_HEALTH_CHECK
            }
            runCatching { context.startService(intent) }
        }

        fun startConnect(context: Context, profileId: Long) {
            val intent = Intent(context, MasqueVpnService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_PROFILE_ID, profileId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun requestStopAndExitForSwitch(context: Context, pendingProfileId: Long) {
            val intent = Intent(context, MasqueVpnService::class.java).apply {
                action = ACTION_STOP_AND_EXIT
                putExtra(EXTRA_PROFILE_ID, pendingProfileId)
            }
            runCatching { context.startService(intent) }
        }

        fun startDisconnect(context: Context) {
            VpnProcessIpc.writeUserWantsConnected(context, false)
            if (!VpnProcessIpc.isVpnProcessAlive(context) && !VpnRuntimeState.isServiceAlive()) {
                VpnRuntimeState.forceResetToDisconnected()
                return
            }
            val intent = Intent(context, MasqueVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            val sent = runCatching {
                context.startService(intent)
                true
            }.getOrDefault(false)
            if (!sent) {
                VpnRuntimeState.forceResetToDisconnected()
            }
        }
    }
}
