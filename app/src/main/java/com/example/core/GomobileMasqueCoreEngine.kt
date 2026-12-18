package com.example.core

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import com.example.data.local.MasqueProfileEntity
import com.example.data.model.CoreEngineInfo
import com.example.data.model.LogLevel
import com.example.data.subscription.MasqueConfigParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Drop-in adapter for a gomobile-compiled `masque.aar` core (from tianfie/masque-vpn-mvp
 * or Next1971/masque-vpn) placed into `app/libs/` at build time.
 *
 * Strictly Play-compliant: NEVER loads remote .dex/.jar/.so dynamically at runtime;
 * only detects a signed AAR bundled inside the APK via Gradle `fileTree("libs")`.
 */
class GomobileMasqueCoreEngine private constructor(
    private val context: Context,
    private val bridgeClass: Class<*>,
    private val detectedVersion: String
) : MasqueCoreEngine {

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "masque.aar (Go / gomobile)",
        version = detectedVersion,
        protocolSpec = "RFC 9484 CONNECT-IP · QUIC H3 + H2",
        isExternalGomobileAar = true,
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
        capabilities = listOf("HTTP/3 QUIC", "HTTP/2 Fallback", "mTLS", "ECH", "gomobile")
    )

    override suspend fun startTunnel(
        tunInterface: ParcelFileDescriptor,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        val profileDir = writeProfileBundleSafely(config.profile)
        callbacks.onLog(LogLevel.INFO, "Запуск внешнего Go-ядра masque.aar ($detectedVersion)…")

        val tunFd = tunInterface.fd
        val profileJsonPath = File(profileDir, "profile.json").absolutePath

        val started = invokeKnownStartEntryPoint(tunFd, profileDir.absolutePath, profileJsonPath)
        if (started) {
            callbacks.onConnected("HTTP/3 · QUIC (masque.aar)", config.profile.clientIpv4)
            callbacks.onLog(LogLevel.SUCCESS, "Туннель masque.aar запущен (TUN FD: $tunFd)")
        } else {
            callbacks.onError("Не найдена совместимая точка входа Start(...) в masque.aar")
        }
    }

    override suspend fun stopTunnel() = withContext(Dispatchers.IO) {
        runCatching {
            val stopMethod = bridgeClass.methods.firstOrNull {
                it.name.equals("stop", ignoreCase = true) && it.parameterCount == 0
            }
            stopMethod?.invoke(null)
        }
        Unit
    }

    override suspend fun probeLatency(profile: MasqueProfileEntity): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val start = System.nanoTime()
            Socket().use { it.connect(InetSocketAddress(profile.serverHost, profile.serverPort), 4000) }
            ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
        }.getOrNull()
    }

    private fun invokeKnownStartEntryPoint(
        tunFd: Int,
        profileDir: String,
        profileJsonPath: String
    ): Boolean {
        val candidates = bridgeClass.methods.filter {
            it.name.equals("start", ignoreCase = true) ||
                it.name.equals("startTunnel", ignoreCase = true) ||
                it.name.equals("startVPN", ignoreCase = true)
        }
        for (method in candidates) {
            val params = method.parameterTypes
            val invoked = runCatching {
                when {
                    params.size == 2 && params[0] == Int::class.javaPrimitiveType && params[1] == String::class.java -> {
                        method.invoke(null, tunFd, profileJsonPath)
                        true
                    }
                    params.size == 2 && params[0] == Long::class.javaPrimitiveType && params[1] == String::class.java -> {
                        method.invoke(null, tunFd.toLong(), profileDir)
                        true
                    }
                    params.size == 1 && params[0] == String::class.java -> {
                        method.invoke(null, profileJsonPath)
                        true
                    }
                    else -> false
                }
            }.getOrDefault(false)
            if (invoked) return true
        }
        return false
    }

    private fun writeProfileBundleSafely(profile: MasqueProfileEntity): File {
        val root = File(context.filesDir, "profiles").apply { mkdirs() }
        val safeKey = profile.stableKey.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "default" }
        val targetDir = File(root, safeKey)
        require(targetDir.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
            "Invalid profile directory path"
        }
        targetDir.mkdirs()

        File(targetDir, "profile.json").writeText(MasqueConfigParser.exportProfileToJson(profile))
        if (profile.clientCertPem.isNotBlank()) File(targetDir, "client.crt").writeText(profile.clientCertPem)
        if (profile.clientKeyPem.isNotBlank()) File(targetDir, "client.key").writeText(profile.clientKeyPem)
        if (profile.caCertPem.isNotBlank()) File(targetDir, "ca.crt").writeText(profile.caCertPem)
        return targetDir
    }

    companion object {
        private val KNOWN_GOMOBILE_CLASSES = listOf(
            "masque.Masque",
            "mobile.Mobile",
            "masquevpn.Masquevpn",
            "core.Core",
            "tunnel.Tunnel"
        )

        fun tryCreate(context: Context): GomobileMasqueCoreEngine? {
            for (className in KNOWN_GOMOBILE_CLASSES) {
                val clazz = runCatching { Class.forName(className) }.getOrNull() ?: continue
                val version = runCatching {
                    clazz.methods.firstOrNull {
                        it.name.equals("version", ignoreCase = true) && it.parameterCount == 0
                    }?.invoke(null)?.toString()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "gomobile-bundled"
                return GomobileMasqueCoreEngine(context.applicationContext, clazz, version)
            }
            return null
        }
    }
}
