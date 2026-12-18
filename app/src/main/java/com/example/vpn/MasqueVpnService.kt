package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import com.example.data.local.MasqueProfileEntity
import com.example.data.model.CoreSettings
import com.example.data.model.LogLevel
import com.example.data.model.SplitTunnelMode
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.net.DatagramSocket
import java.net.Socket

class MasqueVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnJob: Job? = null
    private var tunInterface: ParcelFileDescriptor? = null

    private val app: MasqueVpnApp
        get() = application as MasqueVpnApp

    private val coreEngine: MasqueCoreEngine
        get() = app.coreEngine

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpnTunnel()
                return START_NOT_STICKY
            }
            ACTION_CONNECT, ACTION_RECONNECT -> {
                val profileId = intent.getLongExtra(EXTRA_PROFILE_ID, -1L)
                startVpnTunnel(profileId)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        VpnRuntimeState.appendLog(LogLevel.WARN, "Системное разрешение VPN отозвано")
        stopVpnTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnTunnel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpnTunnel(requestedProfileId: Long) {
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
                VpnRuntimeState.setState(
                    VpnConnectionState.ERROR,
                    error = "Не выбран профиль MASQUE для подключения"
                )
                VpnRuntimeState.appendLog(LogLevel.ERROR, "Подключение отменено: нет активного профиля")
                stopSelf()
                return@launch
            }

            val settings = repository.getCoreSettingsNow()
            val splitMode = repository.getSplitTunnelModeNow()
            val splitPackages = repository.getSelectedSplitPackagesNow()

            VpnRuntimeState.setState(VpnConnectionState.CONNECTING, profile.name)
            startForegroundWithNotification(
                title = getString(R.string.notification_vpn_connecting, profile.name),
                subtitle = "${profile.serverHost}:${profile.serverPort}"
            )

            val tun = buildTunInterface(profile, settings, splitMode, splitPackages)
            if (tun == null) {
                VpnRuntimeState.setState(
                    VpnConnectionState.ERROR,
                    profile.name,
                    "Не удалось создать TUN-интерфейс Android"
                )
                VpnRuntimeState.appendLog(LogLevel.ERROR, "VpnService.Builder.establish() вернул null")
                stopForegroundCompat()
                stopSelf()
                return@launch
            }

            tunInterface = tun
            VpnRuntimeState.appendLog(
                LogLevel.INFO,
                "TUN-интерфейс создан (MTU: ${settings.mtu}, режим приложений: ${splitMode.code}, выбрано: ${splitPackages.size})"
            )

            val profilesDir = File(filesDir, "profiles").apply { mkdirs() }.absolutePath
            val tunnelConfig = MasqueTunnelConfig(
                profile = profile,
                settings = settings,
                profilesDirPath = profilesDir
            )

            val protector = object : SocketProtector {
                override fun protectTcp(socket: Socket): Boolean = protect(socket)
                override fun protectUdp(socket: DatagramSocket): Boolean = protect(socket)
            }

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
                    VpnRuntimeState.setState(VpnConnectionState.CONNECTED, profile.name)
                    VpnRuntimeState.appendLog(
                        LogLevel.SUCCESS,
                        "MASQUE-туннель активен ($activeTransport · IP: $assignedIp)"
                    )
                    updateNotification(
                        title = getString(R.string.notification_vpn_connected, profile.name),
                        subtitle = "$activeTransport · $assignedIp"
                    )
                }

                override fun onError(message: String) {
                    VpnRuntimeState.setState(VpnConnectionState.ERROR, profile.name, message)
                    VpnRuntimeState.appendLog(LogLevel.ERROR, message)
                }
            }

            coreEngine.startTunnel(tun, tunnelConfig, protector, callbacks)

            // If startTunnel exited cleanly without explicit error, mark disconnected
            if (VpnRuntimeState.connectionState.value != VpnConnectionState.ERROR) {
                VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED, profile.name)
            }
            closeTunInterface()
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun stopVpnTunnel() {
        VpnRuntimeState.setState(VpnConnectionState.DISCONNECTING)
        VpnRuntimeState.appendLog(LogLevel.INFO, "Остановка туннеля MASQUE…")
        vpnJob?.cancel()
        vpnJob = null
        serviceScope.launch {
            coreEngine.stopTunnel()
            closeTunInterface()
            VpnRuntimeState.setState(VpnConnectionState.DISCONNECTED)
            VpnRuntimeState.appendLog(LogLevel.INFO, "Туннель отключён")
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun buildTunInterface(
        profile: MasqueProfileEntity,
        settings: CoreSettings,
        splitMode: SplitTunnelMode,
        splitPackages: List<String>
    ): ParcelFileDescriptor? {
        return runCatching {
            val builder = Builder()
                .setSession("MasqueVPN · ${profile.name}")
                .setMtu(settings.mtu.coerceIn(1200, 1500))
                .setBlocking(false)

            // Parse IPv4 CIDR (default 10.8.0.2/24)
            val (ipv4Addr, ipv4Prefix) = parseCidr(profile.clientIpv4, "10.8.0.2", 24)
            builder.addAddress(ipv4Addr, ipv4Prefix)
            builder.addRoute("0.0.0.0", 0)

            // Optional IPv6 routing
            if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) {
                val (ipv6Addr, ipv6Prefix) = parseCidr(profile.clientIpv6, "fd00::2", 128)
                runCatching {
                    builder.addAddress(ipv6Addr, ipv6Prefix)
                    builder.addRoute("::", 0)
                }
            }

            // DNS servers
            val dnsList = settings.dnsServers
                .split(",", ";", " ")
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .ifEmpty { listOf("1.1.1.1", "9.9.9.9") }
            dnsList.forEach { dns ->
                runCatching { builder.addDnsServer(dns) }
            }

            // Apply per-app Split Tunneling rules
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
                        // Fallback so TUN remains valid while still protecting our own app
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
        runCatching { tunInterface?.close() }
        tunInterface = null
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
            .setSmallIcon(R.mipmap.ic_launcher)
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
            val intent = Intent(context, MasqueVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            context.startService(intent)
        }
    }
}
