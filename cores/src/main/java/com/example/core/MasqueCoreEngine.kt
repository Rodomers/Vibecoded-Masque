package com.example.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.example.cores.BuildConfig
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreEngineInfo
import com.example.data.model.CoreSettings
import com.example.data.model.CoreSourceType
import com.example.data.model.LogLevel
import com.example.data.model.SupportedCoreEntry
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnProtocol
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
    val hasDefaultRoute: Boolean = true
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
 * (MASQUE, Xray-core, sing-box, AmneziaWG/WireGuard).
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
     * Called when Android physical connectivity changes (Wi-Fi <-> LTE or regain after drop).
     * Cores that support seamless network roaming (sing-box resetNetwork, AmneziaWG socket re-protect)
     * recover instantaneously without tearing down the TUN interface.
     */
    suspend fun onNetworkChanged(hasNetwork: Boolean) {}

    suspend fun probeLatency(profile: VpnProfileSpec): Long?
}

/**
 * Multi-protocol open-source VPN engine dispatcher hosted in `:cores`:
 * - MASQUE (RFC 9484): Built-in HTTP/2 Extended CONNECT-IP + bundled Go `masque.aar` (Next1971/masque-vpn)
 * - AmneziaWG / WireGuard: Maven Central `com.zaneschepke:amneziawg-android:2.3.7`
 * - VLESS / Reality / VMess / Trojan / Shadowsocks / SOCKS5 / HTTP: `libv2ray.aar` (Xray-core) or `libbox.aar` (sing-box)
 * - Hysteria2 / TUIC v5: `libbox.aar` (sing-box)
 */
