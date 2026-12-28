package com.example.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.example.cores.BuildConfig
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreEngineInfo
import com.example.data.model.CoreSettings
import com.example.data.model.CoreSourceType
import com.example.data.model.LogLevel
import com.example.data.model.MasqueEngineMode
import com.example.data.model.SupportedCoreEntry
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnProtocol
import org.json.JSONObject
import java.net.DatagramSocket
import java.net.Socket

data class MasqueTunnelConfig(
    val profile: VpnProfileSpec,
    val settings: CoreSettings,
    val profilesDirPath: String
)

data class TunParams(
    val ipv4Cidr: String,
    val ipv6Cidr: String? = null,
    val mtu: Int = 1280,
    val blocking: Boolean = true,
    val dnsServersOverride: List<String> = emptyList(),
    val hasDefaultRoute: Boolean = true,
    val ipv4Routes: List<String> = emptyList(),
    val ipv6Routes: List<String> = emptyList(),
    val ipv4ExcludeRoutes: List<String> = emptyList(),
    val ipv6ExcludeRoutes: List<String> = emptyList()
)

interface TunFactory {
    fun establishTun(params: TunParams): ParcelFileDescriptor?
    /**
     * Called right before a native core calls [ParcelFileDescriptor.detachFd] to take
     * exclusive ownership of the TUN file descriptor, preventing fdsan double-close crashes.
     */
    fun onTunDetached(pfd: ParcelFileDescriptor) {}
}

interface CoreEventCallbacks {
    fun onLog(level: LogLevel, message: String)
    fun onStatsUpdated(stats: TunnelTrafficStats)
    fun onConnected(activeTransport: String, assignedIp: String)
    fun onError(message: String)
}

interface SocketProtector {
    fun protectTcp(socket: Socket): Boolean
    fun protectUdp(socket: DatagramSocket): Boolean
    fun protectFd(fd: Int): Boolean
}

/**
 * Modular, versioned abstraction for VPN core data planes hosted inside `:cores`
 * (built-in MASQUE HTTP/2, Xray-core, sing-box, AmneziaWG/WireGuard).
 */
interface MasqueCoreEngine {
    val engineInfo: CoreEngineInfo
    val supportedCores: List<SupportedCoreEntry>
        get() = emptyList()

    suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    )

    suspend fun stopTunnel()

    /**
     * Called when Android physical connectivity changes (Wi-Fi <-> LTE or regain after drop)
     * or when waking from Doze/idle.
     * When [hardReset] is `false`, cores should only refresh interface/DNS caches without
     * forcibly closing healthy open connections.
     */
    suspend fun onNetworkChanged(hasNetwork: Boolean, hardReset: Boolean = true) {}

    suspend fun probeLatency(profile: VpnProfileSpec): Long?
}

/**
 * Multi-protocol open-source VPN engine dispatcher hosted in `:cores`:
 * - Unified primary core: `Leadaxe/sing-box-lx` (`libbox*.aar`) — VLESS (incl. mlkem768x25519plus),
 *   XHTTP/WS/gRPC, Hysteria2, TUIC v5, AmneziaWG 2.0/3.x, WireGuard, VMess, Trojan, SS, MASQUE.
 * - MASQUE (RFC 9484): Built-in HTTP/2 Extended CONNECT-IP (zero-weight fallback for Basic Auth / no libbox).
 * - AmneziaWG / WireGuard native core: local `amneziawg*.aar` built from `amnezia-vpn/amneziawg-android`.
 * - Optional fallback: Xray-core `libv2ray.aar` (disabled by default to avoid core duplication).
 */
