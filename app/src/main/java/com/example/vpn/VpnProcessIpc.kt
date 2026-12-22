package com.example.vpn

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import com.example.core.GoNativeRuntimeGuard
import com.example.core.VpnProfileSpec
import com.example.data.model.CongestionControl
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreSettings
import com.example.data.model.LogLevel
import com.example.data.model.MasqueEngineMode
import com.example.data.model.SingBoxLogLevel
import com.example.data.model.SingBoxTunStack
import com.example.data.model.SplitTunnelMode
import com.example.data.model.TransportMode
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import com.example.data.model.VpnProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Multi-process IPC contract between the UI process (`com.aistudio.masquevpn.krmtqv`)
 * and the isolated VPN engine process (`com.aistudio.masquevpn.krmtqv:vpn`).
 *
 * Isolating `MasqueVpnService` into `:vpn` guarantees:
 * 1. Native VPN cores (`libam-go.so`, `libgojni.so`) NEVER load inside the UI process,
 *    so a native core crash can NEVER crash `MainActivity` or lock the user out on launch.
 * 2. Switching between incompatible Go runtimes (`AmneziaWG` <-> `sing-box`/`Xray`)
 *    cleanly restarts ONLY `:vpn` in ~250ms — zero manual force-close required!
 * 3. Only the UI process accesses Room DB and DataStore Preferences, preventing multi-process
 *    DataStore lock conflicts.
 */
object VpnProcessIpc {

    const val ACTION_VPN_STATE_UPDATE = "com.example.vpn.IPC_STATE_UPDATE"
    const val ACTION_VPN_LOG_APPEND = "com.example.vpn.IPC_LOG_APPEND"
    const val ACTION_VPN_STATS_UPDATE = "com.example.vpn.IPC_STATS_UPDATE"
    const val ACTION_VPN_CORE_SWITCH_READY = "com.example.vpn.IPC_CORE_SWITCH_READY"

    const val EXTRA_STATE = "ipc_state"
    const val EXTRA_PROFILE_NAME = "ipc_profile_name"
    const val EXTRA_ERROR = "ipc_error"
    const val EXTRA_SERVICE_ALIVE = "ipc_service_alive"
    const val EXTRA_VPN_PID = "ipc_vpn_pid"
    const val EXTRA_GO_FAMILY = "ipc_go_family"
    const val EXTRA_LOG_LEVEL = "ipc_log_level"
    const val EXTRA_LOG_MESSAGE = "ipc_log_message"
    const val EXTRA_LOG_TS = "ipc_log_ts"
    const val EXTRA_STATS_JSON = "ipc_stats_json"
    const val EXTRA_PENDING_PROFILE_ID = "ipc_pending_profile_id"

    private const val PAYLOAD_FILE_NAME = "vpn_start_payload.json"
    private const val SNAPSHOT_FILE_NAME = "vpn_runtime_snapshot.json"
    private const val DESIRED_STATE_FILE_NAME = "vpn_desired_state.json"

    data class StartPayload(
        val profileId: Long,
        val profile: VpnProfileSpec,
        val settings: CoreSettings,
        val splitMode: SplitTunnelMode,
        val splitPackages: List<String>
    )

    data class RuntimeSnapshot(
        val state: VpnConnectionState,
        val profileName: String?,
        val error: String?,
        val serviceAlive: Boolean,
        val vpnPid: Int,
        val goRuntimeFamily: GoNativeRuntimeGuard.GoRuntimeFamily,
        val stats: TunnelTrafficStats,
        val updatedAtMs: Long
    )

    fun getCurrentProcessName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        runCatching {
            File("/proc/self/cmdline").readText(Charsets.UTF_8).trim('\u0000', ' ', '\n', '\r')
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

        val pid = Process.myPid()
        val am = context.getSystemService(ActivityManager::class.java)
        return am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName ?: context.packageName
    }

    fun isVpnProcess(context: Context): Boolean {
        return getCurrentProcessName(context).endsWith(":vpn")
    }