class HybridMasqueCoreEngine(
    private val gomobileEngine: GomobileMasqueCoreEngine?,
    private val http2Engine: NativeMasqueCoreEngine = NativeMasqueCoreEngine(),
    private val xrayEngine: XrayLibV2rayCoreEngine? = null,
    private val singBoxEngine: SingBoxLibboxCoreEngine? = null,
    private val amneziaWgEngine: AmneziaWgCoreEngine? = null
) : MasqueCoreEngine {

    @Volatile
    private var activeDelegate: MasqueCoreEngine? = null

    override val supportedCores: List<SupportedCoreEntry> = listOf(
        SupportedCoreEntry(
            id = "masque_builtin_h2",
            name = "Встроенное ядро MASQUE (HTTP/2 CONNECT-IP)",
            protocols = listOf(VpnProtocol.MASQUE),
            isBundled = true,
            aarFileName = null,
            repoUrl = "https://datatracker.ietf.org/doc/html/rfc9484",
            statusLabel = "Встроено в :cores · активно (Xray/3x-ui Basic Auth + RFC 8441/9484)",
            source = CoreSourceType.BUILT_IN,
            versionLabel = http2Engine.engineInfo.version
        ),
        SupportedCoreEntry(
            id = "masque_go_aar",
            name = "Go-ядро masque.aar (Next1971/masque-vpn)",
            protocols = listOf(VpnProtocol.MASQUE),
            isBundled = gomobileEngine != null,
            aarFileName = "masque.aar",
            repoUrl = "https://github.com/Next1971/masque-vpn",
            statusLabel = when {
                gomobileEngine != null -> "Подключено (QUIC HTTP/3 + HTTP/2 mTLS)"
                singBoxEngine != null || xrayEngine != null ->
                    "Уступило место sing-box/Xray (1 gomobile .aar на APK); MASQUE работает через встроенное HTTP/2"
                else -> "Поместите masque.aar в app/libs/ и задайте vpn.core.gomobileCore=masque"
            },
            source = CoreSourceType.LOCAL_AAR,
            versionLabel = BuildConfig.BUNDLED_CORE_VERSION
        ),
        SupportedCoreEntry(
            id = "amneziawg_go",
            name = "AmneziaWG / WireGuard Go",
            protocols = listOf(VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD),
            isBundled = amneziaWgEngine != null,
            aarFileName = AmneziaWgCoreEngine.MAVEN_ARTIFACT,
            repoUrl = AmneziaWgCoreEngine.REPO_URL,
            statusLabel = if (amneziaWgEngine != null) {
                "Подключено из Maven Central · активно"
            } else {
                "Включите vpn.core.enableAmneziaWg=true в gradle.properties"
            },
            source = CoreSourceType.MAVEN_CENTRAL,
            versionLabel = "2.3.7"
        ),
        SupportedCoreEntry(
            id = "xray_libv2ray",
            name = "Xray-core (AndroidLibXrayLite)",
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
            aarFileName = XrayLibV2rayCoreEngine.AAR_FILE_NAME,
            repoUrl = XrayLibV2rayCoreEngine.REPO_URL,
            statusLabel = when {
                xrayEngine != null -> "Подключено из cores/libs/ · активно"
                singBoxEngine != null -> "Протоколы Xray обслуживает sing-box (1 gomobile .aar на APK)"
                else -> "Скачайте одной командой: ./gradlew :cores:downloadVpnCores"
            },
            source = CoreSourceType.GITHUB_RELEASE,
            versionLabel = BuildConfig.XRAY_RELEASE_TAG.ifBlank { "v26.12.11" }
        ),
        SupportedCoreEntry(
            id = "singbox_libbox",
            name = "sing-box (libbox)",
            protocols = listOf(
                VpnProtocol.HYSTERIA2,
                VpnProtocol.TUIC,
                VpnProtocol.VLESS,
                VpnProtocol.VMESS,
                VpnProtocol.TROJAN,
                VpnProtocol.SHADOWSOCKS,
                VpnProtocol.WIREGUARD,
                VpnProtocol.SOCKS,
                VpnProtocol.HTTP
            ),
            isBundled = singBoxEngine != null,
            aarFileName = SingBoxLibboxCoreEngine.AAR_FILE_NAME,
            repoUrl = SingBoxLibboxCoreEngine.REPO_URL,
            statusLabel = if (singBoxEngine != null) {
                "Подключено · активно (CommandServer / libbox 1.12–1.14)"
            } else {
                "Положите libbox.aar в cores/libs/ (см. cores/README_CORES.md)"
            },
            source = CoreSourceType.LOCAL_AAR,
            versionLabel = "libbox"
        )
    )

    override val engineInfo: CoreEngineInfo = run {
        val activeCores = mutableListOf("HTTP/2 CONNECT-IP")
        if (gomobileEngine != null) activeCores.add("masque.aar")
        if (amneziaWgEngine != null) activeCores.add("AmneziaWG")
        if (xrayEngine != null) activeCores.add("Xray-core")
        if (singBoxEngine != null) activeCores.add("sing-box")

        if (gomobileEngine != null) {
            CoreEngineInfo(
                engineName = activeCores.joinToString(" + "),
                version = "${gomobileEngine.engineInfo.version} · :cores",
                protocolSpec = "MASQUE · AmneziaWG/WG · VLESS/Reality · VMess · Trojan · SS · Hy2 · TUIC",
                isExternalGomobileAar = true,
                abi = gomobileEngine.engineInfo.abi,
                capabilities = buildList {
                    add("HTTP/3 QUIC (masque.aar)")
                    add("HTTP/2 CONNECT-IP")
                    if (amneziaWgEngine != null) add("AmneziaWG / WireGuard")
                    if (xrayEngine != null) add("Xray-core")
                    if (singBoxEngine != null) add("sing-box")
                    add("mTLS")
                    add("ECH")
                }
            )
        } else {
            http2Engine.engineInfo.copy(
                engineName = activeCores.joinToString(" + "),
                protocolSpec = "MASQUE · AmneziaWG/WG · VLESS/Reality · VMess · Trojan · SS · Hy2 · TUIC"
            )
        }
    }

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) {
        val selected = selectEngineForProfile(config.profile, config.settings, callbacks)
        if (selected == null) {
            callbacks.onError(buildMissingCoreErrorMessage(config.profile.vpnProtocol))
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

    override suspend fun onNetworkChanged(hasNetwork: Boolean) {
        runCatching { activeDelegate?.onNetworkChanged(hasNetwork) }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? {
        return http2Engine.probeLatency(profile)
    }

    private fun selectEngineForProfile(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        callbacks: CoreEventCallbacks
    ): MasqueCoreEngine? {
        return when (profile.vpnProtocol) {
            VpnProtocol.MASQUE -> selectMasqueEngine(profile, settings, callbacks)
            VpnProtocol.VLESS, VpnProtocol.VMESS, VpnProtocol.TROJAN, VpnProtocol.SHADOWSOCKS, VpnProtocol.SOCKS, VpnProtocol.HTTP -> {
                when {
                    xrayEngine != null -> {
                        callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро Xray-core (libv2ray.aar)")
                        xrayEngine
                    }
                    singBoxEngine != null -> {
                        callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро sing-box (libbox.aar)")
                        singBoxEngine
                    }
                    else -> null
                }
            }
            VpnProtocol.HYSTERIA2, VpnProtocol.TUIC -> {
                singBoxEngine?.also {
                    callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро sing-box (libbox.aar)")
                }
            }
            VpnProtocol.AMNEZIA_WG -> {
                amneziaWgEngine?.also {
                    callbacks.onLog(LogLevel.INFO, "Маршрутизация AmneziaWG через встроенный Maven-модуль amneziawg-android")
                }
            }
            VpnProtocol.WIREGUARD -> {
                when {
                    amneziaWgEngine != null -> amneziaWgEngine
                    singBoxEngine != null -> singBoxEngine
                    xrayEngine != null -> xrayEngine
                    else -> null
                }
            }
        }
    }

    private fun selectMasqueEngine(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        callbacks: CoreEventCallbacks
    ): MasqueCoreEngine {
        val go = gomobileEngine
        return when (settings.coreBackendMode) {
            CoreBackendMode.BUILTIN_H2 -> {
                callbacks.onLog(LogLevel.INFO, "Вручную выбрано встроенное ядро (HTTP/2 Extended CONNECT-IP RFC 8441/9484)")
                http2Engine
            }
            CoreBackendMode.GOMOBILE_AAR -> {
                if (go != null) {
                    callbacks.onLog(LogLevel.INFO, "Вручную выбрано Go-ядро masque.aar (QUIC HTTP/3 + HTTP/2)")
                    go
                } else {
                    callbacks.onLog(LogLevel.WARN, "Ядро masque.aar недоступно на этом ABI — переключение на встроенное ядро HTTP/2")
                    http2Engine
                }
            }
            CoreBackendMode.AUTO -> {
                if (go == null) return http2Engine
                val usesXrayBasicAuthOrCustomPath = profile.hasBasicAuth ||
                    (profile.authToken.isNotBlank() && !profile.hasMtlsCredentials) ||
                    (!profile.hasMtlsCredentials && !profile.connectIpPath.equals("/vpn", ignoreCase = true))

                if (profile.hasMtlsCredentials && !usesXrayBasicAuthOrCustomPath) {
                    callbacks.onLog(LogLevel.INFO, "Автовыбор: Go-ядро masque.aar (QUIC HTTP/3 + mTLS) для профиля «${profile.name}»")
                    go
                } else {
                    callbacks.onLog(LogLevel.INFO, "Автовыбор: встроенное ядро HTTP/2 CONNECT-IP для Xray/Basic-Auth профиля «${profile.name}»")
                    http2Engine
                }
            }
        }
    }

    private fun buildMissingCoreErrorMessage(protocol: VpnProtocol): String {
        return when (protocol) {
            VpnProtocol.HYSTERIA2, VpnProtocol.TUIC ->
                "Протокол ${protocol.displayName} импортирован, но требует ядро sing-box: соберите ${SingBoxLibboxCoreEngine.AAR_FILE_NAME} (инструкция в cores/README_CORES.md) и поместите в cores/libs/ при сборке."
            VpnProtocol.AMNEZIA_WG ->
                "Протокол AmneziaWG отключён в сборке: установите vpn.core.enableAmneziaWg=true в gradle.properties и пересоберите проект."
            VpnProtocol.WIREGUARD ->
                "Протокол WireGuard требует включения vpn.core.enableAmneziaWg=true в gradle.properties (или libbox.aar / libv2ray.aar в cores/libs/)."
            else ->
                "Протокол ${protocol.displayName} импортирован, но требует ядро Xray-core: выполните `./gradlew :cores:downloadVpnCores` (скачает ${XrayLibV2rayCoreEngine.AAR_FILE_NAME} в cores/libs/) и пересоберите APK."
        }
    }
}

object MasqueCoreRegistry {
    fun createActiveEngine(context: Context): MasqueCoreEngine {
        return HybridMasqueCoreEngine(
            gomobileEngine = GomobileMasqueCoreEngine.tryCreate(context),
            http2Engine = NativeMasqueCoreEngine(),
            xrayEngine = XrayLibV2rayCoreEngine.tryCreate(context),
            singBoxEngine = SingBoxLibboxCoreEngine.tryCreate(context),
            amneziaWgEngine = AmneziaWgCoreEngine.tryCreate(context)
        )
    }
}
