package com.example.core

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Base64
import com.example.data.local.MasqueProfileEntity
import com.example.data.model.CoreEngineInfo
import com.example.data.model.LogLevel
import com.example.data.model.TransportMode
import com.example.data.model.TunnelTrafficStats
import com.example.data.subscription.MasqueConfigParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import mobile.Callback
import mobile.Config
import mobile.Mobile
import mobile.Tunnel
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct typed adapter for the bundled gomobile `app/libs/masque.aar` core
 * (`github.com/Next1971/masque-vpn/mobile`).
 *
 * Strictly Play-compliant: bundled at compile time via Gradle, zero runtime DCL.
 */
class GomobileMasqueCoreEngine private constructor(
    private val context: Context
) : MasqueCoreEngine {

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "masque.aar (Next1971/masque-vpn)",
        version = com.example.BuildConfig.BUNDLED_CORE_VERSION,
        protocolSpec = "RFC 9484 CONNECT-IP · QUIC H3 + H2 (mTLS)",
        isExternalGomobileAar = true,
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
        capabilities = listOf("HTTP/3 QUIC", "HTTP/2 Fallback", "mTLS", "ECH", "gomobile")
    )

    private val running = AtomicBoolean(false)
    private val nativeLoaded = AtomicBoolean(false)

    @Volatile
    private var activeTunnel: Tunnel? = null

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        running.set(true)
        val profile = config.profile
        val effectiveTransport = TransportMode.fromCode(
            if (config.settings.transportMode != TransportMode.AUTO) {
                config.settings.transportMode.code
            } else {
                profile.transport
            }
        )

        val bundle = runCatching { writeProfileBundleSafely(profile) }.getOrElse { err ->
            running.set(false)
            callbacks.onError("Ошибка подготовки сертификатов для masque.aar: ${err.message}")
            return@withContext
        }

        if (!profile.hasMtlsCredentials) {
            running.set(false)
            callbacks.onError("Go-ядро masque.aar требует клиентский mTLS-сертификат и приватный ключ")
            return@withContext
        }

        nativeLoaded.set(true)
        val goConfig = Config().apply {
            server = "${profile.serverHost}:${profile.serverPort}"
            serverName = profile.sni.ifBlank { profile.serverHost }
            mtu = config.settings.mtu.coerceIn(1200, 1500).toLong()
            transport = when (effectiveTransport) {
                TransportMode.QUIC_H3 -> "quic"
                TransportMode.TCP_H2 -> "tcp"
                TransportMode.AUTO -> "auto"
            }
            bundle.certFile?.let { certPath = it.absolutePath }
            bundle.keyFile?.let { keyPath = it.absolutePath }
            bundle.caFile?.let { caPath = it.absolutePath }
            if (config.settings.enableEch) {
                bundle.echFile?.let { echPath = it.absolutePath }
            }
        }

        val fatalError = CompletableDeferred<String>()
        val goCallback = object : Callback {
            override fun onStatus(status: String?) {
                if (!status.isNullOrBlank()) {
                    callbacks.onLog(LogLevel.INFO, "[masque.aar] $status")
                }
            }

            override fun onError(err: String?) {
                val msg = err?.takeIf { it.isNotBlank() } ?: "Неизвестная ошибка masque.aar"
                callbacks.onLog(LogLevel.ERROR, "[masque.aar] $msg")
                if (!fatalError.isCompleted) {
                    fatalError.complete(msg)
                }
            }
        }

        callbacks.onLog(
            LogLevel.INFO,
            "Подключение через Go-ядро masque.aar к ${goConfig.server} (SNI: ${goConfig.serverName}, транспорт: ${goConfig.transport})…"
        )

        val tunnel = try {
            Mobile.setVerbose(true)
            Mobile.dial(goConfig, goCallback)
        } catch (e: Throwable) {
            running.set(false)
            callbacks.onError("Ошибка рукопожатия masque.aar: ${e.message ?: e.javaClass.simpleName}")
            return@withContext
        }

        activeTunnel = tunnel

        // Protect the Go UDP socket FD against VPN routing loops
        val udpFd = runCatching { tunnel.udpFd().toInt() }.getOrDefault(-1)
        if (udpFd >= 0) {
            val protected = protector.protectFd(udpFd)
            callbacks.onLog(
                if (protected) LogLevel.INFO else LogLevel.WARN,
                "UDP-сокет Go-ядра (FD=$udpFd) защищён: $protected"
            )
        }

        val assignedV4Raw = runCatching { tunnel.assignedAddr() }.getOrNull().orEmpty().trim()
        val assignedPrefix = runCatching { tunnel.assignedPrefixLen().toInt() }.getOrDefault(24)
            .takeIf { it in 1..32 } ?: 24
        val assignedV4Cidr = when {
            assignedV4Raw.contains("/") -> assignedV4Raw
            assignedV4Raw.isNotBlank() -> "$assignedV4Raw/$assignedPrefix"
            else -> profile.clientIpv4.ifBlank { "10.8.0.2/24" }
        }
        val assignedV6Raw = runCatching { tunnel.assignedAddrV6() }.getOrNull().orEmpty().trim()
        val assignedV6Cidr = when {
            assignedV6Raw.contains("/") -> assignedV6Raw
            assignedV6Raw.isNotBlank() -> "$assignedV6Raw/128"
            else -> profile.clientIpv6.takeIf { it.isNotBlank() }
        }

        val tunPfd = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = assignedV4Cidr,
                ipv6Cidr = assignedV6Cidr,
                mtu = config.settings.mtu.coerceIn(1200, 1500),
                blocking = true
            )
        )
        if (tunPfd == null) {
            stopActiveTunnel()
            running.set(false)
            callbacks.onError("Не удалось создать TUN-интерфейс Android для masque.aar")
            return@withContext
        }

        // Duplicate TUN FD so Go can safely own & close its copy without double-closing Android's PFD
        val dupTunFd = try {
            ParcelFileDescriptor.dup(tunPfd.fileDescriptor).detachFd()
        } catch (e: Exception) {
            stopActiveTunnel()
            running.set(false)
            callbacks.onError("Не удалось передать TUN FD в masque.aar: ${e.message}")
            return@withContext
        }

        try {
            tunnel.startWithFD(dupTunFd.toLong())
        } catch (e: Exception) {
            stopActiveTunnel()
            running.set(false)
            callbacks.onError("Ошибка запуска пакета TUN в masque.aar: ${e.message}")
            return@withContext
        }

        val connectedSince = System.currentTimeMillis()
        val serverIp = runCatching { tunnel.serverIP() }.getOrNull().orEmpty()
        val transportLabel = when (effectiveTransport) {
            TransportMode.TCP_H2 -> "HTTP/2 · TCP (masque.aar)"
            else -> "HTTP/3 · QUIC (masque.aar)"
        }
        callbacks.onConnected(transportLabel, assignedV4Cidr)
        if (serverIp.isNotBlank()) {
            callbacks.onLog(LogLevel.INFO, "Узел MASQUE: $serverIp · Назначенный IP: $assignedV4Cidr")
        }

        try {
            var lastTotalBytes = 0L
            while (isActive && running.get() && !fatalError.isCompleted) {
                delay(1000L)
                val totalBytes = runCatching { tunnel.trafficBytes() }.getOrDefault(lastTotalBytes)
                val delta = (totalBytes - lastTotalBytes).coerceAtLeast(0L)
                lastTotalBytes = totalBytes
                val halfTotal = totalBytes / 2L
                val halfDelta = delta / 2L
                callbacks.onStatsUpdated(
                    TunnelTrafficStats(
                        rxBytes = halfTotal,
                        txBytes = totalBytes - halfTotal,
                        rxBytesPerSec = halfDelta,
                        txBytesPerSec = delta - halfDelta,
                        connectedSinceMs = connectedSince,
                        activeTransport = transportLabel,
                        assignedIp = assignedV4Cidr
                    )
                )
            }
            if (fatalError.isCompleted && running.get()) {
                callbacks.onError(fatalError.await())
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        } finally {
            stopActiveTunnel()
            running.set(false)
        }
    }

    override suspend fun stopTunnel() = withContext(Dispatchers.IO) {
        running.set(false)
        if (nativeLoaded.get()) {
            runCatching { Mobile.cancelPendingDial() }
        }
        stopActiveTunnel()
    }

    override suspend fun probeLatency(profile: MasqueProfileEntity): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val start = System.nanoTime()
            Socket().use { it.connect(InetSocketAddress(profile.serverHost, profile.serverPort), 4000) }
            ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
        }.getOrNull()
    }

    private fun stopActiveTunnel() {
        val t = activeTunnel
        activeTunnel = null
        if (t != null) {
            runCatching { t.stop() }
        }
    }

    private data class ProfileBundleFiles(
        val dir: File,
        val certFile: File?,
        val keyFile: File?,
        val caFile: File?,
        val echFile: File?
    )

    private fun writeProfileBundleSafely(profile: MasqueProfileEntity): ProfileBundleFiles {
        val root = File(context.filesDir, "profiles").apply { mkdirs() }
        val safeKey = profile.stableKey.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "default" }
        val targetDir = File(root, safeKey)
        require(targetDir.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
            "Invalid profile directory path"
        }
        targetDir.mkdirs()

        File(targetDir, "profile.json").writeText(MasqueConfigParser.exportProfileToJson(profile))

        val certFile = if (profile.clientCertPem.isNotBlank()) {
            File(targetDir, "client.crt").apply { writeText(profile.clientCertPem) }
        } else null

        val keyFile = if (profile.clientKeyPem.isNotBlank()) {
            File(targetDir, "client.key").apply { writeText(profile.clientKeyPem) }
        } else null

        val caFile = if (profile.caCertPem.isNotBlank()) {
            File(targetDir, "ca.crt").apply { writeText(profile.caCertPem) }
        } else null

        val echFile = if (profile.echConfig.isNotBlank()) {
            File(targetDir, "ech.bin").apply {
                val decoded = runCatching { Base64.decode(profile.echConfig.trim(), Base64.DEFAULT) }
                    .getOrElse { profile.echConfig.toByteArray(Charsets.UTF_8) }
                writeBytes(decoded)
            }
        } else null

        return ProfileBundleFiles(targetDir, certFile, keyFile, caFile, echFile)
    }

    companion object {
        fun tryCreate(context: Context): GomobileMasqueCoreEngine? {
            return try {
                // Verify masque.aar is bundled WITHOUT running Mobile.<clinit> / System.loadLibrary("gojni"),
                // because gomobile's Go runtime redirects process stderr to logcat E/GoLog as soon as loaded.
                Class.forName("mobile.Mobile", false, context.classLoader)
                GomobileMasqueCoreEngine(context.applicationContext)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
