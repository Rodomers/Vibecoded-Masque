package com.example.data.model

import android.graphics.drawable.Drawable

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

enum class SplitTunnelMode(val code: String) {
    ALL("all"),
    BYPASS("bypass"),
    INCLUDE("include");

    companion object {
        fun fromCode(code: String?): SplitTunnelMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ALL
    }
}

enum class IntervalSource(val code: String) {
    HTTP_HEADER("http_header"),
    URL_PARAM("url_param"),
    PAYLOAD_META("payload_meta"),
    MANUAL_FALLBACK("manual_fallback");

    companion object {
        fun fromCode(code: String?): IntervalSource =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: MANUAL_FALLBACK
    }
}

enum class ThemeMode(val code: String, val labelRu: String) {
    SYSTEM("system", "Системная"),
    LIGHT("light", "Светлая"),
    DARK("dark", "Тёмная");

    companion object {
        fun fromCode(code: String?): ThemeMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SYSTEM
    }
}

enum class VpnConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR
}

enum class CoreBackendMode(val code: String, val labelRu: String, val descriptionRu: String) {
    AUTO(
        code = "auto",
        labelRu = "Авто",
        descriptionRu = "Автовыбор: masque.aar для mTLS-профилей, встроенное HTTP/2 ядро для Xray (user/pass)"
    ),
    GOMOBILE_AAR(
        code = "aar",
        labelRu = "masque.aar",
        descriptionRu = "Принудительно Go-ядро masque.aar (QUIC HTTP/3 + HTTP/2, требуется mTLS-сертификат)"
    ),
    BUILTIN_H2(
        code = "builtin",
        labelRu = "Встроенное",
        descriptionRu = "Встроенное ядро RFC 8441/9484 HTTP/2 CONNECT-IP (поддерживает Xray user/pass и mTLS)"
    );

    companion object {
        fun fromCode(code: String?): CoreBackendMode =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class VpnProtocol(
    val code: String,
    val label: String,
    val shortBadge: String,
    val coreHint: String
) {
    MASQUE("masque", "MASQUE (RFC 9484)", "MASQUE", "Встроенное HTTP/2 + masque.aar"),
    VLESS("vless", "VLESS (XTLS / Reality)", "VLESS", "libv2ray.aar (Xray) / libbox.aar"),
    VMESS("vmess", "VMess", "VMess", "libv2ray.aar (Xray) / libbox.aar"),
    TROJAN("trojan", "Trojan", "Trojan", "libv2ray.aar (Xray) / libbox.aar"),
    SHADOWSOCKS("shadowsocks", "Shadowsocks (SS)", "SS", "libv2ray.aar (Xray) / libbox.aar"),
    HYSTERIA2("hysteria2", "Hysteria2", "Hy2", "libbox.aar (sing-box)"),
    TUIC("tuic", "TUIC v5", "TUIC", "libbox.aar (sing-box)"),
    WIREGUARD("wireguard", "WireGuard", "WG", "amneziawg.aar / libbox.aar / libv2ray.aar"),
    AMNEZIA_WG("amneziawg", "AmneziaWG (AWG)", "AWG", "amneziawg.aar"),
    SOCKS("socks", "SOCKS5", "SOCKS5", "libv2ray.aar (Xray) / libbox.aar"),
    HTTP("http", "HTTP / HTTPS Proxy", "HTTP", "libv2ray.aar (Xray) / libbox.aar");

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
    val statusLabel: String = ""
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
    val autoStartOnBoot: Boolean = false,
    val upstreamCoreRepo: String = "Next1971/masque-vpn"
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

data class CoreReleaseInfo(
    val repo: String,
    val tagName: String,
    val releaseName: String,
    val publishedAt: String,
    val htmlUrl: String,
    val changelogSummary: String,
    val aarAssetName: String? = null,
    val bundledVersion: String = "v2.3.0",
    val isOutdated: Boolean = false
)

data class SubscriptionUserInfo(
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireEpochSeconds: Long? = null
)

data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
    val icon: Drawable? = null
)
