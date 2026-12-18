package com.example.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.example.data.local.MasqueProfileEntity
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreEngineInfo
import com.example.data.model.CoreSettings
import com.example.data.model.LogLevel
import com.example.data.model.SupportedCoreEntry
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnProtocol
import java.net.DatagramSocket
import java.net.Socket

data class MasqueTunnelConfig(
    val profile: MasqueProfileEntity,
    val settings: CoreSettings,
    val profilesDirPath: String
)

data class TunParams(
    val ipv4Cidr: String,
    val ipv6Cidr: String? = null,
    val mtu: Int = 1280,
    val blocking: Boolean = true,
    val dnsServersOverride: List<String> = emptyList()
)

interface TunFactory {
    fun establishTun(params: TunParams): ParcelFileDescriptor?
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
 * Modular, versioned abstraction for VPN core data planes (MASQUE, Xray-core, sing-box, AmneziaWG/WireGuard).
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

    suspend fun probeLatency(profile: MasqueProfileEntity): Long?
}

/**
 * Multi-protocol open-source VPN engine dispatcher:
 * - MASQUE (RFC 9484): Built-in HTTP/2 Extended CONNECT-IP + bundled Go `masque.aar` (Next1971/masque-vpn)
 * - VLESS / Reality / VMess / Trojan / Shadowsocks / SOCKS5 / HTTP: `libv2ray.aar` (Xray-core) or `libbox.aar` (sing-box)
 * - Hysteria2 / TUIC v5: `libbox.aar` (sing-box)
 * - AmneziaWG / WireGuard: `amneziawg.aar` (amneziawg-android) or `libbox.aar` / `libv2ray.aar` (for standard WG)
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
            statusLabel = "Встроено · активно (Xray/3x-ui Basic Auth + RFC 8441/9484)"
        ),
        SupportedCoreEntry(
            id = "masque_go_aar",
            name = "Go-ядро masque.aar (Next1971/masque-vpn)",
            protocols = listOf(VpnProtocol.MASQUE),
            isBundled = gomobileEngine != null,
            aarFileName = "masque.aar",
            repoUrl = "https://github.com/Next1971/masque-vpn",
            statusLabel = if (gomobileEngine != null) "Подключено (QUIC HTTP/3 + HTTP/2 mTLS)" else "Поместите masque.aar в app/libs/"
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
            statusLabel = if (xrayEngine != null) "Подключено · активно" else "Адаптер готов — добавьте libv2ray.aar в app/libs/"
        ),
        SupportedCoreEntry(
            id = "singbox_libbox",
            name = "sing-box (SagerNet/libbox)",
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
            statusLabel = if (singBoxEngine != null) "Подключено · активно" else "Адаптер готов — добавьте libbox.aar в app/libs/"
        ),
        SupportedCoreEntry(
            id = "amneziawg_go",
            name = "AmneziaWG / WireGuard Go",
            protocols = listOf(VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD),
            isBundled = amneziaWgEngine != null,
            aarFileName = AmneziaWgCoreEngine.AAR_FILE_NAME,
            repoUrl = AmneziaWgCoreEngine.REPO_URL,
            statusLabel = if (amneziaWgEngine != null) "Подключено · активно" else "Адаптер готов — добавьте amneziawg.aar в app/libs/"
        )
    )

    override val engineInfo: CoreEngineInfo = run {
        val activeCores = mutableListOf("HTTP/2 CONNECT-IP")
        if (gomobileEngine != null) activeCores.add("masque.aar")
        if (xrayEngine != null) activeCores.add("Xray-core")
        if (singBoxEngine != null) activeCores.add("sing-box")
        if (amneziaWgEngine != null) activeCores.add("AmneziaWG")

        if (gomobileEngine != null) {
            CoreEngineInfo(
                engineName = activeCores.joinToString(" + "),
                version = "${gomobileEngine.engineInfo.version} + multi-core",
                protocolSpec = "MASQUE · VLESS/Reality · VMess · Trojan · SS · Hy2 · TUIC · AWG/WG",
                isExternalGomobileAar = true,
                abi = gomobileEngine.engineInfo.abi,
                capabilities = listOf(
                    "HTTP/3 QUIC (masque.aar)",
                    "HTTP/2 CONNECT-IP",
                    "Xray / sing-box / AmneziaWG адаптеры",
                    "mTLS",
                    "ECH"
                )
            )
        } else {
            http2Engine.engineInfo.copy(
                engineName = activeCores.joinToString(" + "),
                protocolSpec = "MASQUE · VLESS/Reality · VMess · Trojan · SS · Hy2 · TUIC · AWG/WG"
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

    override suspend fun probeLatency(profile: MasqueProfileEntity): Long? {
        return http2Engine.probeLatency(profile)
    }

    private fun selectEngineForProfile(
        profile: MasqueProfileEntity,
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
                    callbacks.onLog(LogLevel.INFO, "Маршрутизация AmneziaWG через ядро amneziawg.aar")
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
        profile: MasqueProfileEntity,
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
                "Протокол ${protocol.displayName} импортирован корректно, но для подключения требует ядро sing-box: добавьте файл ${SingBoxLibboxCoreEngine.AAR_FILE_NAME} (${SingBoxLibboxCoreEngine.REPO_URL}) в папку app/libs/ при сборке в Android Studio."
            VpnProtocol.AMNEZIA_WG ->
                "Протокол AmneziaWG импортирован корректно, но для подключения требует ядро AmneziaWG: добавьте файл ${AmneziaWgCoreEngine.AAR_FILE_NAME} (${AmneziaWgCoreEngine.REPO_URL}) в папку app/libs/ при сборке в Android Studio."
            VpnProtocol.WIREGUARD ->
                "Протокол WireGuard импортирован корректно, но для подключения требует ядро amneziawg.aar, libbox.aar или libv2ray.aar в папке app/libs/ при сборке в Android Studio."
            else ->
                "Протокол ${protocol.displayName} импортирован корректно, но для подключения требует ядро Xray-core или sing-box: добавьте файл ${XrayLibV2rayCoreEngine.AAR_FILE_NAME} (${XrayLibV2rayCoreEngine.REPO_URL}) или ${SingBoxLibboxCoreEngine.AAR_FILE_NAME} (${SingBoxLibboxCoreEngine.REPO_URL}) в папку app/libs/ при сборке."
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
