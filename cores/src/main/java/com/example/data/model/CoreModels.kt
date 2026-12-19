package com.example.data.model

enum class TransportMode(val code: String, val labelRu: String, val shortLabel: String) {
    AUTO("auto", "Авто (QUIC → H2)", "AUTO · H3/H2"),
    QUIC_H3("quic", "HTTP/3 (QUIC / UDP)", "HTTP/3 · QUIC"),
    TCP_H2("h2", "HTTP/2 (TCP Fallback)", "HTTP/2 · TCP");

    companion object {
        fun fromCode(code: String?): TransportMode =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) }
                ?: when (code?.trim()?.lowercase()) {
                    "udp", "h3", "http3", "quic_only" -> QUIC_H3
                    "tcp", "http2", "tcp_only" -> TCP_H2
                    else -> AUTO
                }
    }
}

enum class CongestionControl(val code: String, val label: String) {
    BBR("bbr", "BBR"),
    CUBIC("cubic", "CUBIC");

    companion object {
        fun fromCode(code: String?): CongestionControl =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: BBR
    }
}

enum class CoreBackendMode(val code: String, val labelRu: String, val descriptionRu: String) {
    AUTO(
        code = "auto",
        labelRu = "Авто",
        descriptionRu = "Единое ядро Leadaxe/sing-box-lx (VLESS/mlkem/XHTTP, Hy2, TUIC v5, AmneziaWG 2.0/3.x); Xray и AWG 2.3.7 — резерв"
    ),
    SINGBOX(
        code = "singbox",
        labelRu = "sing-box-lx",
        descriptionRu = "Вручную Leadaxe/sing-box-lx (libbox*.aar): VLESS/Reality/mlkem, XHTTP, Hy2, TUIC v5, AmneziaWG 2.0/3.x, VMess, Trojan, SS"
    ),
    XRAY(
        code = "xray",
        labelRu = "Xray-core",
        descriptionRu = "Опциональный резерв Xray-core (libv2ray.aar): VLESS, Reality, mlkem768x25519plus, XHTTP, VMess, Trojan, SS"
    );

    companion object {
        fun fromCode(code: String?): CoreBackendMode =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) }
                ?: when (code?.trim()?.lowercase()) {
                    "libv2ray" -> XRAY
                    "libbox", "sing-box-lx" -> SINGBOX
                    else -> AUTO
                }
    }
}

enum class CoreSourceType(val badgeRu: String) {
    BUILT_IN("Встроено"),
    MAVEN_CENTRAL("Maven Central"),
    GITHUB_RELEASE("GitHub Releases"),
    LOCAL_AAR("Локальный .aar")
}

enum class VpnProtocol(
    val code: String,
    val label: String,
    val shortBadge: String,
    val coreHint: String
) {
    MASQUE("masque", "MASQUE (RFC 9484)", "MASQUE", "Встроенное HTTP/2 CONNECT-IP / sing-box-lx"),
    VLESS("vless", "VLESS (XTLS / Reality)", "VLESS", "libbox*.aar (sing-box-lx: +mlkem, +XHTTP)"),
    VMESS("vmess", "VMess", "VMess", "libbox*.aar (sing-box-lx)"),
    TROJAN("trojan", "Trojan", "Trojan", "libbox*.aar (sing-box-lx)"),
    SHADOWSOCKS("shadowsocks", "Shadowsocks (SS)", "SS", "libbox*.aar (sing-box-lx)"),
    HYSTERIA2("hysteria2", "Hysteria2", "Hy2", "libbox*.aar (sing-box-lx)"),
    TUIC("tuic", "TUIC v5", "TUIC", "libbox*.aar (sing-box-lx)"),
    WIREGUARD("wireguard", "WireGuard", "WG", "libbox*.aar (sing-box-lx) / AWG 2.3.7"),
    AMNEZIA_WG("amneziawg", "AmneziaWG (AWG)", "AWG", "libbox*.aar (sing-box-lx 2.0/3.x) / AWG 2.3.7"),
    SOCKS("socks", "SOCKS5", "SOCKS5", "libbox*.aar (sing-box-lx)"),
    HTTP("http", "HTTP / HTTPS Proxy", "HTTP", "libbox*.aar (sing-box-lx)");

    val displayName: String
        get() = label

    companion object {
        fun fromCode(code: String?): VpnProtocol =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) }
                ?: when (code?.trim()?.lowercase()) {
                    "ss" -> SHADOWSOCKS
                    "hy2", "hysteria" -> HYSTERIA2
                    "wg" -> WIREGUARD
                    "awg" -> AMNEZIA_WG
                    "socks5" -> SOCKS
                    "https" -> HTTP
                    "connect-ip" -> MASQUE
                    else -> MASQUE
                }
    }
}

data class SupportedCoreEntry(
    val id: String,
    val name: String,
    val repoUrl: String,
    val aarFileName: String?,
    val isBundled: Boolean,
    val protocols: List<VpnProtocol>,
    val statusLabel: String = "",
    val source: CoreSourceType = CoreSourceType.LOCAL_AAR,
    val versionLabel: String = ""
)

data class CoreSettings(
    val coreBackendMode: CoreBackendMode = CoreBackendMode.AUTO,
    val transportMode: TransportMode = TransportMode.AUTO,
    val mtu: Int = 1280,
    val congestionControl: CongestionControl = CongestionControl.BBR,
    val dnsServers: String = "1.1.1.1, 9.9.9.9",
    val enableEch: Boolean = true,
    val enableIpv6: Boolean = false,
    val autoReconnect: Boolean = true,
    val autoStartOnBoot: Boolean = false
)

data class TunnelTrafficStats(
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val rxBytesPerSec: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val rxPackets: Long = 0L,
    val txPackets: Long = 0L,
    val connectedSinceMs: Long = 0L,
    val activeTransport: String = "HTTP/3 · QUIC",
    val assignedIp: String = "10.8.0.2/24"
)

data class TunnelLogEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val level: LogLevel = LogLevel.INFO,
    val message: String
)

enum class LogLevel { INFO, SUCCESS, WARN, ERROR }

data class CoreEngineInfo(
    val engineName: String,
    val version: String,
    val protocolSpec: String,
    val isExternalGomobileAar: Boolean,
    val abi: String,
    val capabilities: List<String>
)