class HybridMasqueCoreEngine(
    private val http2Engine: NativeMasqueCoreEngine = NativeMasqueCoreEngine(),
    private val xrayEngine: XrayLibV2rayCoreEngine? = null,
    private val singBoxEngine: SingBoxLibboxCoreEngine? = null,
    private val amneziaWgEngine: AmneziaWgCoreEngine? = null,
    private val singBoxAarName: String = "",
    private val singBoxBundledVersion: String = "",
    private val amneziaDetectedVersion: String = "",
    private val xrayAarName: String = "",
    private val xrayBundledVersion: String = "",
    private val xraySkippedAarName: String = "",
    private val singBoxSkippedAarName: String = ""
) : MasqueCoreEngine {

    @Volatile
    private var activeDelegate: MasqueCoreEngine? = null

    private val effectiveSingBoxAarName: String =
        singBoxAarName.ifBlank { singBoxEngine?.bundledAarName.orEmpty() }
            .ifBlank { singBoxSkippedAarName }
            .ifBlank { SingBoxLibboxCoreEngine.AAR_FILE_NAME }

    private val effectiveSingBoxVersion: String =
        singBoxBundledVersion.ifBlank { singBoxEngine?.bundledVersionLabel.orEmpty() }

    private val effectiveXrayAarName: String =
        xrayAarName.ifBlank { xrayEngine?.bundledAarName.orEmpty() }
            .ifBlank { xraySkippedAarName }
            .ifBlank { XrayLibV2rayCoreEngine.AAR_FILE_NAME }

    private val effectiveXrayVersion: String =
        xrayBundledVersion.ifBlank { xrayEngine?.bundledVersionLabel.orEmpty() }

    private val effectiveAmneziaVersion: String =
        amneziaDetectedVersion.ifBlank { BuildConfig.AMNEZIAWG_VERSION }

    override val supportedCores: List<SupportedCoreEntry> = listOf(
        SupportedCoreEntry(
            id = "singbox_libbox",
            name = "sing-box-lx (единое ядро)",
            protocols = listOf(
                VpnProtocol.VLESS,
                VpnProtocol.HYSTERIA2,
                VpnProtocol.TUIC,
                VpnProtocol.AMNEZIA_WG,
                VpnProtocol.WIREGUARD,
                VpnProtocol.VMESS,
                VpnProtocol.TROJAN,
                VpnProtocol.SHADOWSOCKS,
                VpnProtocol.MASQUE,
                VpnProtocol.SOCKS,
                VpnProtocol.HTTP
            ),
            isBundled = singBoxEngine != null,
            aarFileName = effectiveSingBoxAarName,
            repoUrl = SingBoxLibboxCoreEngine.REPO_URL,
            statusLabel = when {
                singBoxEngine != null -> buildString {
                    append("Подключено (")
                    append(effectiveSingBoxAarName)
                    append(") · VLESS/mlkem/XHTTP, Hy2, TUIC v5, AmneziaWG 2.0/3.x, MASQUE")
                }
                singBoxSkippedAarName.isNotBlank() ->
                    "Найден $singBoxSkippedAarName, но пропущен из-за конфликта go.Seq / libgojni.so с $effectiveXrayAarName. Для сборки с sing-box-lx задайте vpn.core.gomobileCore=singbox."
                else ->
                    "Файл libbox*.aar не найден в cores/libs/ или app/libs/ (Leadaxe/sing-box-lx)"
            },
            source = CoreSourceType.LOCAL_AAR,
            versionLabel = if (singBoxEngine != null) effectiveSingBoxVersion else "",
            skippedAarName = singBoxSkippedAarName.takeIf { it.isNotBlank() }
        ),
        SupportedCoreEntry(
            id = "masque_builtin_h2",
            name = "Встроенное ядро MASQUE (HTTP/2 CONNECT-IP)",
            protocols = listOf(VpnProtocol.MASQUE),
            isBundled = true,
            aarFileName = null,
            repoUrl = "https://datatracker.ietf.org/doc/html/rfc9484",
            statusLabel = "Встроено в :cores · по умолчанию для MASQUE (HTTP/2 + HTTP/1.1 Upgrade, IPv4/IPv6, mTLS)",
            source = CoreSourceType.BUILT_IN,
            versionLabel = http2Engine.engineInfo.version
        ),
        SupportedCoreEntry(
            id = "amneziawg_go",
            name = "AmneziaWG (amneziawg-android)",
            protocols = listOf(VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD),
            isBundled = amneziaWgEngine != null,
            aarFileName = BuildConfig.AMNEZIAWG_AAR_NAME.ifBlank { "amneziawg.aar" },
            repoUrl = AmneziaWgCoreEngine.REPO_URL,
            statusLabel = when {
                amneziaWgEngine != null ->
                    "Подключено (${BuildConfig.AMNEZIAWG_AAR_NAME.ifBlank { "amneziawg.aar" }})"
                singBoxEngine != null ->
                    "Не подключено — AmneziaWG/WG работает через libbox*.aar; свой amneziawg*.aar можно положить в cores/libs/"
                else ->
                    "Положите amneziawg*.aar в cores/libs/ (сборка из amnezia-vpn/amneziawg-android)"
            },
            source = CoreSourceType.LOCAL_AAR,
            versionLabel = if (amneziaWgEngine != null && CoreBinaryVersionDetector.isConcreteVersion(effectiveAmneziaVersion)) {
                effectiveAmneziaVersion
            } else {
                ""
            }
        ),
        SupportedCoreEntry(
            id = "xray_libv2ray",
            name = "Xray-core (libv2ray)",
            protocols = listOf(
                VpnProtocol.VLESS,
                VpnProtocol.VMESS,
                VpnProtocol.TROJAN,
                VpnProtocol.SHADOWSOCKS,
                VpnProtocol.WIREGUARD,
                VpnProtocol.SOCKS,
                VpnProtocol.HTTP
            ),
            isBundled = xrayEngine != null,
            aarFileName = effectiveXrayAarName,
            repoUrl = XrayLibV2rayCoreEngine.REPO_URL,
            statusLabel = when {
                xrayEngine != null ->
                    "Подключено ($effectiveXrayAarName) · VLESS/Reality/mlkem, XHTTP, VMess, Trojan, SS"
                xraySkippedAarName.isNotBlank() ->
                    "Найден $xraySkippedAarName, но пропущен из-за конфликта go.Seq / libgojni.so с $effectiveSingBoxAarName. Одновременно в APK может быть только одно gomobile-ядро: для Xray задайте vpn.core.gomobileCore=xray."
                singBoxEngine != null ->
                    "Не подключено: Leadaxe/sing-box-lx уже включает VLESS/mlkem/XHTTP"
                else ->
                    "Опционально: положите libv2ray.aar в cores/libs/ (или ./gradlew :cores:downloadVpnCores)"
            },
            source = if (xrayEngine != null || xraySkippedAarName.isNotBlank()) CoreSourceType.LOCAL_AAR else CoreSourceType.GITHUB_RELEASE,
            versionLabel = if (xrayEngine != null) effectiveXrayVersion else "",
            skippedAarName = xraySkippedAarName.takeIf { it.isNotBlank() }
        )
    )

    override val engineInfo: CoreEngineInfo = run {
        val activeCores = mutableListOf<String>()
        if (singBoxEngine != null) activeCores.add("sing-box-lx")
        activeCores.add("HTTP/2 CONNECT-IP")
        if (amneziaWgEngine != null) activeCores.add("AmneziaWG")
        if (xrayEngine != null) activeCores.add("Xray-core")

        val primaryVersion = listOfNotNull(
            effectiveSingBoxVersion.takeIf { singBoxEngine != null && CoreBinaryVersionDetector.isConcreteVersion(it) },
            effectiveXrayVersion.takeIf { xrayEngine != null && CoreBinaryVersionDetector.isConcreteVersion(it) },
            effectiveAmneziaVersion.takeIf { amneziaWgEngine != null && CoreBinaryVersionDetector.isConcreteVersion(it) }
        ).firstOrNull() ?: http2Engine.engineInfo.version

        http2Engine.engineInfo.copy(
            engineName = activeCores.joinToString(" + "),
            version = primaryVersion,
            protocolSpec = "MASQUE · VLESS/Reality/mlkem/XHTTP · Hy2 · TUIC v5 · AmneziaWG 2.0/3.x · WG · VMess · Trojan · SS",
            isExternalGomobileAar = singBoxEngine != null || xrayEngine != null,
            capabilities = buildList {
                if (singBoxEngine != null) {
                    add("sing-box-lx")
                    add("mlkem768x25519plus")
                    add("XHTTP")
                    add("AmneziaWG 2.0/3.x")
                }
                add("HTTP/2 CONNECT-IP")
                if (amneziaWgEngine != null) add("AmneziaWG (.aar)")
                if (xrayEngine != null) add("Xray-core")
                add("mTLS")
                add("ECH")
            }
        )
    }

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) {
        val decision = selectEngineForProfile(config.profile, config.settings, callbacks)
        val selected = decision.engine
        if (selected == null) {
            callbacks.onError(decision.errorMessage ?: buildMissingCoreErrorMessage(config.profile.vpnProtocol))
            return
        }

        // If user selected sing-box for MASQUE, intercept startup-only unsupported-endpoint errors
        // (e.g. a libbox.aar compiled without masque-client) and seamlessly fall back to Built-in MASQUE.
        val allowSingBoxMasqueFallback = config.profile.vpnProtocol == VpnProtocol.MASQUE &&
            selected === singBoxEngine
        if (allowSingBoxMasqueFallback) {
            var connectedViaSingBox = false
            var unsupportedMasqueReason: String? = null
            val interceptingCallbacks = object : CoreEventCallbacks {
                override fun onLog(level: LogLevel, message: String) = callbacks.onLog(level, message)
                override fun onStatsUpdated(stats: TunnelTrafficStats) = callbacks.onStatsUpdated(stats)
                override fun onConnected(activeTransport: String, assignedIp: String) {
                    connectedViaSingBox = true
                    callbacks.onConnected(activeTransport, assignedIp)
                }
                override fun onError(message: String) {
                    val lower = message.lowercase()
                    val isUnsupportedMasque = !connectedViaSingBox && (
                        lower.contains("unknown endpoint type") ||
                            lower.contains("masque-client") && (lower.contains("unknown") || lower.contains("not supported") || lower.contains("not found"))
                        )
                    if (isUnsupportedMasque) {
                        unsupportedMasqueReason = message
                    } else {
                        callbacks.onError(message)
                    }
                }
            }
            activeDelegate = selected
            try {
                selected.startTunnel(tunFactory, config, protector, interceptingCallbacks)
            } finally {
                activeDelegate = null
            }
            val fallbackReason = unsupportedMasqueReason
            if (fallbackReason != null) {
                callbacks.onLog(
                    LogLevel.WARN,
                    "Текущий libbox.aar не поддерживает masque-client ($fallbackReason) — автопереход на встроенное ядро MASQUE ${http2Engine.engineInfo.version}…"
                )
                activeDelegate = http2Engine
                try {
                    http2Engine.startTunnel(tunFactory, config, protector, callbacks)
                } finally {
                    activeDelegate = null
                }
            }
            return
        }

        activeDelegate = selected
        try {
            selected.startTunnel(tunFactory, config, protector, callbacks)
        } finally {
            activeDelegate = null
        }
    }

    override suspend fun stopTunnel() {
        val current = activeDelegate
        current?.stopTunnel()
        if (current !== http2Engine) {
            http2Engine.stopTunnel()
        }
    }

    override suspend fun onNetworkChanged(hasNetwork: Boolean, hardReset: Boolean) {
        runCatching { activeDelegate?.onNetworkChanged(hasNetwork, hardReset) }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? {
        return http2Engine.probeLatency(profile)
    }

    private data class SelectionResult(
        val engine: MasqueCoreEngine?,
        val errorMessage: String? = null
    )

    private fun selectEngineForProfile(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        callbacks: CoreEventCallbacks
    ): SelectionResult {
        return when (profile.vpnProtocol) {
            VpnProtocol.MASQUE -> {
                if (settings.masqueEngineMode == MasqueEngineMode.SINGBOX) {
                    if (singBoxEngine != null) {
                        callbacks.onLog(
                            LogLevel.INFO,
                            "Маршрутизация MASQUE через ядро sing-box ($effectiveSingBoxAarName · masque-client)"
                        )
                        SelectionResult(singBoxEngine)
                    } else {
                        callbacks.onLog(
                            LogLevel.WARN,
                            "Для MASQUE выбран sing-box, но libbox*.aar не найден — переключение на встроенное ядро MASQUE ${http2Engine.engineInfo.version}"
                        )
                        SelectionResult(http2Engine)
                    }
                } else {
                    callbacks.onLog(
                        LogLevel.INFO,
                        "Маршрутизация MASQUE через отдельное ядро MASQUE ${http2Engine.engineInfo.version} (RFC 9484 · HTTP/2 CONNECT-IP)"
                    )
                    SelectionResult(http2Engine)
                }
            }
            VpnProtocol.VLESS,
            VpnProtocol.VMESS,
            VpnProtocol.TROJAN,
            VpnProtocol.SHADOWSOCKS,
            VpnProtocol.SOCKS,
            VpnProtocol.HTTP -> selectProxyCore(profile, settings, callbacks)
            VpnProtocol.HYSTERIA2, VpnProtocol.TUIC -> {
                if (singBoxEngine != null) {
                    callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро sing-box-lx ($effectiveSingBoxAarName)")
                    SelectionResult(singBoxEngine)
                } else {
                    SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
                }
            }
            VpnProtocol.AMNEZIA_WG -> {
                when {
                    settings.coreBackendMode == CoreBackendMode.SINGBOX && singBoxEngine != null -> {
                        callbacks.onLog(LogLevel.INFO, "Вручную выбрано ядро sing-box-lx ($effectiveSingBoxAarName) для AmneziaWG")
                        SelectionResult(singBoxEngine)
                    }
                    settings.coreBackendMode == CoreBackendMode.SINGBOX && singBoxEngine == null -> {
                        SelectionResult(
                            engine = null,
                            errorMessage = "В настройках выбрано ядро sing-box-lx, но файл libbox*.aar не найден в cores/libs/ или app/libs/."
                        )
                    }
                    amneziaWgEngine != null && BuildConfig.AMNEZIAWG_LOCAL_AAR -> {
                        callbacks.onLog(
                            LogLevel.INFO,
                            "Маршрутизация AmneziaWG через локальную сборку (${BuildConfig.AMNEZIAWG_AAR_NAME.ifBlank { "amneziawg.aar" }})"
                        )
                        SelectionResult(amneziaWgEngine)
                    }
                    singBoxEngine != null && settings.coreBackendMode != CoreBackendMode.XRAY -> {
                        callbacks.onLog(LogLevel.INFO, "Маршрутизация AmneziaWG 2.0/3.x через единое ядро sing-box-lx ($effectiveSingBoxAarName)")
                        SelectionResult(singBoxEngine)
                    }
                    amneziaWgEngine != null -> {
                        callbacks.onLog(
                            LogLevel.INFO,
                            "Маршрутизация AmneziaWG через локальное ядро (${BuildConfig.AMNEZIAWG_AAR_NAME.ifBlank { "amneziawg.aar" }})"
                        )
                        SelectionResult(amneziaWgEngine)
                    }
                    else -> SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
                }
            }
            VpnProtocol.WIREGUARD -> {
                when {
                    settings.coreBackendMode == CoreBackendMode.SINGBOX && singBoxEngine != null -> {
                        callbacks.onLog(LogLevel.INFO, "Вручную выбрано ядро sing-box-lx ($effectiveSingBoxAarName) для WireGuard")
                        SelectionResult(singBoxEngine)
                    }
                    settings.coreBackendMode == CoreBackendMode.SINGBOX && singBoxEngine == null -> {
                        SelectionResult(
                            engine = null,
                            errorMessage = "В настройках выбрано ядро sing-box-lx, но файл libbox*.aar не найден в cores/libs/ или app/libs/."
                        )
                    }
                    amneziaWgEngine != null && BuildConfig.AMNEZIAWG_LOCAL_AAR -> SelectionResult(amneziaWgEngine)
                    singBoxEngine != null && settings.coreBackendMode != CoreBackendMode.XRAY -> {
                        callbacks.onLog(LogLevel.INFO, "Маршрутизация WireGuard через единое ядро sing-box-lx ($effectiveSingBoxAarName)")
                        SelectionResult(singBoxEngine)
                    }
                    amneziaWgEngine != null -> SelectionResult(amneziaWgEngine)
                    xrayEngine != null -> SelectionResult(xrayEngine)
                    else -> SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
                }
            }
        }
    }

    private fun selectProxyCore(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        callbacks: CoreEventCallbacks
    ): SelectionResult {
        val vlessEncryption = extractVlessEncryption(profile)
        val hasVlessEncryption = isMlkemVless(profile)
        val redactedEncryptionLabel = vlessEncryption
            .substringBefore('.')
            .ifBlank { "mlkem768x25519plus" }

        return when (settings.coreBackendMode) {
            CoreBackendMode.XRAY -> {
                if (xrayEngine != null) {
                    if (hasVlessEncryption) {
                        callbacks.onLog(LogLevel.INFO, "VLESS ($redactedEncryptionLabel) → вручную выбрано Xray-core (libv2ray.aar)")
                    } else {
                        callbacks.onLog(LogLevel.INFO, "Вручную выбрано ядро Xray-core (libv2ray.aar) для ${profile.vpnProtocol.displayName}")
                    }
                    SelectionResult(xrayEngine)
                } else {
                    val reason = if (xraySkippedAarName.isNotBlank()) {
                        "В настройках выбрано ядро Xray-core, но $xraySkippedAarName был пропущен при сборке из-за конфликта go.Seq с $effectiveSingBoxAarName. Для сборки с Xray задайте vpn.core.gomobileCore=xray."
                    } else {
                        "В настройках выбрано ядро Xray-core, но этот APK собран без libv2ray.aar (по умолчанию используется единое ядро Leadaxe/sing-box-lx)."
                    }
                    SelectionResult(engine = null, errorMessage = reason)
                }
            }
            CoreBackendMode.SINGBOX -> {
                if (singBoxEngine == null) {
                    return SelectionResult(
                        engine = null,
                        errorMessage = "В настройках выбрано ядро sing-box-lx, но файл libbox*.aar не найден в cores/libs/ или app/libs/."
                    )
                }
                if (hasVlessEncryption) {
                    callbacks.onLog(LogLevel.INFO, "Вручную выбрано sing-box-lx ($effectiveSingBoxAarName) для VLESS ($redactedEncryptionLabel)")
                } else {
                    callbacks.onLog(LogLevel.INFO, "Вручную выбрано ядро sing-box-lx ($effectiveSingBoxAarName) для ${profile.vpnProtocol.displayName}")
                }
                SelectionResult(singBoxEngine)
            }
            CoreBackendMode.AUTO -> {
                when {
                    singBoxEngine != null -> {
                        if (hasVlessEncryption) {
                            callbacks.onLog(LogLevel.INFO, "Автовыбор: VLESS ($redactedEncryptionLabel) → sing-box-lx ($effectiveSingBoxAarName)")
                        } else {
                            callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через единое ядро sing-box-lx ($effectiveSingBoxAarName)")
                        }
                        SelectionResult(singBoxEngine)
                    }
                    xrayEngine != null -> {
                        callbacks.onLog(LogLevel.INFO, "Резервная маршрутизация ${profile.vpnProtocol.displayName} через Xray-core (libv2ray.aar)")
                        SelectionResult(xrayEngine)
                    }
                    else -> SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
                }
            }
        }
    }

    private fun buildMissingCoreErrorMessage(protocol: VpnProtocol): String {
        return when (protocol) {
            VpnProtocol.HYSTERIA2, VpnProtocol.TUIC ->
                "Протокол ${protocol.displayName} требует единое ядро Leadaxe/sing-box-lx: положите libbox*.aar в cores/libs/ (или app/libs/) и пересоберите проект."
            VpnProtocol.AMNEZIA_WG ->
                "Протокол AmneziaWG требует cores/libs/amneziawg*.aar (сборка из amnezia-vpn/amneziawg-android) или libbox*.aar (Leadaxe/sing-box-lx)."
            VpnProtocol.WIREGUARD ->
                "Протокол WireGuard требует cores/libs/amneziawg*.aar или libbox*.aar (Leadaxe/sing-box-lx)."
            else ->
                "Протокол ${protocol.displayName} требует единое ядро Leadaxe/sing-box-lx: скачайте libbox*.aar с github.com/Leadaxe/sing-box-lx в cores/libs/ и пересоберите APK."
        }
    }

    companion object {
        /**
         * Returns the VLESS `encryption` value if explicitly set to something other than `none`.
         */
        fun extractVlessEncryption(profile: VpnProfileSpec): String {
            if (profile.vpnProtocol != VpnProtocol.VLESS || profile.protocolMetaJson.isBlank()) return ""
            return runCatching {
                val meta = JSONObject(profile.protocolMetaJson)
                val rawOutbound = meta.optJSONObject("rawOutbound")
                val rawSettings = rawOutbound?.optJSONObject("settings")
                val enc = listOf(
                    meta.optString("encryption"),
                    rawSettings?.optString("encryption").orEmpty(),
                    rawSettings
                        ?.optJSONArray("vnext")
                        ?.optJSONObject(0)
                        ?.optJSONArray("users")
                        ?.optJSONObject(0)
                        ?.optString("encryption")
                        .orEmpty(),
                    rawOutbound?.optString("encryption").orEmpty()
                ).map { it.trim() }
                    .firstOrNull { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
                    .orEmpty()
                enc
            }.getOrDefault("")
        }

        /**
         * True when a VLESS profile uses post-quantum / non-`none` encryption
         * (e.g. `mlkem768x25519plus.native.0rtt...`), which requires Xray-core (`libv2ray.aar`).
         */
        fun isMlkemVless(profile: VpnProfileSpec): Boolean {
            return extractVlessEncryption(profile).isNotBlank()
        }
    }
}

object MasqueCoreRegistry {
    fun createActiveEngine(
        context: Context,
        singBoxAarName: String = "",
        singBoxBundledVersion: String = "",
        xrayAarName: String = "",
        xrayBundledVersion: String = "",
        xraySkippedAarName: String = "",
        singBoxSkippedAarName: String = ""
    ): MasqueCoreEngine {
        val resolvedSingBoxVersion = CoreBinaryVersionDetector.getCachedVersion(
            context,
            CoreBinaryVersionDetector.CORE_SINGBOX
        )?.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
            ?: singBoxBundledVersion
        val resolvedXrayVersion = CoreBinaryVersionDetector.getCachedVersion(
            context,
            CoreBinaryVersionDetector.CORE_XRAY
        )?.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
            ?: xrayBundledVersion
        val resolvedAmneziaVersion = CoreBinaryVersionDetector.getCachedVersion(
            context,
            CoreBinaryVersionDetector.CORE_AMNEZIA
        )?.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
            ?: BuildConfig.AMNEZIAWG_VERSION

        return HybridMasqueCoreEngine(
            http2Engine = NativeMasqueCoreEngine(),
            xrayEngine = XrayLibV2rayCoreEngine.tryCreate(
                context = context,
                bundledAarName = xrayAarName,
                bundledVersionLabel = resolvedXrayVersion
            ),
            singBoxEngine = SingBoxLibboxCoreEngine.tryCreate(
                context = context,
                bundledAarName = singBoxAarName,
                bundledVersionLabel = resolvedSingBoxVersion
            ),
            amneziaWgEngine = AmneziaWgCoreEngine.tryCreate(context),
            singBoxAarName = singBoxAarName,
            singBoxBundledVersion = resolvedSingBoxVersion,
            amneziaDetectedVersion = resolvedAmneziaVersion,
            xrayAarName = xrayAarName,
            xrayBundledVersion = resolvedXrayVersion,
            xraySkippedAarName = xraySkippedAarName,
            singBoxSkippedAarName = singBoxSkippedAarName
        )
    }
}
