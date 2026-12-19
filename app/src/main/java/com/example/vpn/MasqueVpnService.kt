package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.MasqueVpnApp
import com.example.R
import com.example.core.CoreEventCallbacks
import com.example.core.MasqueCoreEngine
import com.example.core.MasqueTunnelConfig
import com.example.core.SocketProtector
import com.example.core.TunFactory
import com.example.core.TunParams
import com.example.data.local.MasqueProfileEntity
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.DatagramSocket
import java.net.Socket

class MasqueVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnJob: Job? = null

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var userWantsConnected: Boolean = false

    @Volatile
    private var currentActiveNetwork: Network? = null

    private val networkReadySignal = MutableStateFlow(true)
    private val networkRegainCounter = MutableStateFlow(0L)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val app: MasqueVpnApp
        get() = application as MasqueVpnApp

    private val coreEngine: MasqueCoreEngine
        get() = app.coreEngine

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.example.util.AppLocaleManager.wrapContext(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        VpnRuntimeState.setServiceAlive(true)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VpnRuntimeState.setServiceAlive(true)
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpnTunnel(userInitiated = true)
                return START_NOT_STICKY
            }
            ACTION_CONNECT, ACTION_RECONNECT -> {
                VpnCrashLoopGuard.resetProcessTrip()
                val profileId = intent.getLongExtra(EXTRA_PROFILE_ID, -1L)
                startVpnTunnel(profileId)
                return START_NOT_STICKY
            }
            null -> {
                // System restarted the STICKY service after process kill — NEVER restart if the previous run crashed natively!
                val crashedSummary = VpnCrashLoopGuard.consumeUncleanNativeCrash(this)
                if (crashedSummary != null) {
                    serviceScope.launch {
                        runCatching { app.repository.setShouldRestoreVpn(false) }
                    }
                    val msg = "Аварийное завершение нативного ядра $crashedSummary — автовосстановление отключено для защиты от циклического вылета."
                    VpnRuntimeState.appendLog(LogLevel.ERROR, msg)
                    VpnRuntimeState.setState(VpnConnectionState.ERROR, error = msg)
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    val settings = app.repository.getCoreSettingsNow()
                    val shouldRestore = app.repository.getShouldRestoreVpnNow()
                    if (settings.autoReconnect && shouldRestore) {
                        VpnRuntimeState.appendLog(
                            LogLevel.INFO,
                            "Система перезапустила VPN-сервис — восстанавливаем туннель"
                        )
                        startVpnTunnel(-1L)
                    } else {
                        VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED)
                        stopSelf()
                    }
                }
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        VpnRuntimeState.appendLog(LogLevel.WARN, "Системное разрешение VPN отозвано")
        stopVpnTunnel(userInitiated = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        userWantsConnected = false
        unregisterNetworkMonitor()
        closeTunInterface()
        vpnJob?.cancel()
        vpnJob = null
        // Immediately release state synchronously BEFORE cancelling serviceScope so UI can NEVER freeze in DISCONNECTING
        VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED)
        VpnRuntimeState.setServiceAlive(false)
        val engineToStop = coreEngine
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                withTimeoutOrNull(1_200L) { engineToStop.stopTunnel() }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpnTunnel(requestedProfileId: Long) {
        userWantsConnected = true
        vpnJob?.cancel()
        vpnJob = serviceScope.launch {
            coreEngine.stopTunnel()
            closeTunInterface()

            val repository = app.repository
            val profile = if (requestedProfileId > 0L) {
                repository.getProfileById(requestedProfileId)
            } else {
                repository.getActiveProfileNow()
            }

            if (profile == null) {
                userWantsConnected = false
                repository.setShouldRestoreVpn(false)
                VpnRuntimeState.setState(
                    VpnConnectionState.ERROR,
                    error = "Не выбран VPN-профиль для подключения"
                )
                VpnRuntimeState.appendLog(LogLevel.ERROR, "Подключение отменено: нет активного профиля")
                stopSelf()
                return@launch
            }

            // Never mark shouldRestoreVpn=true until the tunnel actually connects cleanly!
            // This prevents START_STICKY crash loops if a native core crashes during startup.
            repository.setShouldRestoreVpn(false)
            registerNetworkMonitor()

            val profilesDir = File(filesDir, "profiles").apply { mkdirs() }.absolutePath
            var attempt = 0

            while (isActive && userWantsConnected) {
                attempt++
                val settings = repository.getCoreSettingsNow()
                val splitMode = repository.getSplitTunnelModeNow()
                val splitPackages = repository.getSelectedSplitPackagesNow()

                VpnRuntimeState.setState(VpnConnectionState.CONNECTING, profile.name)
                val subtitle = if (attempt == 1) {
                    "${profile.vpnProtocol.shortBadge} · ${profile.serverHost}:${profile.serverPort}"
                } else {
                    "Восстановление соединения (попытка #$attempt)…"
                }
                if (attempt == 1) {
                    startForegroundWithNotification(
                        title = getString(R.string.notification_vpn_connecting, profile.name),
                        subtitle = subtitle
                    )
                } else {
                    updateNotification(
                        title = getString(R.string.notification_vpn_connecting, profile.name),
                        subtitle = subtitle
                    )
                }

                // Wait for a physical internet network before dialing if currently offline
                if (!hasPhysicalInternetNow()) {
                    networkReadySignal.value = false
                    VpnRuntimeState.appendLog(
                        LogLevel.WARN,
                        "Нет доступа к сети — ожидание появления Wi-Fi или мобильного интернета…"
                    )
                    updateNotification(
                        title = getString(R.string.notification_vpn_connecting, profile.name),
                        subtitle = "Ожидание интернета…"
                    )
                    networkReadySignal.first { it }
                    if (!isActive || !userWantsConnected) break
                    delay(800L) // Brief stabilization window after interface comes up
                    VpnRuntimeState.appendLog(LogLevel.INFO, "Сеть восстановлена — переподключаем VPN…")
                }

                val tunnelConfig = MasqueTunnelConfig(
                    profile = profile.toCoreProfile(),
                    settings = settings,
                    profilesDirPath = profilesDir
                )

                val protector = object : SocketProtector {
                    override fun protectTcp(socket: Socket): Boolean {
                        val protected = protect(socket)
                        return protected || tunInterface == null
                    }

                    override fun protectUdp(socket: DatagramSocket): Boolean {
                        val protected = protect(socket)
                        return protected || tunInterface == null
                    }

                    override fun protectFd(fd: Int): Boolean {
                        val protected = protect(fd)
                        return protected || tunInterface == null
                    }
                }

                val tunFactory = object : TunFactory {
                    override fun establishTun(params: TunParams): ParcelFileDescriptor? {
                        closeTunInterface()
                        val established = buildTunInterface(
                            profile = profile,
                            settings = settings,
                            splitMode = splitMode,
                            splitPackages = splitPackages,
                            params = params
                        )
                        if (established != null) {
                            tunInterface = established
                            VpnRuntimeState.appendLog(
                                LogLevel.INFO,
                                "TUN-интерфейс создан (IP: ${params.ipv4Cidr}, MTU: ${params.mtu}, режим приложений: ${splitMode.code}, выбрано: ${splitPackages.size})"
                            )
                        } else {
                            VpnRuntimeState.appendLog(LogLevel.ERROR, "VpnService.Builder.establish() вернул null")
                        }
                        return established
                    }
                }

                var lastErrorMessage: String? = null
                var wasConnectedInAttempt = false

                val callbacks = object : CoreEventCallbacks {
                    override fun onLog(level: LogLevel, message: String) {
                        VpnRuntimeState.appendLog(level, message)
                    }

                    override fun onStatsUpdated(stats: TunnelTrafficStats) {
                        VpnRuntimeState.updateStats(stats)
                        updateNotification(
                            title = getString(R.string.notification_vpn_connected, profile.name),
                            subtitle = "${stats.activeTransport} · ↓${formatRate(stats.rxBytesPerSec)} ↑${formatRate(stats.txBytesPerSec)}"
                        )
                    }

                    override fun onConnected(activeTransport: String, assignedIp: String) {
                        wasConnectedInAttempt = true
                        attempt = 0 // Reset backoff counter once stable connection is established
                        VpnCrashLoopGuard.clearInFlight(this@MasqueVpnService)
                        serviceScope.launch {
                            runCatching { repository.setShouldRestoreVpn(true) }
                        }
                        VpnRuntimeState.setState(VpnConnectionState.CONNECTED, profile.name)
                        VpnRuntimeState.appendLog(
                            LogLevel.SUCCESS,
                            "Туннель активен ($activeTransport · IP: $assignedIp)"
                        )
                        updateNotification(
                            title = getString(R.string.notification_vpn_connected, profile.name),
                            subtitle = "$activeTransport · $assignedIp"
                        )
                    }

                    override fun onError(message: String) {
                        lastErrorMessage = message
                        VpnRuntimeState.appendLog(LogLevel.ERROR, message)
                        if (!settings.autoReconnect || isFatalNonRetryableError(message)) {
                            VpnRuntimeState.setState(VpnConnectionState.ERROR, profile.name, message)
                        }
                    }
                }

                // Persist synchronous crash-loop marker BEFORE calling any native JNI engine
                VpnCrashLoopGuard.markNativeStartAttempt(
                    context = this@MasqueVpnService,
                    protocolName = profile.vpnProtocol.displayName,
                    profileName = profile.name
                )
                try {
                    coreEngine.startTunnel(tunFactory, tunnelConfig, protector, callbacks)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    lastErrorMessage = msg
                    VpnRuntimeState.appendLog(LogLevel.ERROR, "Сбой цикла туннеля: $msg")
                } finally {
                    VpnCrashLoopGuard.clearInFlight(this@MasqueVpnService)
                    closeTunInterface()
                }

                if (!isActive || !userWantsConnected) break

                val fatal = lastErrorMessage?.let(::isFatalNonRetryableError) == true
                if (!settings.autoReconnect || fatal) {
                    if (lastErrorMessage != null) {
                        VpnRuntimeState.setState(VpnConnectionState.ERROR, profile.name, lastErrorMessage)
                    } else {
                        VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED, profile.name)
                    }
                    break
                }

                val backoffSeconds = computeReconnectBackoffSeconds(if (wasConnectedInAttempt) 1 else attempt)
                VpnRuntimeState.setState(VpnConnectionState.CONNECTING, profile.name)
                VpnRuntimeState.appendLog(
                    LogLevel.WARN,
                    "Соединение потеряно. Автовосстановление через ${backoffSeconds}с…"
                )
                updateNotification(
                    title = getString(R.string.notification_vpn_connecting, profile.name),
                    subtitle = getString(R.string.notification_vpn_reconnecting, profile.name)
                )
                // Wake up immediately if a new physical network comes online during backoff
                val marker = networkRegainCounter.value
                withTimeoutOrNull(backoffSeconds * 1_000L) {
                    networkRegainCounter.first { it > marker }
                }
            }

            unregisterNetworkMonitor()
            closeTunInterface()
            if (!userWantsConnected && VpnRuntimeState.connectionState.value != VpnConnectionState.ERROR) {
                VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED, profile.name)
            }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun stopVpnTunnel(userInitiated: Boolean) {
        userWantsConnected = false
        unregisterNetworkMonitor()

        if (userInitiated) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { app.repository.setShouldRestoreVpn(false) }
            }
        }

        if (VpnRuntimeState.connectionState.value == VpnConnectionState.DISCONNECTED &&
            vpnJob == null &&
            tunInterface == null
        ) {
            stopForegroundCompat()
            stopSelf()
            return
        }
        VpnRuntimeState.setState(VpnConnectionState.DISCONNECTING)
        VpnRuntimeState.appendLog(LogLevel.INFO, "Остановка VPN-туннеля…")
        // Close TUN immediately first so blocking tunIn.read() unblocks right away
        closeTunInterface()
        vpnJob?.cancel()
        vpnJob = null

        val engineToStop = coreEngine
        // Run teardown on an independent IO scope so serviceScope cancellation can never prevent DISCONNECTED transition
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(1_200L) {
                    engineToStop.stopTunnel()
                }
            } finally {
                closeTunInterface()
                VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED)
                VpnRuntimeState.appendLog(LogLevel.INFO, "Туннель отключён")
                runCatching { stopForegroundCompat() }
                runCatching { stopSelf() }
            }
        }
    }

    private fun registerNetworkMonitor() {
        unregisterNetworkMonitor()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        networkReadySignal.value = hasPhysicalInternetNow()

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = currentActiveNetwork
                currentActiveNetwork = network
                val wasOffline = !networkReadySignal.value
                networkReadySignal.value = true
                networkRegainCounter.value = networkRegainCounter.value + 1L

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(arrayOf(network)) }
                }

                // Keep TUN alive — notify active core for instantaneous socket reset / roaming (like v2rayNG / sing-box)
                if (wasOffline || (previous != null && previous != network)) {
                    val eventMsg = if (wasOffline) {
                        "Сеть восстановлена — мгновенное обновление маршрута без отключения VPN"
                    } else {
                        "Смена сети (Wi-Fi ↔ LTE) — плавное переключение без разрыва TUN"
                    }
                    VpnRuntimeState.appendLog(LogLevel.INFO, eventMsg)
                    if (VpnRuntimeState.connectionState.value == VpnConnectionState.CONNECTED) {
                        serviceScope.launch {
                            coreEngine.onNetworkChanged(hasNetwork = true)
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (currentActiveNetwork == network) {
                    currentActiveNetwork = null
                }
                val stillOnline = hasPhysicalInternetNow()
                networkReadySignal.value = stillOnline
                if (!stillOnline && userWantsConnected) {
                    // Do NOT tear down the TUN interface on transient signal loss — keep VPN up so recovery is instant!
                    VpnRuntimeState.appendLog(
                        LogLevel.WARN,
                        "Интернет временно пропал — VPN остаётся активным и восстановится сразу при появлении сети"
                    )
                    val activeName = VpnRuntimeState.activeProfileName.value ?: "VbPN"
                    updateNotification(
                        title = getString(R.string.notification_vpn_connected, activeName),
                        subtitle = getString(R.string.notification_vpn_waiting_network)
                    )
                }
            }
        }

        networkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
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
            lower.contains("ошибка разбора конфига")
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
        profile: MasqueProfileEntity,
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

            val (ipv4Addr, ipv4Prefix) = parseCidr(
                params.ipv4Cidr.ifBlank { profile.clientIpv4 },
                "10.8.0.2",
                24
            )
            builder.addAddress(ipv4Addr, ipv4Prefix)
            builder.addRoute("0.0.0.0", 0)

            val effectiveIpv6 = params.ipv6Cidr?.takeIf { it.isNotBlank() } ?: profile.clientIpv6
            if (settings.enableIpv6 && effectiveIpv6.isNotBlank()) {
                val (ipv6Addr, ipv6Prefix) = parseCidr(effectiveIpv6, "fd00::2", 128)
                runCatching {
                    builder.addAddress(ipv6Addr, ipv6Prefix)
                    builder.addRoute("::", 0)
                }
            }

            val dnsList = when {
                params.dnsServersOverride.isNotEmpty() -> params.dnsServersOverride
                profile.dnsServers.isNotBlank() -> profile.dnsServers.split(",", ";", " ")
                else -> settings.dnsServers.split(",", ";", " ")
            }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                setUnderlyingNetworks(null)
            }

            builder.establish()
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
        val pfd = tunInterface
        tunInterface = null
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
    }

    private fun updateNotification(title: String, subtitle: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(title, subtitle))
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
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
        const val EXTRA_PROFILE_ID = "extra_profile_id"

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

        fun startDisconnect(context: Context) {
            if (!VpnRuntimeState.isServiceAlive()) {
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
