package com.example.core

import android.content.Context
import com.example.cores.BuildConfig
import com.example.data.model.CoreEngineInfo
import com.example.data.model.LogLevel
import com.example.data.model.TunnelTrafficStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Reflection-bridged adapter for official open-source Xray-core Android library:
 * `libv2ray.aar` (`2dust/AndroidLibXrayLite`, downloadable via `./gradlew :cores:downloadVpnCores`).
 */
class XrayLibV2rayCoreEngine private constructor(
    private val appContext: Context,
    private val libClass: Class<*>
) : MasqueCoreEngine {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeController: Any? = null

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "Xray-core (libv2ray.aar)",
        version = BuildConfig.XRAY_RELEASE_TAG.ifBlank { "AndroidLibXrayLite" },
        protocolSpec = "VLESS · Reality · VMess · Trojan · Shadowsocks · WireGuard · SOCKS5",
        isExternalGomobileAar = true,
        abi = "native",
        capabilities = listOf("VLESS/Reality", "XHTTP/gRPC/WS", "VMess", "Trojan", "Shadowsocks", "WireGuard")
    )

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        val profile = config.profile
        val xrayJson = CoreConfigGenerators.buildXrayJson(profile, config.settings)
        val tunPfd = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = profile.clientIpv4.ifBlank { "10.10.0.2/24" },
                ipv6Cidr = profile.clientIpv6.takeIf { it.isNotBlank() },
                mtu = profile.mtu.coerceIn(1200, 1500),
                blocking = false
            )
        )
        if (tunPfd == null) {
            callbacks.onError("Не удалось создать TUN-интерфейс для Xray-core")
            return@withContext
        }

        running.set(true)
        try {
            val assetsDir = File(appContext.filesDir, "xray_assets").apply { mkdirs() }.absolutePath
            runCatching {
                libClass.methods.firstOrNull { it.name == "initCoreEnv" && it.parameterTypes.size == 2 }
                    ?.invoke(null, assetsDir, "")
            }

            val callbackIface = Class.forName("libv2ray.CoreCallbackHandler")
            val handlerProxy = Proxy.newProxyInstance(
                callbackIface.classLoader,
                arrayOf(callbackIface)
            ) { _, method, args ->
                when (method.name) {
                    "startup" -> 0L
                    "shutdown" -> 0L
                    "onEmitStatus" -> {
                        val msg = args?.getOrNull(1)?.toString().orEmpty()
                        if (msg.isNotBlank()) callbacks.onLog(LogLevel.INFO, "[Xray] $msg")
                        0L
                    }
                    else -> 0L
                }
            }

            val newController = libClass.methods.firstOrNull { it.name == "newCoreController" }
                ?: throw IllegalStateException("Метод newCoreController не найден в libv2ray.aar")
            val controller = newController.invoke(null, handlerProxy)
                ?: throw IllegalStateException("newCoreController вернул null")
            activeController = controller

            callbacks.onLog(LogLevel.INFO, "Запуск Xray-core (${profile.vpnProtocol.displayName} → ${profile.serverHost}:${profile.serverPort})…")
            val startLoop = controller.javaClass.methods.firstOrNull { it.name == "startLoop" && it.parameterTypes.size == 2 }
                ?: controller.javaClass.methods.firstOrNull { it.name == "startLoop" && it.parameterTypes.size == 1 }
                ?: throw IllegalStateException("Метод startLoop не найден в CoreController")

            if (startLoop.parameterTypes.size == 2) {
                startLoop.invoke(controller, xrayJson, tunPfd.fd)
            } else {
                startLoop.invoke(controller, xrayJson)
            }

            val connectedAt = System.currentTimeMillis()
            callbacks.onConnected("Xray · ${profile.vpnProtocol.shortBadge}", profile.clientIpv4)

            val queryStatsMethod = controller.javaClass.methods.firstOrNull { it.name == "queryStats" }
            var totalRx = 0L
            var totalTx = 0L
            while (running.get() && coroutineContext.isActive) {
                delay(1_000L)
                val rxDelta = runCatching { (queryStatsMethod?.invoke(controller, "proxy", "downlink") as? Number)?.toLong() ?: 0L }.getOrDefault(0L)
                val txDelta = runCatching { (queryStatsMethod?.invoke(controller, "proxy", "uplink") as? Number)?.toLong() ?: 0L }.getOrDefault(0L)
                totalRx += rxDelta.coerceAtLeast(0L)
                totalTx += txDelta.coerceAtLeast(0L)
                callbacks.onStatsUpdated(
                    TunnelTrafficStats(
                        rxBytes = totalRx,
                        txBytes = totalTx,
                        rxBytesPerSec = rxDelta.coerceAtLeast(0L),
                        txBytesPerSec = txDelta.coerceAtLeast(0L),
                        connectedSinceMs = connectedAt,
                        activeTransport = "Xray · ${profile.vpnProtocol.shortBadge}",
                        assignedIp = profile.clientIpv4
                    )
                )
            }
        } catch (t: Throwable) {
            callbacks.onError("Ошибка ядра Xray-core: ${t.cause?.message ?: t.message ?: t.javaClass.simpleName}")
        } finally {
            stopTunnel()
            runCatching { tunPfd.close() }
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        val controller = activeController
        activeController = null
        runCatching {
            controller?.javaClass?.methods?.firstOrNull { it.name == "stopLoop" }?.invoke(controller)
        }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = tcpProbe(profile)

    companion object {
        const val AAR_FILE_NAME = "libv2ray.aar"
        const val REPO_URL = "https://github.com/2dust/AndroidLibXrayLite"

        fun tryCreate(context: Context): XrayLibV2rayCoreEngine? {
            return runCatching {
                val cls = Class.forName("libv2ray.Libv2ray", false, context.classLoader)
                XrayLibV2rayCoreEngine(context.applicationContext, cls)
            }.getOrNull()
        }
    }
}