    fun isVpnProcessAlive(context: Context, expectedPid: Int = -1): Boolean {
        return runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching false
            val procs = am.runningAppProcesses.orEmpty()
            procs.any { proc ->
                proc.processName.endsWith(":vpn") && (expectedPid <= 0 || proc.pid == expectedPid)
            }
        }.getOrDefault(false)
    }

    fun requiredGoFamilyForProfile(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        singBoxBundled: Boolean = com.example.BuildConfig.SINGBOX_BUNDLED,
        localAmneziaBundled: Boolean = com.example.BuildConfig.AMNEZIAWG_LOCAL_AAR,
        xrayBundled: Boolean = com.example.BuildConfig.XRAY_BUNDLED
    ): GoNativeRuntimeGuard.GoRuntimeFamily {
        return when (profile.vpnProtocol) {
            VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD -> {
                when {
                    settings.coreBackendMode == CoreBackendMode.SINGBOX && singBoxBundled ->
                        GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI
                    localAmneziaBundled -> GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO
                    singBoxBundled && settings.coreBackendMode != CoreBackendMode.XRAY ->
                        GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI
                    profile.vpnProtocol == VpnProtocol.WIREGUARD && xrayBundled ->
                        GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI
                    else -> GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO
                }
            }
            VpnProtocol.MASQUE -> if (settings.masqueEngineMode == MasqueEngineMode.SINGBOX && singBoxBundled) {
                GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI
            } else {
                GoNativeRuntimeGuard.GoRuntimeFamily.NONE
            }
            VpnProtocol.VLESS,
            VpnProtocol.VMESS,
            VpnProtocol.TROJAN,
            VpnProtocol.SHADOWSOCKS,
            VpnProtocol.HYSTERIA2,
            VpnProtocol.TUIC,
            VpnProtocol.SOCKS,
            VpnProtocol.HTTP -> GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI
        }
    }

    fun writeStartPayload(context: Context, payload: StartPayload) {
        val json = JSONObject().apply {
            put("profileId", payload.profileId)
            put("profile", profileToJson(payload.profile))
            put("settings", settingsToJson(payload.settings))
            put("splitMode", payload.splitMode.code)
            put("splitPackages", JSONArray(payload.splitPackages))
        }
        writeAtomic(File(context.applicationContext.filesDir, PAYLOAD_FILE_NAME), json.toString())
    }

    fun readStartPayload(context: Context): StartPayload? {
        return runCatching {
            val file = File(context.applicationContext.filesDir, PAYLOAD_FILE_NAME)
            if (!file.isFile) return@runCatching null
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val pkgsArr = obj.optJSONArray("splitPackages") ?: JSONArray()
            val pkgs = buildList {
                for (i in 0 until pkgsArr.length()) {
                    pkgsArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
            StartPayload(
                profileId = obj.optLong("profileId", -1L),
                profile = jsonToProfile(obj.getJSONObject("profile")),
                settings = jsonToSettings(obj.getJSONObject("settings")),
                splitMode = SplitTunnelMode.fromCode(obj.optString("splitMode")),
                splitPackages = pkgs
            )
        }.getOrNull()
    }

    fun writeSnapshot(context: Context, snapshot: RuntimeSnapshot) {
        runCatching {
            val json = JSONObject().apply {
                put("state", snapshot.state.name)
                put("profileName", snapshot.profileName ?: "")
                put("error", snapshot.error ?: "")
                put("serviceAlive", snapshot.serviceAlive)
                put("vpnPid", snapshot.vpnPid)
                put("goFamily", snapshot.goRuntimeFamily.name)
                put("stats", statsToJson(snapshot.stats))
                put("updatedAtMs", snapshot.updatedAtMs)
            }
            writeAtomic(File(context.applicationContext.filesDir, SNAPSHOT_FILE_NAME), json.toString())
        }
    }

    fun readSnapshot(context: Context): RuntimeSnapshot? {
        return runCatching {
            val file = File(context.applicationContext.filesDir, SNAPSHOT_FILE_NAME)
            if (!file.isFile) return@runCatching null
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val state = runCatching { VpnConnectionState.valueOf(obj.optString("state")) }
                .getOrDefault(VpnConnectionState.DISCONNECTED)
            val family = runCatching {
                GoNativeRuntimeGuard.GoRuntimeFamily.valueOf(obj.optString("goFamily"))
            }.getOrDefault(GoNativeRuntimeGuard.GoRuntimeFamily.NONE)
            RuntimeSnapshot(
                state = state,
                profileName = obj.optString("profileName").ifBlank { null },
                error = obj.optString("error").ifBlank { null },
                serviceAlive = obj.optBoolean("serviceAlive", false),
                vpnPid = obj.optInt("vpnPid", -1),
                goRuntimeFamily = family,
                stats = obj.optJSONObject("stats")?.let(::jsonToStats) ?: TunnelTrafficStats(),
                updatedAtMs = obj.optLong("updatedAtMs", 0L)
            )
        }.getOrNull()
    }

    fun writeUserWantsConnected(context: Context, wantsConnected: Boolean) {
        runCatching {
            val json = JSONObject().apply {
                put("wantsConnected", wantsConnected)
                put("updatedAtMs", System.currentTimeMillis())
            }
            writeAtomic(File(context.applicationContext.filesDir, DESIRED_STATE_FILE_NAME), json.toString())
        }
    }

    fun readUserWantsConnected(context: Context): Boolean {
        return runCatching {
            val file = File(context.applicationContext.filesDir, DESIRED_STATE_FILE_NAME)
            if (!file.isFile) return@runCatching false
            JSONObject(file.readText(Charsets.UTF_8)).optBoolean("wantsConnected", false)
        }.getOrDefault(false)
    }

    /**
     * Deterministic priority score for selecting the primary physical network when multiple
     * non-VPN interfaces (e.g., Wi-Fi + standby cellular) are active simultaneously.
     */
    fun rankPhysicalNetwork(
        validated: Boolean,
        isEthernet: Boolean,
        isWifi: Boolean,
        isCellular: Boolean
    ): Int {
        val base = when {
            isEthernet -> 40
            isWifi -> 30
            isCellular -> 20
            else -> 10
        }
        return if (validated) base * 10 else base
    }

    /**
     * Stability hysteresis when multiple physical networks coexist (e.g., Wi-Fi + standby Cellular).
     * Prevents transient `NET_CAPABILITY_VALIDATED` flickers on Wi-Fi during Doze/background probes
     * from switching primary network to Cellular and tearing down active VPN sockets.
     */
    fun shouldSwitchPrimaryNetwork(
        currentAlive: Boolean,
        currentTransportTier: Int,
        candidateTransportTier: Int,
        candidateValidated: Boolean
    ): Boolean = com.example.core.SingBoxLibboxCoreEngine.shouldSwitchPrimaryNetwork(
        currentAlive = currentAlive,
        currentTransportTier = currentTransportTier,
        candidateTransportTier = candidateTransportTier,
        candidateValidated = candidateValidated
    )

    /**
     * Builds a stable link signature from interface name, non-link-local IP addresses, and DNS servers.
     * Excludes link-local IPv6 (`fe80::`) and normalizes order so routine Android IPv6 RA / DHCP
     * lifetime refreshes never trigger spurious tunnel socket teardowns.
     */
    fun computeStableLinkSignature(
        interfaceName: String?,
        ipAddresses: Collection<String>,
        dnsAddresses: Collection<String>
    ): String {
        val iface = interfaceName?.trim().orEmpty()
        val stableIps = ipAddresses
            .map { it.trim().substringBefore('%') }
            .filter { it.isNotBlank() && !it.startsWith("fe80:", ignoreCase = true) }
            .distinct()
            .sorted()
        val stableDns = dnsAddresses
            .map { it.trim().substringBefore('%') }
            .filter { it.isNotBlank() && !it.startsWith("fe80:", ignoreCase = true) }
            .distinct()
            .sorted()
        return "$iface|${stableIps.joinToString(",")}|${stableDns.joinToString(",")}"
    }

    fun broadcastState(
        context: Context,
        state: VpnConnectionState,
        profileName: String?,
        error: String?,
        serviceAlive: Boolean,
        goFamily: GoNativeRuntimeGuard.GoRuntimeFamily,
        stats: TunnelTrafficStats = TunnelTrafficStats()
    ) {
        val snapshot = RuntimeSnapshot(
            state = state,
            profileName = profileName,
            error = error,
            serviceAlive = serviceAlive,
            vpnPid = Process.myPid(),
            goRuntimeFamily = goFamily,
            stats = stats,
            updatedAtMs = System.currentTimeMillis()
        )
        writeSnapshot(context, snapshot)
        runCatching {
            val intent = Intent(ACTION_VPN_STATE_UPDATE).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_STATE, state.name)
                putExtra(EXTRA_PROFILE_NAME, profileName ?: "")
                putExtra(EXTRA_ERROR, error ?: "")
                putExtra(EXTRA_SERVICE_ALIVE, serviceAlive)
                putExtra(EXTRA_VPN_PID, Process.myPid())
                putExtra(EXTRA_GO_FAMILY, goFamily.name)
            }
            context.sendBroadcast(intent)
        }
    }

    fun broadcastLog(context: Context, level: LogLevel, message: String) {
        runCatching {
            val intent = Intent(ACTION_VPN_LOG_APPEND).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_LOG_LEVEL, level.name)
                putExtra(EXTRA_LOG_MESSAGE, message)
                putExtra(EXTRA_LOG_TS, System.currentTimeMillis())
            }
            context.sendBroadcast(intent)
        }
    }

    fun broadcastStats(context: Context, stats: TunnelTrafficStats) {
        runCatching {
            val intent = Intent(ACTION_VPN_STATS_UPDATE).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_STATS_JSON, statsToJson(stats).toString())
            }
            context.sendBroadcast(intent)
        }
    }

    fun broadcastCoreSwitchReady(context: Context, pendingProfileId: Long) {
        runCatching {
            val intent = Intent(ACTION_VPN_CORE_SWITCH_READY).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_PENDING_PROFILE_ID, pendingProfileId)
            }
            context.sendBroadcast(intent)
        }
    }

    fun statsFromJsonString(raw: String?): TunnelTrafficStats? {
        if (raw.isNullOrBlank()) return null
        return runCatching { jsonToStats(JSONObject(raw)) }.getOrNull()
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun profileToJson(p: VpnProfileSpec): JSONObject = JSONObject().apply {
        put("stableKey", p.stableKey)
        put("name", p.name)
        put("protocol", p.protocol)
        put("serverHost", p.serverHost)
        put("serverPort", p.serverPort)
        put("sni", p.sni)
        put("connectIpPath", p.connectIpPath)
        put("transport", p.transport)
        put("alpn", p.alpn)
        put("clientIpv4", p.clientIpv4)
        put("clientIpv6", p.clientIpv6)
        put("mtu", p.mtu)
        put("dnsServers", p.dnsServers)
        put("authUsername", p.authUsername)
        put("authToken", p.authToken)
        put("clientCertPem", p.clientCertPem)
        put("clientKeyPem", p.clientKeyPem)
        put("caCertPem", p.caCertPem)
        put("echConfig", p.echConfig)
        put("serverPublicKey", p.serverPublicKey)
        put("insecureSkipVerify", p.insecureSkipVerify)
        put("protocolMetaJson", p.protocolMetaJson)
    }

    private fun jsonToProfile(o: JSONObject): VpnProfileSpec = VpnProfileSpec(
        stableKey = o.optString("stableKey"),
        name = o.optString("name"),
        protocol = o.optString("protocol", VpnProtocol.MASQUE.code),
        serverHost = o.optString("serverHost"),
        serverPort = o.optInt("serverPort", 443),
        sni = o.optString("sni"),
        connectIpPath = o.optString("connectIpPath"),
        transport = o.optString("transport", "auto"),
        alpn = o.optString("alpn"),
        clientIpv4 = o.optString("clientIpv4", "10.8.0.2/24"),
        clientIpv6 = o.optString("clientIpv6"),
        mtu = o.optInt("mtu", 1280),
        dnsServers = o.optString("dnsServers"),
        authUsername = o.optString("authUsername"),
        authToken = o.optString("authToken"),
        clientCertPem = o.optString("clientCertPem"),
        clientKeyPem = o.optString("clientKeyPem"),
        caCertPem = o.optString("caCertPem"),
        echConfig = o.optString("echConfig"),
        serverPublicKey = o.optString("serverPublicKey"),
        insecureSkipVerify = o.optBoolean("insecureSkipVerify", false),
        protocolMetaJson = o.optString("protocolMetaJson")
    )

    internal fun settingsToJson(s: CoreSettings): JSONObject = JSONObject().apply {
        put("coreBackendMode", s.coreBackendMode.code)
        put("masqueEngineMode", s.masqueEngineMode.code)
        put("transportMode", s.transportMode.code)
        put("mtu", s.mtu)
        put("congestionControl", s.congestionControl.code)
        put("dnsServers", s.dnsServers)
        put("enableEch", s.enableEch)
        put("enableIpv6", s.enableIpv6)
        put("autoReconnect", s.autoReconnect)
        put("autoStartOnBoot", s.autoStartOnBoot)
        put("backgroundWatchdog", s.backgroundWatchdog)
        put("masqueKeepaliveSec", s.masqueKeepaliveSec)
        put("singBoxTunStack", s.singBoxTunStack.code)
        put("singBoxStrictRoute", s.singBoxStrictRoute)
        put("singBoxSniffing", s.singBoxSniffing)
        put("singBoxLogLevel", s.singBoxLogLevel.code)
        put("singBoxMuxEnabled", s.singBoxMuxEnabled)
        put("awgKeepaliveSec", s.awgKeepaliveSec)
        put("awgOverrideProfileMtu", s.awgOverrideProfileMtu)
        put("awgOverrideProfileDns", s.awgOverrideProfileDns)
    }

    internal fun jsonToSettings(o: JSONObject): CoreSettings = CoreSettings(
        coreBackendMode = CoreBackendMode.fromCode(o.optString("coreBackendMode")),
        mtu = o.optInt("mtu", 1280).coerceIn(1200, 1500),
        dnsServers = o.optString("dnsServers", "1.1.1.1, 9.9.9.9"),
        enableIpv6 = o.optBoolean("enableIpv6", false),
        autoReconnect = o.optBoolean("autoReconnect", true),
        autoStartOnBoot = o.optBoolean("autoStartOnBoot", false),
        backgroundWatchdog = o.optBoolean("backgroundWatchdog", true),
        masqueEngineMode = MasqueEngineMode.fromCode(o.optString("masqueEngineMode")),
        transportMode = TransportMode.fromCode(o.optString("transportMode")),
        congestionControl = CongestionControl.fromCode(o.optString("congestionControl")),
        enableEch = o.optBoolean("enableEch", true),
        masqueKeepaliveSec = o.optInt("masqueKeepaliveSec", 20).coerceIn(10, 120),
        singBoxTunStack = SingBoxTunStack.fromCode(o.optString("singBoxTunStack")),
        singBoxStrictRoute = o.optBoolean("singBoxStrictRoute", false),
        singBoxSniffing = o.optBoolean("singBoxSniffing", true),
        singBoxLogLevel = SingBoxLogLevel.fromCode(o.optString("singBoxLogLevel")),
        singBoxMuxEnabled = o.optBoolean("singBoxMuxEnabled", false),
        awgKeepaliveSec = o.optInt("awgKeepaliveSec", 25).coerceIn(0, 120),
        awgOverrideProfileMtu = o.optBoolean("awgOverrideProfileMtu", false),
        awgOverrideProfileDns = o.optBoolean("awgOverrideProfileDns", false)
    )

    private fun statsToJson(s: TunnelTrafficStats): JSONObject = JSONObject().apply {
        put("rxBytes", s.rxBytes)
        put("txBytes", s.txBytes)
        put("rxBytesPerSec", s.rxBytesPerSec)
        put("txBytesPerSec", s.txBytesPerSec)
        put("connectedSinceMs", s.connectedSinceMs)
        put("activeTransport", s.activeTransport)
        put("assignedIp", s.assignedIp)
    }

    private fun jsonToStats(o: JSONObject): TunnelTrafficStats = TunnelTrafficStats(
        rxBytes = o.optLong("rxBytes", 0L),
        txBytes = o.optLong("txBytes", 0L),
        rxBytesPerSec = o.optLong("rxBytesPerSec", 0L),
        txBytesPerSec = o.optLong("txBytesPerSec", 0L),
        connectedSinceMs = o.optLong("connectedSinceMs", 0L),
        activeTransport = o.optString("activeTransport"),
        assignedIp = o.optString("assignedIp")
    )
}
