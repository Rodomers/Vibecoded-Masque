package com.example.core

import android.content.Context
import android.os.ParcelFileDescriptor
import com.example.data.local.MasqueProfileEntity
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

interface CoreEventCallbacks {
    fun onLog(level: LogLevel, message: String)
    fun onStatsUpdated(stats: TunnelTrafficStats)
    fun onConnected(activeTransport: String, assignedIp: String)
    fun onError(message: String)
}

interface SocketProtector {
    fun protectTcp(socket: Socket): Boolean
    fun protectUdp(socket: DatagramSocket): Boolean
}

/**
 * Modular, versioned abstraction for the MASQUE (RFC 9484) core data plane.
 * Allows swapping or upgrading the underlying Go (gomobile masque.aar) or native core
 * without modifying the VPN service or UI layers.
 */
interface MasqueCoreEngine {
    val engineInfo: CoreEngineInfo

    suspend fun startTunnel(
        tunInterface: ParcelFileDescriptor,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    )

    suspend fun stopTunnel()

    suspend fun probeLatency(profile: MasqueProfileEntity): Long?
}

object MasqueCoreRegistry {
    fun createActiveEngine(context: Context): MasqueCoreEngine {
        val gomobile = GomobileMasqueCoreEngine.tryCreate(context)
        return gomobile ?: NativeMasqueCoreEngine()
    }
}