/**
 * Reflection-bridged adapter for official open-source sing-box Android library:
 * `libbox.aar` (`SagerNet/sing-box`, placed in `cores/libs/libbox.aar` or configured via `vpn.core.singBoxAarUrl`).
 */
class SingBoxLibboxCoreEngine private constructor(
    private val appContext: Context,
    private val libboxClass: Class<*>
) : MasqueCoreEngine {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeService: Any? = null

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "sing-box (libbox.aar)",
        version = "SagerNet/sing-box",
        protocolSpec = "Hysteria2 · TUIC v5 · VLESS · VMess · Trojan · SS · WireGuard",
        isExternalGomobileAar = true,
        abi = "native",
        capabilities = listOf("Hysteria2", "TUIC v5", "VLESS/Reality", "VMess", "Trojan", "Shadowsocks", "WireGuard")
    )

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        val profile = config.profile
        val tunPfd = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = profile.clientIpv4.ifBlank { "172.19.0.1/30" },
                ipv6Cidr = profile.clientIpv6.takeIf { it.isNotBlank() },
                mtu = profile.mtu.coerceIn(1200, 1500),
                blocking = false
            )
        )
        if (tunPfd == null) {
            callbacks.onError("Не удалось создать TUN-интерфейс для sing-box")
            return@withContext
        }

        running.set(true)
        try {
            // Initialize sing-box writable directories (required on sing-box 1.10+ / Android)
            runCatching {
                val loader = appContext.classLoader
                val baseDir = File(appContext.filesDir, "singbox").apply { mkdirs() }.absolutePath
                val workDir = File(appContext.filesDir, "singbox/work").apply { mkdirs() }.absolutePath
                val tempDir = File(appContext.cacheDir, "singbox").apply { mkdirs() }.absolutePath
                val optClass = Class.forName("io.nekohasekai.libbox.SetupOptions", true, loader)
                val opts = optClass.getDeclaredConstructor().newInstance()
                optClass.methods.firstOrNull { it.name.equals("setBasePath", ignoreCase = true) }?.invoke(opts, baseDir)
                optClass.methods.firstOrNull { it.name.equals("setWorkingPath", ignoreCase = true) }?.invoke(opts, workDir)
                optClass.methods.firstOrNull { it.name.equals("setTempPath", ignoreCase = true) }?.invoke(opts, tempDir)
                libboxClass.methods.firstOrNull { it.name == "setup" && it.parameterTypes.size == 1 }?.invoke(null, opts)
            }

            val singBoxJson = CoreConfigGenerators.buildSingBoxJson(profile, config.settings, tunPfd.fd)
            val platformIface = Class.forName("io.nekohasekai.libbox.PlatformInterface")
            val platformProxy = Proxy.newProxyInstance(
                platformIface.classLoader,
                arrayOf(platformIface)
            ) { _, method, args ->
                when (method.name) {
                    "openTun" -> tunPfd.fd
                    "autoDetectInterfaceControl" -> {
                        val fd = (args?.getOrNull(0) as? Number)?.toInt()
                        if (fd != null) protector.protectFd(fd)
                        null
                    }
                    "usePlatformAutoDetectInterfaceControl" -> true
                    "useProcFS" -> false
                    "writeLog" -> {
                        val msg = args?.getOrNull(0)?.toString().orEmpty()
                        if (msg.isNotBlank()) callbacks.onLog(LogLevel.INFO, "[sing-box] $msg")
                        null
                    }
                    "underNetworkExtension" -> false
                    "includeAllNetworks" -> false
                    else -> defaultReturnValue(method.returnType)
                }
            }

            val newService = libboxClass.methods.firstOrNull {
                it.name == "newService" && it.parameterTypes.size == 2
            } ?: throw IllegalStateException("Метод Libbox.newService не найден в libbox.aar")

            val service = newService.invoke(null, singBoxJson, platformProxy)
                ?: throw IllegalStateException("Libbox.newService вернул null")
            activeService = service

            callbacks.onLog(LogLevel.INFO, "Запуск sing-box (${profile.vpnProtocol.displayName} → ${profile.serverHost}:${profile.serverPort})…")
            service.javaClass.methods.firstOrNull { it.name == "start" && it.parameterTypes.isEmpty() }?.invoke(service)

            val connectedAt = System.currentTimeMillis()
            callbacks.onConnected("sing-box · ${profile.vpnProtocol.shortBadge}", profile.clientIpv4)

            while (running.get() && coroutineContext.isActive) {
                delay(1_000L)
                callbacks.onStatsUpdated(
                    TunnelTrafficStats(
                        connectedSinceMs = connectedAt,
                        activeTransport = "sing-box · ${profile.vpnProtocol.shortBadge}",
                        assignedIp = profile.clientIpv4
                    )
                )
            }
        } catch (t: Throwable) {
            callbacks.onError("Ошибка ядра sing-box: ${t.cause?.message ?: t.message ?: t.javaClass.simpleName}")
        } finally {
            stopTunnel()
            runCatching { tunPfd.close() }
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        val svc = activeService
        activeService = null
        runCatching {
            svc?.javaClass?.methods?.firstOrNull { it.name == "close" && it.parameterTypes.isEmpty() }?.invoke(svc)
        }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = tcpProbe(profile)

    private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        else -> null
    }

    companion object {
        const val AAR_FILE_NAME = "libbox.aar"
        const val REPO_URL = "https://github.com/SagerNet/sing-box"

        fun tryCreate(context: Context): SingBoxLibboxCoreEngine? {
            return runCatching {
                val cls = Class.forName("io.nekohasekai.libbox.Libbox", false, context.classLoader)
                SingBoxLibboxCoreEngine(context.applicationContext, cls)
            }.getOrNull()
        }
    }
}

