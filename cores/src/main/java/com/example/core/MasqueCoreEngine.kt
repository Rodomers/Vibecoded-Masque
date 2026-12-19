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
     * Called when Android physical connectivity changes (Wi-Fi <-> LTE or regain after drop).
     * Cores that support seamless network roaming (sing-box resetNetwork, AmneziaWG socket re-protect)
     * recover instantaneously without tearing down the TUN interface.
     */
    suspend fun onNetworkChanged(hasNetwork: Boolean) {}

    suspend fun probeLatency(profile: VpnProfileSpec): Long?
}

/**
 * Multi-protocol open-source VPN engine dispatcher hosted in `:cores`:
 * - MASQUE (RFC 9484): Built-in HTTP/2 Extended CONNECT-IP
 * - AmneziaWG / WireGuard: Maven Central `com.zaneschepke:amneziawg-android:2.3.7`
 * - VLESS (incl. mlkem768x25519plus) / Reality / VMess / Trojan / SS / SOCKS5 / HTTP:
 *   `libv2ray.aar` (Xray-core) or `libbox.aar` (sing-box) with manual selector
 * - Hysteria2 / TUIC v5: `libbox.aar` (sing-box)
 */
class HybridMasqueCoreEngine(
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
            statusLabel = "Встроено в :cores · активно (Basic Auth + mTLS, RFC 8441/9484)",
            source = CoreSourceType.BUILT_IN,
            versionLabel = http2Engine.engineInfo.version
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
            versionLabel = BuildConfig.AMNEZIAWG_VERSION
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
                xrayEngine != null -> "Подключено из cores/libs/ · поддерживает mlkem768x25519plus"
                singBoxEngine != null -> "Не подключено (1 gomobile .aar на APK); для mlkem768x25519plus нужен libv2ray.aar"
                else -> "Скачайте командой: ./gradlew :cores:downloadVpnCores"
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
                "Подключено · активно (CommandServer / libbox 1.12–1.14, без mlkem)"
            } else {
                "Положите libbox.aar в cores/libs/ (см. cores/README_CORES.md)"
            },
            source = CoreSourceType.LOCAL_AAR,
            versionLabel = "libbox"
        )
    )

    override val engineInfo: CoreEngineInfo = run {
        val activeCores = mutableListOf("HTTP/2 CONNECT-IP")
        if (amneziaWgEngine != null) activeCores.add("AmneziaWG")
        if (xrayEngine != null) activeCores.add("Xray-core")
        if (singBoxEngine != null) activeCores.add("sing-box")

        http2Engine.engineInfo.copy(
            engineName = activeCores.joinToString(" + "),
            protocolSpec = "MASQUE · AmneziaWG/WG · VLESS/Reality/mlkem · VMess · Trojan · SS · Hy2 · TUIC",
            isExternalGomobileAar = xrayEngine != null || singBoxEngine != null,
            capabilities = buildList {
                add("HTTP/2 CONNECT-IP")
                if (amneziaWgEngine != null) add("AmneziaWG / WireGuard")
                if (xrayEngine != null) {
                    add("Xray-core")
                    add("mlkem768x25519plus")
                }
                if (singBoxEngine != null) add("sing-box")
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
                callbacks.onLog(LogLevel.INFO, "Маршрутизация MASQUE через встроенное ядро HTTP/2 CONNECT-IP (RFC 8441/9484)")
                SelectionResult(http2Engine)
            }
            VpnProtocol.VLESS,
            VpnProtocol.VMESS,
            VpnProtocol.TROJAN,
            VpnProtocol.SHADOWSOCKS,
            VpnProtocol.SOCKS,
            VpnProtocol.HTTP -> selectProxyCore(profile, settings, callbacks)
            VpnProtocol.HYSTERIA2, VpnProtocol.TUIC -> {
                if (singBoxEngine != null) {
                    callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро sing-box (libbox.aar)")
                    SelectionResult(singBoxEngine)
                } else {
                    SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
                }
            }
            VpnProtocol.AMNEZIA_WG -> {
                if (amneziaWgEngine != null) {
                    callbacks.onLog(LogLevel.INFO, "Маршрутизация AmneziaWG через встроенный Maven-модуль amneziawg-android")
                    SelectionResult(amneziaWgEngine)
                } else {
                    SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
                }
            }
            VpnProtocol.WIREGUARD -> {
                when {
                    amneziaWgEngine != null -> SelectionResult(amneziaWgEngine)
                    singBoxEngine != null -> SelectionResult(singBoxEngine)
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
        val requiresXrayMlkem = isMlkemVless(profile)

        return when (settings.coreBackendMode) {
            CoreBackendMode.XRAY -> {
                if (xrayEngine != null) {
                    if (requiresXrayMlkem) {
                        callbacks.onLog(LogLevel.INFO, "VLESS ($vlessEncryption) → маршрутизация через Xray-core (libv2ray.aar)")
                    } else {
                        callbacks.onLog(LogLevel.INFO, "Вручную выбрано ядро Xray-core (libv2ray.aar) для ${profile.vpnProtocol.displayName}")
                    }
                    SelectionResult(xrayEngine)
                } else {
                    SelectionResult(
                        engine = null,
                        errorMessage = "В настройках выбрано ядро Xray-core, но этот APK собран без libv2ray.aar (задайте vpn.core.gomobileCore=xray в gradle.properties)."
                    )
                }
            }
            CoreBackendMode.SINGBOX -> {
                if (singBoxEngine == null) {
                    return SelectionResult(
                        engine = null,
                        errorMessage = "В настройках выбрано ядро sing-box, но этот APK собран без libbox.aar (задайте vpn.core.gomobileCore=singbox в gradle.properties)."
                    )
                }
                if (requiresXrayMlkem) {
                    return SelectionResult(
                        engine = null,
                        errorMessage = "Профиль VLESS использует шифрование $vlessEncryption (mlkem768x25519plus). Официальный sing-box его не поддерживает — переключите ядро на Xray-core (libv2ray.aar) или выберите режим «Авто»."
                    )
                }
                callbacks.onLog(LogLevel.INFO, "Вручную выбрано ядро sing-box (libbox.aar) для ${profile.vpnProtocol.displayName}")
                SelectionResult(singBoxEngine)
            }
            CoreBackendMode.AUTO -> {
                when {
                    xrayEngine != null -> {
                        if (requiresXrayMlkem) {
                            callbacks.onLog(LogLevel.INFO, "Автовыбор: VLESS ($vlessEncryption) → Xray-core (libv2ray.aar)")
                        } else {
                            callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро Xray-core (libv2ray.aar)")
                        }
                        SelectionResult(xrayEngine)
                    }
                    singBoxEngine != null -> {
                        if (requiresXrayMlkem) {
                            SelectionResult(
                                engine = null,
                                errorMessage = "Профиль VLESS использует постквантовое шифрование $vlessEncryption (mlkem768x25519plus), которое не поддерживается sing-box. Соберите APK с Xray-core (libv2ray.aar, vpn.core.gomobileCore=xray)."
                            )
                        } else {
                            callbacks.onLog(LogLevel.INFO, "Маршрутизация ${profile.vpnProtocol.displayName} через ядро sing-box (libbox.aar)")
                            SelectionResult(singBoxEngine)
                        }
                    }
                    else -> SelectionResult(null, buildMissingCoreErrorMessage(profile.vpnProtocol))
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

    companion object {
        /**
         * Returns the VLESS `encryption` value if explicitly set to something other than `none`.
         */
        fun extractVlessEncryption(profile: VpnProfileSpec): String {
            if (profile.vpnProtocol != VpnProtocol.VLESS || profile.protocolMetaJson.isBlank()) return ""
            return runCatching {
                val meta = JSONObject(profile.protocolMetaJson)
                val enc = meta.optString("encryption").trim()
                    .ifBlank {
                        // Also inspect raw Xray outbound JSON if imported from /json/ subscription
                        meta.optJSONObject("rawOutbound")
                            ?.optJSONObject("settings")
                            ?.optJSONArray("vnext")
                            ?.optJSONObject(0)
                            ?.optJSONArray("users")
                            ?.optJSONObject(0)
                            ?.optString("encryption")
                            ?.trim()
                            .orEmpty()
                    }
                if (enc.isBlank() || enc.equals("none", ignoreCase = true)) "" else enc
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
    fun createActiveEngine(context: Context): MasqueCoreEngine {
        return HybridMasqueCoreEngine(
            http2Engine = NativeMasqueCoreEngine(),
            xrayEngine = XrayLibV2rayCoreEngine.tryCreate(context),
            singBoxEngine = SingBoxLibboxCoreEngine.tryCreate(context),
            amneziaWgEngine = AmneziaWgCoreEngine.tryCreate(context)
        )
    }
}
