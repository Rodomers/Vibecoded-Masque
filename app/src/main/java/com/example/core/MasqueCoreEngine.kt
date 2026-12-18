package com.example.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.example.data.local.MasqueProfileEntity
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreEngineInfo
import com.example.data.model.CoreSettings
import com.example.data.model.LogLevel
import com.example.data.model.TunnelTrafficStats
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
 * Modular, versioned abstraction for the MASQUE (RFC 9484) core data plane.
 * Allows swapping or upgrading the underlying Go (gomobile masque.aar) or native HTTP/2 core
 * without modifying the VPN service or UI layers.
 */
interface MasqueCoreEngine {
    val engineInfo: CoreEngineInfo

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
 * Smart dual-engine dispatcher:
 * - Routes mTLS / Next1971 masque-vpn profiles (with client cert + key) to the bundled
 *   Go gomobile `masque.aar` core (HTTP/3 QUIC + HTTP/2 mTLS).
 * - Routes Xray / 3x-ui profiles (user/pass Basic Auth or custom `/.well-known/masque/ip/{target}/{ipproto}/`
 *   path without mTLS certs) to the RFC 8441/9484 HTTP/2 Extended CONNECT-IP engine, since
 *   Next1971's `masque.aar` hardcodes `/vpn` and requires mTLS keypairs.
 */
class HybridMasqueCoreEngine(
    private val gomobileEngine: GomobileMasqueCoreEngine?,
    private val http2Engine: NativeMasqueCoreEngine = NativeMasqueCoreEngine()
) : MasqueCoreEngine {

    @Volatile
    private var activeDelegate: MasqueCoreEngine? = null

    override val engineInfo: CoreEngineInfo = if (gomobileEngine != null) {
        CoreEngineInfo(
            engineName = "masque.aar (Go) + HTTP/2 CONNECT-IP",
            version = "${gomobileEngine.engineInfo.version} + h2",
            protocolSpec = "RFC 9484 CONNECT-IP · H3 QUIC (mTLS) + H2 (Xray Auth)",
            isExternalGomobileAar = true,
            abi = gomobileEngine.engineInfo.abi,
            capabilities = listOf(
                "HTTP/3 QUIC (masque.aar)",
                "HTTP/2 Extended CONNECT-IP",
                "Xray user/pass Auth",
                "mTLS",
                "ECH"
            )
        )
    } else {
        http2Engine.engineInfo
    }

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) {
        val selected = selectEngineForProfile(config.profile, config.settings, callbacks)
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
    ): MasqueCoreEngine {
        val go = gomobileEngine

        when (settings.coreBackendMode) {
            CoreBackendMode.BUILTIN_H2 -> {
                callbacks.onLog(
                    LogLevel.INFO,
                    "Вручную выбрано встроенное ядро (HTTP/2 Extended CONNECT-IP RFC 8441/9484)"
                )
                return http2Engine
            }
            CoreBackendMode.GOMOBILE_AAR -> {
                if (go != null) {
                    callbacks.onLog(
                        LogLevel.INFO,
                        "Вручную выбрано Go-ядро masque.aar (QUIC HTTP/3 + HTTP/2)"
                    )
                    return go
                }
                callbacks.onLog(
                    LogLevel.WARN,
                    "Ядро masque.aar недоступно на этом ABI — переключение на встроенное ядро HTTP/2"
                )
                return http2Engine
            }
            CoreBackendMode.AUTO -> {
                if (go == null) return http2Engine

                val usesXrayBasicAuthOrCustomPath = profile.hasBasicAuth ||
                    (profile.authToken.isNotBlank() && !profile.hasMtlsCredentials) ||
                    (!profile.hasMtlsCredentials && !profile.connectIpPath.equals("/vpn", ignoreCase = true))

                return if (profile.hasMtlsCredentials && !usesXrayBasicAuthOrCustomPath) {
                    callbacks.onLog(
                        LogLevel.INFO,
                        "Автовыбор: Go-ядро masque.aar (QUIC HTTP/3 + mTLS) для профиля «${profile.name}»"
                    )
                    go
                } else {
                    callbacks.onLog(
                        LogLevel.INFO,
                        "Автовыбор: встроенное ядро HTTP/2 CONNECT-IP для Xray/Basic-Auth профиля «${profile.name}»"
                    )
                    http2Engine
                }
            }
        }
    }
}

object MasqueCoreRegistry {
    fun createActiveEngine(context: Context): MasqueCoreEngine {
        val gomobile = GomobileMasqueCoreEngine.tryCreate(context)
        return HybridMasqueCoreEngine(
            gomobileEngine = gomobile,
            http2Engine = NativeMasqueCoreEngine()
        )
    }
}