/**
 * Lazy, reflection-safe adapter for AmneziaWG / WireGuard Go userspace backend:
 * Pulled automatically from Maven Central (`com.zaneschepke:amneziawg-android:2.3.7`)
 * or fallback `com.wireguard.android.backend.GoBackend`.
 * Never initializes native JNI until `startTunnel()` is actually invoked.
 */
class AmneziaWgCoreEngine private constructor(
    private val appContext: Context,
    private val backendClass: Class<*>,
    private val isAmneziaFork: Boolean
) : MasqueCoreEngine {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeTunnelHandle: Int = -1

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = if (isAmneziaFork) "AmneziaWG (Maven Central)" else "WireGuard Go",
        version = if (isAmneziaFork) "amneziawg-android 2.3.7" else "wireguard-go",
        protocolSpec = if (isAmneziaFork) "AmneziaWG (Jc/Jmin/Jmax/S1/S2/H1-H4) · WireGuard" else "WireGuard",
        isExternalGomobileAar = true,
        abi = "native",
        capabilities = if (isAmneziaFork) listOf("AmneziaWG", "WireGuard") else listOf("WireGuard")
    )

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        val profile = config.profile
        val iniConfig = CoreConfigGenerators.buildWireGuardIni(profile, config.settings)
        val tunPfd = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = profile.clientIpv4.ifBlank { "10.66.66.2/32" },
                ipv6Cidr = profile.clientIpv6.takeIf { it.isNotBlank() },
                mtu = profile.mtu.coerceIn(1200, 1500),
                blocking = false
            )
        )
        if (tunPfd == null) {
            callbacks.onError("Не удалось создать TUN-интерфейс для ${profile.vpnProtocol.displayName}")
            return@withContext
        }

        running.set(true)
        try {
            // Trigger class static init / JNI library load lazily right before dialing
            val initializedClass = Class.forName(backendClass.name, true, appContext.classLoader)
            val turnOn = initializedClass.declaredMethods.firstOrNull {
                it.name == "wgTurnOn" && it.parameterTypes.size == 3
            }?.apply { isAccessible = true }
                ?: throw IllegalStateException("Метод wgTurnOn не найден в ${initializedClass.name}")

            // Convert INI to userspace UAPI format if the backend expects UAPI key=value lines
            val wgSettings = runCatching { convertIniToUapiIfAvailable(initializedClass, iniConfig) }
                .getOrDefault(iniConfig)

            callbacks.onLog(LogLevel.INFO, "Запуск ${engineInfo.engineName} (${profile.serverHost}:${profile.serverPort})…")
            val handle = (turnOn.invoke(null, "awg0", tunPfd.fd, wgSettings) as? Number)?.toInt() ?: -1
            if (handle < 0) {
                throw IllegalStateException("wgTurnOn вернул код ошибки $handle")
            }
            activeTunnelHandle = handle

            // Protect AmneziaWG/WireGuard outbound UDP sockets against VPN routing loops
            runCatching {
                val getSocketV4 = initializedClass.declaredMethods.firstOrNull { it.name == "wgGetSocketV4" }
                    ?.apply { isAccessible = true }
                val fd4 = (getSocketV4?.invoke(null, handle) as? Number)?.toInt() ?: -1
                if (fd4 >= 0) protector.protectFd(fd4)

                val getSocketV6 = initializedClass.declaredMethods.firstOrNull { it.name == "wgGetSocketV6" }
                    ?.apply { isAccessible = true }
                val fd6 = (getSocketV6?.invoke(null, handle) as? Number)?.toInt() ?: -1
                if (fd6 >= 0) protector.protectFd(fd6)
            }

            val connectedAt = System.currentTimeMillis()
            callbacks.onConnected(profile.vpnProtocol.shortBadge, profile.clientIpv4)

            val getConfigMethod = initializedClass.declaredMethods.firstOrNull { it.name == "wgGetConfig" }
                ?.apply { isAccessible = true }
            var lastRx = 0L
            var lastTx = 0L

            while (running.get() && coroutineContext.isActive) {
                delay(1_000L)
                var curRx = lastRx
                var curTx = lastTx
                runCatching {
                    val uapiStatus = getConfigMethod?.invoke(null, handle) as? String
                    if (!uapiStatus.isNullOrBlank()) {
                        var sumRx = 0L
                        var sumTx = 0L
                        uapiStatus.lineSequence().forEach { line ->
                            when {
                                line.startsWith("rx_bytes=") -> sumRx += line.substringAfter("=").trim().toLongOrNull() ?: 0L
                                line.startsWith("tx_bytes=") -> sumTx += line.substringAfter("=").trim().toLongOrNull() ?: 0L
                            }
                        }
                        curRx = sumRx
                        curTx = sumTx
                    }
                }
                callbacks.onStatsUpdated(
                    TunnelTrafficStats(
                        rxBytes = curRx,
                        txBytes = curTx,
                        rxBytesPerSec = (curRx - lastRx).coerceAtLeast(0L),
                        txBytesPerSec = (curTx - lastTx).coerceAtLeast(0L),
                        connectedSinceMs = connectedAt,
                        activeTransport = profile.vpnProtocol.shortBadge,
                        assignedIp = profile.clientIpv4
                    )
                )
                lastRx = curRx
                lastTx = curTx
            }
        } catch (t: Throwable) {
            callbacks.onError("Ошибка ядра ${engineInfo.engineName}: ${t.cause?.message ?: t.message ?: t.javaClass.simpleName}")
        } finally {
            stopTunnel()
            runCatching { tunPfd.close() }
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        val handle = activeTunnelHandle
        activeTunnelHandle = -1
        if (handle >= 0) {
            runCatching {
                backendClass.declaredMethods.firstOrNull { it.name == "wgTurnOff" }?.apply {
                    isAccessible = true
                    invoke(null, handle)
                }
            }
        }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = tcpProbe(profile)

    private fun convertIniToUapiIfAvailable(initializedClass: Class<*>, iniConfig: String): String {
        val pkgPrefix = initializedClass.name.substringBefore(".backend.")
        val configClass = Class.forName("$pkgPrefix.config.Config", true, appContext.classLoader)
        val parseMethod = configClass.methods.firstOrNull {
            it.name == "parse" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0].name == "java.io.BufferedReader"
        } ?: return iniConfig
        val parsedConfig = parseMethod.invoke(null, iniConfig.reader().buffered()) ?: return iniConfig
        val toUapi = parsedConfig.javaClass.methods.firstOrNull {
            it.name == "toWgUserspaceString" && it.parameterTypes.isEmpty()
        } ?: return iniConfig
        return (toUapi.invoke(parsedConfig) as? String)?.takeIf { it.isNotBlank() } ?: iniConfig
    }

    companion object {
        const val MAVEN_ARTIFACT = "com.zaneschepke:amneziawg-android:2.3.7"
        const val REPO_URL = "https://github.com/amnezia-vpn/amneziawg-android"

        fun tryCreate(context: Context): AmneziaWgCoreEngine? {
            val awg = runCatching {
                Class.forName("org.amnezia.awg.backend.GoBackend", false, context.classLoader)
            }.getOrNull()
            if (awg != null) return AmneziaWgCoreEngine(context.applicationContext, awg, isAmneziaFork = true)

            val wg = runCatching {
                Class.forName("com.wireguard.android.backend.GoBackend", false, context.classLoader)
            }.getOrNull()
            if (wg != null) return AmneziaWgCoreEngine(context.applicationContext, wg, isAmneziaFork = false)

            return null
        }
    }
}

private suspend fun tcpProbe(profile: VpnProfileSpec): Long? = withContext(Dispatchers.IO) {
    runCatching {
        val start = System.nanoTime()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(profile.serverHost, profile.serverPort), 2_500)
        }
        ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
    }.getOrNull()
}
