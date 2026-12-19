package com.example.core

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Base64
import com.example.cores.BuildConfig
import com.example.data.model.CoreEngineInfo
import com.example.data.model.LogLevel
import com.example.data.model.TransportMode
import com.example.data.model.TunnelTrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reflection-bridged adapter for the optional gomobile `masque.aar` core
 * (`github.com/Next1971/masque-vpn/mobile`).
 *
 * Uses pure reflection (zero compile-time dependency on `mobile.*`) so `:cores`
 * compiles cleanly whether `masque.aar`, `libv2ray.aar`, or `libbox.aar` is linked into the APK.
 */
class GomobileMasqueCoreEngine private constructor(
    private val context: Context,
    private val mobileClass: Class<*>
) : MasqueCoreEngine {

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "masque.aar (Next1971/masque-vpn)",
        version = BuildConfig.BUNDLED_CORE_VERSION,
        protocolSpec = "RFC 9484 CONNECT-IP · QUIC H3 + H2 (mTLS)",
        isExternalGomobileAar = true,
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
        capabilities = listOf("HTTP/3 QUIC", "HTTP/2 Fallback", "mTLS", "ECH", "gomobile")
    )

    private val running = AtomicBoolean(false)
    private val nativeLoaded = AtomicBoolean(false)

    @Volatile
    private var activeTunnel: Any? = null

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        GoNativeRuntimeGuard.tryAcquire(GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI)?.let { conflict ->
            callbacks.onError(conflict)
            return@withContext
        }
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

        val transportName = when (effectiveTransport) {
            TransportMode.QUIC_H3 -> "quic"
            TransportMode.TCP_H2 -> "tcp"
            TransportMode.AUTO -> "auto"
        }
        val serverAddr = "${profile.serverHost}:${profile.serverPort}"
        val sniHost = profile.sni.ifBlank { profile.serverHost }

        nativeLoaded.set(true)
        val loader = context.classLoader
        val goConfig = try {
            val cfgClass = Class.forName("mobile.Config", true, loader)
            val cfg = cfgClass.getDeclaredConstructor().newInstance()
            invokeSetter(cfg, "setServer", serverAddr)
            invokeSetter(cfg, "setServerName", sniHost)
            invokeLongSetter(cfg, "setMtu", config.settings.mtu.coerceIn(1200, 1500).toLong())
            invokeSetter(cfg, "setTransport", transportName)
            bundle.certFile?.let { invokeSetter(cfg, "setCertPath", it.absolutePath) }
            bundle.keyFile?.let { invokeSetter(cfg, "setKeyPath", it.absolutePath) }
            bundle.caFile?.let { invokeSetter(cfg, "setCaPath", it.absolutePath) }
            if (config.settings.enableEch) {
                bundle.echFile?.let { invokeSetter(cfg, "setEchPath", it.absolutePath) }
            }
            cfg
        } catch (e: Throwable) {
            running.set(false)
            callbacks.onError("Ошибка инициализации mobile.Config в masque.aar: ${e.cause?.message ?: e.message}")
            return@withContext
        }

        val fatalError = CompletableDeferred<String>()
        val goCallback = try {
            val cbIface = Class.forName("mobile.Callback", true, loader)
            Proxy.newProxyInstance(loader, arrayOf(cbIface)) { _, method, args ->
                when (method.name) {
                    "onStatus" -> {
                        val status = args?.getOrNull(0)?.toString()
                        if (!status.isNullOrBlank()) {
                            callbacks.onLog(LogLevel.INFO, "[masque.aar] $status")
                        }
                        null
                    }
                    "onError" -> {
                        val msg = args?.getOrNull(0)?.toString()?.takeIf { it.isNotBlank() }
                            ?: "Неизвестная ошибка masque.aar"
                        callbacks.onLog(LogLevel.ERROR, "[masque.aar] $msg")
                        if (!fatalError.isCompleted) {
                            fatalError.complete(msg)
                        }
                        null
                    }
                    else -> null
                }
            }
        } catch (e: Throwable) {
            running.set(false)
            callbacks.onError("Ошибка создания mobile.Callback в masque.aar: ${e.cause?.message ?: e.message}")
            return@withContext
        }

        callbacks.onLog(
            LogLevel.INFO,
            "Подключение через Go-ядро masque.aar к $serverAddr (SNI: $sniHost, транспорт: $transportName)…"
        )

        val initializedMobile = Class.forName(mobileClass.name, true, loader)
        val tunnel = try {
            initializedMobile.methods.firstOrNull {
                it.name.equals("setVerbose", ignoreCase = true) && it.parameterTypes.size == 1
            }?.invoke(null, true)

            val dialMethod = initializedMobile.methods.firstOrNull {
                it.name == "dial" && it.parameterTypes.size == 2
            } ?: throw IllegalStateException("Метод Mobile.dial не найден в masque.aar")

            dialMethod.invoke(null, goConfig, goCallback)
                ?: throw IllegalStateException("Mobile.dial вернул null")
        } catch (e: Throwable) {
            running.set(false)
            callbacks.onError("Ошибка рукопожатия masque.aar: ${e.cause?.message ?: e.message ?: e.javaClass.simpleName}")
            return@withContext
        }

        activeTunnel = tunnel

        val udpFd = invokeLongGetter(tunnel, "udpFd", -1L).toInt()
        if (udpFd >= 0) {
            val protected = protector.protectFd(udpFd)
            callbacks.onLog(
                if (protected) LogLevel.INFO else LogLevel.WARN,
                "UDP-сокет Go-ядра (FD=$udpFd) защищён: $protected"
            )
        }

        val assignedV4Raw = invokeStringGetter(tunnel, "assignedAddr").trim()
        val assignedPrefix = invokeLongGetter(tunnel, "assignedPrefixLen", 24L).toInt()
            .takeIf { it in 1..32 } ?: 24
        val assignedV4Cidr = when {
            assignedV4Raw.contains("/") -> assignedV4Raw
            assignedV4Raw.isNotBlank() -> "$assignedV4Raw/$assignedPrefix"
            else -> profile.clientIpv4.ifBlank { "10.8.0.2/24" }
        }
        val assignedV6Raw = invokeStringGetter(tunnel, "assignedAddrV6").trim()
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

        if (!running.get()) {
            stopActiveTunnel()
            return@withContext
        }

        val detachedTunFd = try {
            tunFactory.onTunDetached(tunPfd)
            tunPfd.detachFd()
        } catch (e: Exception) {
            runCatching { tunPfd.close() }
            stopActiveTunnel()
            running.set(false)
            callbacks.onError("Не удалось передать TUN FD в masque.aar: ${e.message}")
            return@withContext
        }

        try {
            val startWithFd = tunnel.javaClass.methods.firstOrNull {
                it.name.equals("startWithFD", ignoreCase = true) && it.parameterTypes.size == 1
            } ?: throw IllegalStateException("Метод Tunnel.startWithFD не найден")
            startWithFd.invoke(tunnel, detachedTunFd.toLong())
        } catch (e: Throwable) {
            runCatching { ParcelFileDescriptor.adoptFd(detachedTunFd).close() }
            stopActiveTunnel()
            running.set(false)
            callbacks.onError("Ошибка запуска пакета TUN в masque.aar: ${e.cause?.message ?: e.message}")
            return@withContext
        }

        val connectedSince = System.currentTimeMillis()
        val serverIp = invokeStringGetter(tunnel, "serverIP")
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
                val totalBytes = invokeLongGetter(tunnel, "trafficBytes", lastTotalBytes)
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
        } finally {
            stopActiveTunnel()
            running.set(false)
        }
    }

    override suspend fun stopTunnel() = withContext(Dispatchers.IO) {
        running.set(false)
        if (nativeLoaded.get()) {
            runCatching {
                mobileClass.methods.firstOrNull {
                    it.name.equals("cancelPendingDial", ignoreCase = true) && it.parameterTypes.isEmpty()
                }?.invoke(null)
            }
        }
        stopActiveTunnel()
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = withContext(Dispatchers.IO) {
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
            runCatching {
                t.javaClass.methods.firstOrNull {
                    it.name == "stop" && it.parameterTypes.isEmpty()
                }?.invoke(t)
            }
        }
    }

    private fun invokeSetter(target: Any, methodName: String, value: String) {
        target.javaClass.methods.firstOrNull {
            it.name.equals(methodName, ignoreCase = true) && it.parameterTypes.size == 1
        }?.invoke(target, value)
    }

    private fun invokeLongSetter(target: Any, methodName: String, value: Long) {
        target.javaClass.methods.firstOrNull {
            it.name.equals(methodName, ignoreCase = true) && it.parameterTypes.size == 1
        }?.let { m ->
            val param = m.parameterTypes[0]
            if (param == Int::class.javaPrimitiveType || param == Int::class.javaObjectType) {
                m.invoke(target, value.toInt())
            } else {
                m.invoke(target, value)
            }
        }
    }

    private fun invokeStringGetter(target: Any, methodName: String): String {
        return runCatching {
            target.javaClass.methods.firstOrNull {
                it.name.equals(methodName, ignoreCase = true) && it.parameterTypes.isEmpty()
            }?.invoke(target)?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun invokeLongGetter(target: Any, methodName: String, defaultValue: Long): Long {
        return runCatching {
            val res = target.javaClass.methods.firstOrNull {
                it.name.equals(methodName, ignoreCase = true) && it.parameterTypes.isEmpty()
            }?.invoke(target)
            (res as? Number)?.toLong() ?: defaultValue
        }.getOrDefault(defaultValue)
    }

    private data class ProfileBundleFiles(
        val dir: File,
        val certFile: File?,
        val keyFile: File?,
        val caFile: File?,
        val echFile: File?
    )

    private fun writeProfileBundleSafely(profile: VpnProfileSpec): ProfileBundleFiles {
        val root = File(context.filesDir, "profiles").apply { mkdirs() }
        val safeKey = profile.stableKey.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "default" }
        val targetDir = File(root, safeKey)
        require(targetDir.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
            "Invalid profile directory path"
        }
        targetDir.mkdirs()

        val metaJson = JSONObject().apply {
            put("name", profile.name)
            put("server", profile.serverHost)
            put("port", profile.serverPort)
            put("sni", profile.sni)
            put("transport", profile.transport)
            put("mtu", profile.mtu)
        }.toString(2)
        File(targetDir, "profile.json").writeText(metaJson)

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
                val cls = Class.forName("mobile.Mobile", false, context.classLoader)
                GomobileMasqueCoreEngine(context.applicationContext, cls)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
