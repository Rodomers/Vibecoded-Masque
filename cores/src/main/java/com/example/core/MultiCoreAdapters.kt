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
        GoNativeRuntimeGuard.tryAcquire(GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI)?.let { conflict ->
            callbacks.onError(conflict)
            return@withContext
        }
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
        var fdDetached = false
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
                tunFactory.onTunDetached(tunPfd)
                val detachedFd = tunPfd.detachFd()
                fdDetached = true
                startLoop.invoke(controller, xrayJson, detachedFd)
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
            if (!fdDetached) {
                runCatching { tunPfd.close() }
            }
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
 * Reflection-bridged adapter for unified sing-box Android library `libbox*.aar`
 * (`Leadaxe/sing-box-lx` CommandServer API — supports VLESS mlkem768x25519plus, XHTTP,
 * AmneziaWG 2.0/3.x, Hysteria2, TUIC v5, MASQUE — plus legacy `SagerNet/sing-box` 1.10–1.11).
 */
class SingBoxLibboxCoreEngine private constructor(
    private val appContext: Context,
    private val libboxClass: Class<*>,
    val bundledAarName: String = AAR_FILE_NAME,
    val bundledVersionLabel: String = ""
) : MasqueCoreEngine {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeCommandServer: Any? = null
    @Volatile
    private var activeLegacyService: Any? = null
    private val tunOpenLock = Any()
    @Volatile
    private var activeDetachedTunFd: Int = -1

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "sing-box-lx (${bundledAarName.ifBlank { AAR_FILE_NAME }})",
        // Do NOT call Libbox.version() eagerly here — it initializes libgojni.so at app startup,
        // which collides with libam-go.so if the user connects to AmneziaWG fallback first!
        version = bundledVersionLabel.ifBlank { "libbox" },
        protocolSpec = "VLESS/mlkem/XHTTP · Hysteria2 · TUIC v5 · AmneziaWG 2.0/3.x · WG · MASQUE · VMess · Trojan · SS",
        isExternalGomobileAar = true,
        abi = "native",
        capabilities = listOf(
            "VLESS/Reality/mlkem",
            "XHTTP/WS/gRPC",
            "Hysteria2",
            "TUIC v5",
            "AmneziaWG 2.0/3.x",
            "WireGuard",
            "MASQUE",
            "VMess/Trojan/SS"
        )
    )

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
        val profile = config.profile
        val loader = appContext.classLoader

        // Detect whether this libbox.aar uses sing-box 1.12–1.14+ CommandServer API or legacy newService API
        val newCommandServerMethod = libboxClass.methods.firstOrNull {
            it.name == "newCommandServer" && it.parameterTypes.size == 2
        }
        val legacyNewServiceMethod = libboxClass.methods.firstOrNull {
            it.name == "newService" && it.parameterTypes.size == 2
        }

        if (newCommandServerMethod == null && legacyNewServiceMethod == null) {
            callbacks.onError("Несовместимый libbox.aar: не найдены ни Libbox.newCommandServer, ни Libbox.newService")
            return@withContext
        }

        val useModernApi = newCommandServerMethod != null

        // Leadaxe/sing-box-lx natively supports VLESS encryption (including mlkem768x25519plus).
        val vlessEnc = HybridMasqueCoreEngine.extractVlessEncryption(profile)
        if (vlessEnc.isNotBlank()) {
            callbacks.onLog(LogLevel.INFO, "VLESS с шифрованием $vlessEnc → sing-box-lx")
        }

        running.set(true)
        try {
            // 1. Initialize sing-box writable directories (mandatory on Android / sing-box 1.10–1.14+)
            runCatching {
                val baseDir = File(appContext.filesDir, "singbox").apply { mkdirs() }.absolutePath
                val workDir = File(appContext.filesDir, "singbox/work").apply { mkdirs() }.absolutePath
                val tempDir = File(appContext.cacheDir, "singbox").apply { mkdirs() }.absolutePath
                val optClass = Class.forName("io.nekohasekai.libbox.SetupOptions", true, loader)
                val opts = optClass.getDeclaredConstructor().newInstance()
                optClass.methods.firstOrNull { it.name.equals("setBasePath", ignoreCase = true) }?.invoke(opts, baseDir)
                optClass.methods.firstOrNull { it.name.equals("setWorkingPath", ignoreCase = true) }?.invoke(opts, workDir)
                optClass.methods.firstOrNull { it.name.equals("setTempPath", ignoreCase = true) }?.invoke(opts, tempDir)
                optClass.methods.firstOrNull { it.name.equals("setFixAndroidStack", ignoreCase = true) }?.invoke(opts, true)
                libboxClass.methods.firstOrNull { it.name == "setup" && it.parameterTypes.size == 1 }?.invoke(null, opts)
            }

            // 2. Build PlatformInterface proxy (creates TUN cleanly when sing-box calls openTun)
            val platformIface = Class.forName("io.nekohasekai.libbox.PlatformInterface", true, loader)
            val emptyInterfaceIterator: Any? = runCatching {
                val iterIface = Class.forName("io.nekohasekai.libbox.NetworkInterfaceIterator", true, loader)
                Proxy.newProxyInstance(loader, arrayOf(iterIface)) { _, m, _ ->
                    when (m.name) {
                        "hasNext" -> false
                        else -> defaultReturnValue(m.returnType)
                    }
                }
            }.getOrNull()

            val platformProxy = Proxy.newProxyInstance(
                loader,
                arrayOf(platformIface)
            ) { _, method, args ->
                when (method.name) {
                    "openTun" -> {
                        synchronized(tunOpenLock) {
                            val existingFd = activeDetachedTunFd
                            if (existingFd >= 0) {
                                existingFd
                            } else {
                                val requestedMtu = runCatching {
                                    val opts = args?.getOrNull(0)
                                    (opts?.javaClass?.methods?.firstOrNull { it.name == "getMTU" }?.invoke(opts) as? Number)?.toInt()
                                }.getOrNull()?.takeIf { it in 1200..1500 } ?: profile.mtu.coerceIn(1200, 1500)

                                val established = tunFactory.establishTun(
                                    TunParams(
                                        ipv4Cidr = profile.clientIpv4.ifBlank { "172.19.0.1/30" },
                                        ipv6Cidr = profile.clientIpv6.takeIf { it.isNotBlank() },
                                        mtu = requestedMtu,
                                        blocking = false
                                    )
                                ) ?: throw IllegalStateException("VpnService.Builder.establish() вернул null для sing-box")
                                // Transfer exclusive fd ownership to libbox.so to prevent fdsan double-close SIGABRT
                                tunFactory.onTunDetached(established)
                                val detachedFd = established.detachFd()
                                activeDetachedTunFd = detachedFd
                                detachedFd
                            }
                        }
                    }
                    "autoDetectInterfaceControl" -> {
                        val fd = (args?.getOrNull(0) as? Number)?.toInt()
                        if (fd != null && fd >= 0) protector.protectFd(fd)
                        null
                    }
                    "usePlatformAutoDetectInterfaceControl" -> true
                    "useProcFS" -> false
                    "writeLog" -> {
                        val msg = args?.getOrNull(0)?.toString().orEmpty()
                        if (msg.isNotBlank()) callbacks.onLog(LogLevel.INFO, "[sing-box] $msg")
                        null
                    }
                    "getInterfaces" -> emptyInterfaceIterator
                    "startDefaultInterfaceMonitor" -> {
                        // Immediately inform sing-box of the active physical network interface if possible
                        val listener = args?.getOrNull(0)
                        if (listener != null) {
                            notifyDefaultInterface(listener)
                        }
                        null
                    }
                    "closeDefaultInterfaceMonitor", "startNeighborMonitor", "closeNeighborMonitor",
                    "clearDNSCache", "registerMyInterface", "sendNotification", "cancelNotification" -> null
                    "underNetworkExtension", "underAppStore", "includeAllNetworks",
                    "usePlatformBridge", "usePlatformShell" -> false
                    "localDNSTransport", "readWIFIState", "findConnectionOwner" -> null
                    "tailscaleHostname" -> ""
                    else -> defaultReturnValue(method.returnType)
                }
            }

            callbacks.onLog(
                LogLevel.INFO,
                "Запуск sing-box (${if (useModernApi) "CommandServer" else "BoxService"} · ${profile.vpnProtocol.displayName} → ${profile.serverHost}:${profile.serverPort})…"
            )

            if (useModernApi) {
                val singBoxJson = CoreConfigGenerators.buildSingBoxJson(
                    profile = profile,
                    settings = config.settings,
                    tunFd = null,
                    useModernSchema = true
                )

                val handlerIface = Class.forName("io.nekohasekai.libbox.CommandServerHandler", true, loader)
                val systemProxyStatus = runCatching {
                    Class.forName("io.nekohasekai.libbox.SystemProxyStatus", true, loader)
                        .getDeclaredConstructor().newInstance()
                }.getOrNull()

                val handlerProxy = Proxy.newProxyInstance(
                    loader,
                    arrayOf(handlerIface)
                ) { _, method, args ->
                    when (method.name) {
                        "writeDebugMessage" -> {
                            val msg = args?.getOrNull(0)?.toString().orEmpty()
                            if (msg.isNotBlank()) callbacks.onLog(LogLevel.INFO, "[sing-box] $msg")
                            null
                        }
                        "getSystemProxyStatus" -> systemProxyStatus
                        "serviceStop" -> {
                            running.set(false)
                            null
                        }
                        "serviceReload", "setSystemProxyEnabled", "triggerNativeCrash" -> null
                        "connectSSHAgent" -> -1
                        else -> defaultReturnValue(method.returnType)
                    }
                }

                val server = newCommandServerMethod!!.invoke(null, handlerProxy, platformProxy)
                    ?: throw IllegalStateException("Libbox.newCommandServer вернул null")
                activeCommandServer = server

                server.javaClass.methods.firstOrNull { it.name == "start" && it.parameterTypes.isEmpty() }
                    ?.invoke(server)

                val overrideOptions = Class.forName("io.nekohasekai.libbox.OverrideOptions", true, loader)
                    .getDeclaredConstructor().newInstance()
                val startOrReload = server.javaClass.methods.firstOrNull {
                    it.name == "startOrReloadService" && it.parameterTypes.size == 2
                } ?: throw IllegalStateException("Метод CommandServer.startOrReloadService не найден в libbox.aar")

                startOrReload.invoke(server, singBoxJson, overrideOptions)
            } else {
                // Legacy sing-box 1.10 / 1.11 path
                val established = tunFactory.establishTun(
                    TunParams(
                        ipv4Cidr = profile.clientIpv4.ifBlank { "172.19.0.1/30" },
                        ipv6Cidr = profile.clientIpv6.takeIf { it.isNotBlank() },
                        mtu = profile.mtu.coerceIn(1200, 1500),
                        blocking = false
                    )
                ) ?: throw IllegalStateException("Не удалось создать TUN-интерфейс для sing-box")
                tunFactory.onTunDetached(established)
                val detachedFd = established.detachFd()
                synchronized(tunOpenLock) {
                    activeDetachedTunFd = detachedFd
                }

                val singBoxJson = CoreConfigGenerators.buildSingBoxJson(
                    profile = profile,
                    settings = config.settings,
                    tunFd = detachedFd,
                    useModernSchema = false
                )
                val service = legacyNewServiceMethod!!.invoke(null, singBoxJson, platformProxy)
                    ?: throw IllegalStateException("Libbox.newService вернул null")
                activeLegacyService = service
                service.javaClass.methods.firstOrNull { it.name == "start" && it.parameterTypes.isEmpty() }
                    ?.invoke(service)
            }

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
            val rootCause = unwrapInvocationError(t)
            callbacks.onError("Ошибка ядра sing-box: ${rootCause.message ?: rootCause.javaClass.simpleName}")
        } finally {
            stopTunnel()
        }
    }

    override suspend fun onNetworkChanged(hasNetwork: Boolean) {
        if (!hasNetwork) return
        val server = activeCommandServer ?: return
        runCatching {
            server.javaClass.methods.firstOrNull { it.name == "resetNetwork" && it.parameterTypes.isEmpty() }
                ?.invoke(server)
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        val server = activeCommandServer
        activeCommandServer = null
        if (server != null) {
            runCatching {
                server.javaClass.methods.firstOrNull { it.name == "closeService" && it.parameterTypes.isEmpty() }
                    ?.invoke(server)
            }
            runCatching {
                server.javaClass.methods.firstOrNull { it.name == "close" && it.parameterTypes.isEmpty() }
                    ?.invoke(server)
            }
        }
        val legacy = activeLegacyService
        activeLegacyService = null
        if (legacy != null) {
            runCatching {
                legacy.javaClass.methods.firstOrNull { it.name == "close" && it.parameterTypes.isEmpty() }
                    ?.invoke(legacy)
            }
        }
        synchronized(tunOpenLock) {
            activeDetachedTunFd = -1
        }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = tcpProbe(profile)

    private fun notifyDefaultInterface(listener: Any) {
        runCatching {
            val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java) ?: return
            val active = cm.activeNetwork ?: return
            val lp = cm.getLinkProperties(active) ?: return
            val ifName = lp.interfaceName ?: return
            val ifIndex = java.net.NetworkInterface.getByName(ifName)?.index ?: 0
            val updateMethod = listener.javaClass.methods.firstOrNull {
                it.name == "updateDefaultInterface"
            } ?: return
            when (updateMethod.parameterTypes.size) {
                2 -> updateMethod.invoke(listener, ifName, ifIndex)
                4 -> updateMethod.invoke(listener, ifName, ifIndex, false, false)
            }
        }
    }

    private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Byte::class.javaPrimitiveType -> 0.toByte()
        Short::class.javaPrimitiveType -> 0.toShort()
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        String::class.java -> ""
        else -> null
    }

    companion object {
        const val AAR_FILE_NAME = "libbox.aar"
        const val REPO_URL = "https://github.com/Leadaxe/sing-box-lx"

        fun tryCreate(
            context: Context,
            bundledAarName: String = AAR_FILE_NAME,
            bundledVersionLabel: String = ""
        ): SingBoxLibboxCoreEngine? {
            return runCatching {
                val cls = Class.forName("io.nekohasekai.libbox.Libbox", false, context.classLoader)
                SingBoxLibboxCoreEngine(
                    appContext = context.applicationContext,
                    libboxClass = cls,
                    bundledAarName = bundledAarName.ifBlank { AAR_FILE_NAME },
                    bundledVersionLabel = bundledVersionLabel.trim()
                )
            }.getOrNull()
        }
    }
}

/**
 * Native adapter for AmneziaWG / WireGuard Go userspace backend:
 * - Self-built local AAR (`cores/libs/amneziawg*.aar` or `app/libs/amneziawg*.aar` built via
 *   `:tunnel:assembleRelease` from `amnezia-vpn/amneziawg-android`, supporting
 *   `org.amnezia.awg.backend.GoBackend` or `org.amnezia.awg.GoBackend`, plus AWG 3.x extended keys).
 * - Fallback classic `com.wireguard.android.backend.GoBackend`.
 */
class AmneziaWgCoreEngine private constructor(
    private val appContext: Context,
    private val jniClass: Class<*>,
    private val isAmneziaBackend: Boolean,
    val isLocalAar: Boolean = BuildConfig.AMNEZIAWG_LOCAL_AAR
) : MasqueCoreEngine {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeTunnelHandle: Int = -1
    @Volatile
    private var activeProtector: SocketProtector? = null

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = when {
            isAmneziaBackend -> "AmneziaWG (${BuildConfig.AMNEZIAWG_AAR_NAME.ifBlank { "amneziawg.aar" }})"
            else -> "WireGuard Go"
        },
        version = when {
            isAmneziaBackend -> BuildConfig.AMNEZIAWG_VERSION.ifBlank { "local" }
            else -> "wireguard-go"
        },
        protocolSpec = when {
            isAmneziaBackend -> "AmneziaWG 2.0/3.x (локальный .aar) · WireGuard"
            else -> "WireGuard"
        },
        isExternalGomobileAar = true,
        abi = "native",
        capabilities = when {
            isAmneziaBackend -> listOf("AmneziaWG 2.0/3.x", "WireGuard", "Локальный .aar")
            else -> listOf("WireGuard")
        }
    )

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        val profile = config.profile
        val rawIni = CoreConfigGenerators.buildWireGuardIni(profile, config.settings)

        // 1. Initialize OkHttp Android context BEFORE toAwgQuickStringResolved() and resolve endpoint DNS
        //    BEFORE establishing TUN (so DNS queries use the real physical network).
        if (isAmneziaBackend) {
            initOkHttpPlatformContext()
        }
        val resolvedIni = resolveEndpointInIni(rawIni, profile.serverHost, profile.serverPort, callbacks)
        val droppedKeys = mutableListOf<String>()
        val preparedConfigs = try {
            prepareNativeConfigs(resolvedIni, callbacks, droppedKeys)
        } catch (t: Throwable) {
            val root = unwrapInvocationError(t)
            callbacks.onError("Ошибка разбора конфига ${profile.vpnProtocol.displayName}: ${root.message ?: root.javaClass.simpleName}")
            return@withContext
        }

        // Log non-secret config summary (and any unsupported keys dropped) to aid troubleshooting
        callbacks.onLog(LogLevel.INFO, summarizeSanitizedIni(preparedConfigs.quickIni))
        if (droppedKeys.isNotEmpty()) {
            callbacks.onLog(
                LogLevel.WARN,
                "Ядро amneziawg-android не распознало поля: ${droppedKeys.distinct().joinToString(", ")}. Проверьте версию собранного amneziawg*.aar."
            )
        }

        // 2. Establish Android TUN interface
        val tunPfd = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = profile.clientIpv4.ifBlank { "10.66.66.2/32" },
                ipv6Cidr = profile.clientIpv6.takeIf { it.isNotBlank() },
                mtu = profile.mtu.coerceIn(1200, 1500),
                blocking = true
            )
        )
        if (tunPfd == null) {
            callbacks.onError("Не удалось создать TUN-интерфейс для ${profile.vpnProtocol.displayName}")
            return@withContext
        }

        // 3. Acquire Go runtime guard right before loading AmneziaWG native Go library (libwg-go.so / libawg-go.so / libam-go.so)
        GoNativeRuntimeGuard.tryAcquire(GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO)?.let { conflict ->
            runCatching { tunPfd.close() }
            callbacks.onError(conflict)
            return@withContext
        }

        running.set(true)
        activeProtector = protector
        var fdDetached = false
        try {
            if (isAmneziaBackend) {
                loadAmneziaNativeLibrary(callbacks)
            }

            val initializedClass = Class.forName(jniClass.name, true, appContext.classLoader)
            val coreVersion = runCatching {
                initializedClass.declaredMethods.firstOrNull {
                    (it.name == "awgVersion" || it.name == "wgVersion") && it.parameterTypes.isEmpty()
                }?.apply { isAccessible = true }?.invoke(null)?.toString()
            }.getOrNull()

            callbacks.onLog(
                LogLevel.INFO,
                "Запуск ${engineInfo.engineName}${if (!coreVersion.isNullOrBlank()) " ($coreVersion)" else ""} (${profile.serverHost}:${profile.serverPort})…"
            )

            val awgTurnOn4 = initializedClass.declaredMethods.firstOrNull {
                it.name == "awgTurnOn" && it.parameterTypes.size == 4
            }?.apply { isAccessible = true }

            val awgTurnOn3 = initializedClass.declaredMethods.firstOrNull {
                it.name == "awgTurnOn" && it.parameterTypes.size == 3
            }?.apply { isAccessible = true }

            val wgTurnOn = initializedClass.declaredMethods.firstOrNull {
                it.name == "wgTurnOn" && it.parameterTypes.size == 3
            }?.apply { isAccessible = true }

            val selectedMethodLabel: String
            val selectedFormatLabel: String
            val handle = when {
                awgTurnOn4 != null -> {
                    // 4-arg fork signature expects Quick INI + uapiDir
                    selectedMethodLabel = "awgTurnOn(4)"
                    selectedFormatLabel = "Quick INI"
                    val uapiDirFile = runCatching { appContext.dataDir }.getOrElse { appContext.filesDir }
                    runCatching { File(uapiDirFile, "awg0.sock").delete() }
                    runCatching { File(uapiDirFile, "wireguard/awg0.sock").delete() }
                    callbacks.onLog(LogLevel.INFO, "Передача конфига в $selectedMethodLabel ($selectedFormatLabel)")
                    tunFactory.onTunDetached(tunPfd)
                    val detachedFd = tunPfd.detachFd()
                    fdDetached = true
                    (awgTurnOn4.invoke(null, "awg0", detachedFd, preparedConfigs.quickIni, uapiDirFile.absolutePath) as? Number)?.toInt() ?: -1
                }
                awgTurnOn3 != null -> {
                    // Official `amnezia-vpn/amneziawg-android` passes settings directly to Go's IpcSet (UAPI format!)
                    selectedMethodLabel = "awgTurnOn(3)"
                    selectedFormatLabel = "UAPI (${preparedConfigs.uapiSource})"
                    callbacks.onLog(LogLevel.INFO, "Передача конфига в $selectedMethodLabel ($selectedFormatLabel)")
                    callbacks.onLog(LogLevel.INFO, summarizeAwgUapiState(preparedConfigs.uapi))
                    tunFactory.onTunDetached(tunPfd)
                    val detachedFd = tunPfd.detachFd()
                    fdDetached = true
                    (awgTurnOn3.invoke(null, "awg0", detachedFd, preparedConfigs.uapi) as? Number)?.toInt() ?: -1
                }
                wgTurnOn != null -> {
                    // Classic `wireguard-android` expects UAPI format
                    selectedMethodLabel = "wgTurnOn(3)"
                    selectedFormatLabel = "UAPI (${preparedConfigs.uapiSource})"
                    callbacks.onLog(LogLevel.INFO, "Передача конфига в $selectedMethodLabel ($selectedFormatLabel)")
                    callbacks.onLog(LogLevel.INFO, summarizeAwgUapiState(preparedConfigs.uapi))
                    tunFactory.onTunDetached(tunPfd)
                    val detachedFd = tunPfd.detachFd()
                    fdDetached = true
                    (wgTurnOn.invoke(null, "wg0", detachedFd, preparedConfigs.uapi) as? Number)?.toInt() ?: -1
                }
                else -> throw IllegalStateException("Не найден метод awgTurnOn/wgTurnOn в ${initializedClass.name}")
            }

            if (handle < 0) {
                throw IllegalStateException(
                    "Ядро AmneziaWG/WireGuard вернуло код ошибки $handle " +
                        "($selectedMethodLabel, $selectedFormatLabel${if (!coreVersion.isNullOrBlank()) ", ядро=$coreVersion" else ""}). " +
                        "Проверьте ключи, Endpoint и совместимость параметров Jc/S1-S4/H1-H4/I1 с версией amneziawg.aar."
                )
            }
            activeTunnelHandle = handle
            val (v4Protected, v6Protected) = protectActiveSockets(initializedClass, handle, protector)
            callbacks.onLog(
                LogLevel.INFO,
                "AmneziaWG интерфейс поднят (handle=$handle, protect v4=$v4Protected, v6=$v6Protected)"
            )

            val getConfigMethod = initializedClass.declaredMethods.firstOrNull {
                it.name == "awgGetConfig" || it.name == "wgGetConfig"
            }?.apply { isAccessible = true }

            runCatching {
                val initialUapi = getConfigMethod?.invoke(null, handle) as? String
                if (!initialUapi.isNullOrBlank()) {
                    callbacks.onLog(LogLevel.INFO, summarizeAwgUapiState(initialUapi))
                }
            }

            val connectedAt = System.currentTimeMillis()
            callbacks.onConnected(profile.vpnProtocol.shortBadge, profile.clientIpv4)

            var lastRx = 0L
            var lastTx = 0L
            var handshakeLogged = false
            var noHandshakeWarned = false
            var elapsedSec = 0

            while (running.get() && coroutineContext.isActive) {
                delay(1_000L)
                elapsedSec++
                var curRx = lastRx
                var curTx = lastTx
                var lastHandshakeSec = 0L
                runCatching {
                    val uapiStatus = getConfigMethod?.invoke(null, handle) as? String
                    if (!uapiStatus.isNullOrBlank()) {
                        var sumRx = 0L
                        var sumTx = 0L
                        uapiStatus.lineSequence().forEach { line ->
                            when {
                                line.startsWith("rx_bytes=") -> sumRx += line.substringAfter("=").trim().toLongOrNull() ?: 0L
                                line.startsWith("tx_bytes=") -> sumTx += line.substringAfter("=").trim().toLongOrNull() ?: 0L
                                line.startsWith("last_handshake_time_sec=") -> {
                                    val hs = line.substringAfter("=").trim().toLongOrNull() ?: 0L
                                    if (hs > lastHandshakeSec) lastHandshakeSec = hs
                                }
                            }
                        }
                        curRx = sumRx
                        curTx = sumTx
                    }
                }
                if (!handshakeLogged && (lastHandshakeSec > 0L || curRx > 0L)) {
                    handshakeLogged = true
                    callbacks.onLog(LogLevel.SUCCESS, "Рукопожатие AmneziaWG с сервером успешно установлено")
                } else if (!handshakeLogged && !noHandshakeWarned && elapsedSec >= 12) {
                    noHandshakeWarned = true
                    val droppedHint = if (droppedKeys.isNotEmpty()) {
                        " Пропущены поля: ${droppedKeys.distinct().joinToString(", ")}."
                    } else {
                        " Проверьте совместимость собранного amneziawg*.aar с параметрами сервера."
                    }
                    callbacks.onLog(
                        LogLevel.WARN,
                        "За 12с не получено рукопожатие от сервера (TX=${curTx} Б, RX=0 Б). Проверьте UDP-доступность и совпадение параметров AWG.$droppedHint"
                    )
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
            val rootCause = unwrapInvocationError(t)
            callbacks.onError("Ошибка ядра ${engineInfo.engineName}: ${rootCause.message ?: rootCause.javaClass.simpleName}")
        } finally {
            stopTunnel()
            if (!fdDetached) {
                runCatching { tunPfd.close() }
            }
        }
    }

    override suspend fun onNetworkChanged(hasNetwork: Boolean) {
        if (!hasNetwork) return
        val handle = activeTunnelHandle
        val protector = activeProtector
        if (handle >= 0 && protector != null) {
            runCatching {
                val cls = Class.forName(jniClass.name, true, appContext.classLoader)
                protectActiveSockets(cls, handle, protector)
            }
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        activeProtector = null
        val handle = activeTunnelHandle
        activeTunnelHandle = -1
        if (handle >= 0) {
            runCatching {
                jniClass.declaredMethods.firstOrNull {
                    it.name == "awgTurnOff" || it.name == "wgTurnOff"
                }?.apply {
                    isAccessible = true
                    invoke(null, handle)
                }
            }
        }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = tcpProbe(profile)

    private fun loadAmneziaNativeLibrary(callbacks: CoreEventCallbacks) {
        val nativeDir = runCatching {
            appContext.applicationInfo?.nativeLibraryDir?.let { File(it) }
        }.getOrNull()
        val presentSoNames = runCatching {
            nativeDir?.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".so") }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
        }.getOrDefault(emptyList())

        // Official `amnezia-vpn/amneziawg-android` builds `libwg-go.so` ("wg-go").
        // Also support `libawg-go.so` and legacy `libam-go.so`, prioritizing whichever `.so` exists on disk.
        val prioritized = NATIVE_LIB_CANDIDATES.sortedByDescending { lib ->
            presentSoNames.contains("lib$lib.so")
        }

        val errors = mutableListOf<String>()
        for (libName in prioritized) {
            // 1. Official SharedLibraryLoader bundled inside amneziawg-android
            val sharedLoaderOk = runCatching {
                val loader = Class.forName("org.amnezia.awg.util.SharedLibraryLoader", true, appContext.classLoader)
                val m = loader.methods.firstOrNull {
                    it.name == "loadSharedLibrary" && it.parameterTypes.size == 2 &&
                        it.parameterTypes[0].name == "android.content.Context" &&
                        it.parameterTypes[1] == String::class.java
                } ?: return@runCatching false
                m.invoke(null, appContext, libName)
                true
            }.onFailure { err ->
                errors.add("SharedLibraryLoader($libName): ${unwrapInvocationError(err).message ?: err.javaClass.simpleName}")
            }.getOrDefault(false)
            if (sharedLoaderOk) {
                callbacks.onLog(LogLevel.INFO, "Нативная библиотека загружена: lib$libName.so")
                return
            }

            // 2. ReLinker (if present in classpath)
            val relinkerOk = runCatching {
                val reLinker = Class.forName("com.getkeepsafe.relinker.ReLinker", true, appContext.classLoader)
                val m = reLinker.methods.firstOrNull {
                    it.name == "loadLibrary" && it.parameterTypes.size == 2 &&
                        it.parameterTypes[0].name == "android.content.Context" &&
                        it.parameterTypes[1] == String::class.java
                } ?: return@runCatching false
                m.invoke(null, appContext, libName)
                true
            }.onFailure { err ->
                errors.add("ReLinker($libName): ${unwrapInvocationError(err).message ?: err.javaClass.simpleName}")
            }.getOrDefault(false)
            if (relinkerOk) {
                callbacks.onLog(LogLevel.INFO, "Нативная библиотека загружена: lib$libName.so")
                return
            }

            // 3. Standard Android System.loadLibrary
            val sysLoaded = runCatching {
                System.loadLibrary(libName)
                true
            }.onFailure { err ->
                errors.add("System.loadLibrary($libName): ${err.message ?: err.javaClass.simpleName}")
            }.getOrDefault(false)
            if (sysLoaded) {
                callbacks.onLog(LogLevel.INFO, "Нативная библиотека загружена: lib$libName.so")
                return
            }
        }

        val foundInfo = if (presentSoNames.isNotEmpty()) {
            "Найденные .so: ${presentSoNames.joinToString(", ")}"
        } else {
            "В nativeLibraryDir не найдено ни одной .so-библиотеки"
        }
        throw UnsatisfiedLinkError(
            "Не удалось загрузить нативную библиотеку AmneziaWG (${prioritized.joinToString { "lib$it.so" }}). $foundInfo. " +
                "Детали: ${errors.distinct().take(3).joinToString("; ")}"
        )
    }

    private fun initOkHttpPlatformContext() {
        runCatching {
            val cls = Class.forName("okhttp3.internal.platform.PlatformRegistry", true, appContext.classLoader)
            val inst = cls.getField("INSTANCE").get(null)
            cls.methods.firstOrNull {
                it.name == "setApplicationContext" && it.parameterTypes.size == 1
            }?.invoke(inst, appContext)
        }
    }

    private fun protectActiveSockets(cls: Class<*>, handle: Int, protector: SocketProtector): Pair<Boolean, Boolean> {
        var v4Ok = false
        var v6Ok = false
        runCatching {
            val getV4 = cls.declaredMethods.firstOrNull { it.name == "awgGetSocketV4" || it.name == "wgGetSocketV4" }
                ?.apply { isAccessible = true }
            val fd4 = (getV4?.invoke(null, handle) as? Number)?.toInt() ?: -1
            if (fd4 >= 0) v4Ok = protector.protectFd(fd4)

            val getV6 = cls.declaredMethods.firstOrNull { it.name == "awgGetSocketV6" || it.name == "wgGetSocketV6" }
                ?.apply { isAccessible = true }
            val fd6 = (getV6?.invoke(null, handle) as? Number)?.toInt() ?: -1
            if (fd6 >= 0) v6Ok = protector.protectFd(fd6)
        }
        return v4Ok to v6Ok
    }

    private fun summarizeSanitizedIni(ini: String): String = summarizeAwgIni(ini)

    /**
     * Pre-resolves domain endpoints to literal IPv4/IPv6 BEFORE the TUN interface is established,
     * so DNS queries always route over the real physical network.
     */
    private fun resolveEndpointInIni(
        rawIni: String,
        fallbackHost: String,
        fallbackPort: Int,
        callbacks: CoreEventCallbacks
    ): String {
        val cleanHost = fallbackHost.trim().trim('[', ']')
        if (cleanHost.isBlank()) return rawIni
        val isLiteralIp = cleanHost.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) || cleanHost.contains(":")
        if (isLiteralIp) return rawIni

        val resolvedIp = runCatching {
            val addrs = java.net.InetAddress.getAllByName(cleanHost)
            val v4 = addrs.firstOrNull { it is java.net.Inet4Address }
            (v4 ?: addrs.firstOrNull())?.hostAddress
        }.getOrNull()

        if (resolvedIp.isNullOrBlank()) {
            callbacks.onLog(LogLevel.WARN, "Не удалось заранее разрешить DNS для $cleanHost — пробуем исходный адрес")
            return rawIni
        }

        val formattedEndpoint = if (resolvedIp.contains(":")) "[$resolvedIp]:$fallbackPort" else "$resolvedIp:$fallbackPort"
        callbacks.onLog(LogLevel.INFO, "DNS $cleanHost → $formattedEndpoint")
        return rawIni.lineSequence().joinToString("\n") { line ->
            if (line.trim().startsWith("Endpoint", ignoreCase = true) && line.contains("=")) {
                "Endpoint = $formattedEndpoint"
            } else {
                line
            }
        }
    }

    private data class PreparedAwgConfigs(
        val quickIni: String,
        val uapi: String,
        val uapiSource: String
    )

    /**
     * Prepares both config formats needed across WireGuard/AmneziaWG JNI variants:
     * - Official `amnezia-vpn/amneziawg-android` (`awgTurnOn(String, int, String)`) and classic
     *   `wireguard-android` (`wgTurnOn(String, int, String)`) pass settings straight into Go's
     *   `device.IpcSet(...)`, which **requires UAPI key=value format with hex keys** — passing
     *   `[Interface]` Quick INI makes `awgTurnOn` return `-1`.
     * - 4-arg `awgTurnOn(String, int, String, String)` signatures accept Quick INI format.
     */
    private fun prepareNativeConfigs(
        resolvedIni: String,
        callbacks: CoreEventCallbacks,
        droppedKeysOut: MutableList<String>
    ): PreparedAwgConfigs {
        val (sanitizedIni, dropped) = filterSupportedIniKeys(resolvedIni)
        droppedKeysOut.addAll(dropped)

        val fallbackUapi = convertAwgIniToUapi(sanitizedIni)

        // org.amnezia.awg.config.Attribute.LINE_PATTERN truncates values at '#'.
        // If any obfuscation CPS string (I1..I5) contains '#', bypass Config.parse completely.
        if (hasHashInCpsPacket(sanitizedIni)) {
            callbacks.onLog(
                LogLevel.INFO,
                "Обнаружен символ '#' в I1–I5 — формируем UAPI напрямую без усечения парсером"
            )
            return PreparedAwgConfigs(
                quickIni = sanitizedIni,
                uapi = fallbackUapi,
                uapiSource = "direct-no-truncate"
            )
        }

        val configClassName = if (isAmneziaBackend) "org.amnezia.awg.config.Config" else "com.wireguard.config.Config"
        val configClass = runCatching {
            Class.forName(configClassName, true, appContext.classLoader)
        }.getOrNull() ?: return PreparedAwgConfigs(sanitizedIni, fallbackUapi, "kotlin-uapi")

        val parseMethod = configClass.methods.firstOrNull {
            it.name == "parse" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0].name == "java.io.BufferedReader"
        } ?: return PreparedAwgConfigs(sanitizedIni, fallbackUapi, "kotlin-uapi")

        val parsed = runCatching {
            parseMethod.invoke(null, sanitizedIni.reader().buffered())
        }.getOrElse { firstErr ->
            callbacks.onLog(
                LogLevel.WARN,
                "Строгий парсер AWG отклонил часть параметров (${unwrapInvocationError(firstErr).message?.take(120) ?: "syntax"}); используем прямой конвертер UAPI"
            )
            return PreparedAwgConfigs(sanitizedIni, fallbackUapi, "kotlin-uapi-fallback")
        } ?: return PreparedAwgConfigs(sanitizedIni, fallbackUapi, "kotlin-uapi")

        // Build Quick INI (only used for 4-arg awgTurnOn)
        val quickIni = if (isAmneziaBackend) {
            val quickResolved = parsed.javaClass.methods.firstOrNull {
                it.name == "toAwgQuickStringResolved" && it.parameterTypes.size == 4
            }
            val resolvedRes = quickResolved?.let {
                runCatching { it.invoke(parsed, false, false, true, appContext) as? String }.getOrNull()
            }
            if (!resolvedRes.isNullOrBlank()) {
                resolvedRes
            } else {
                val quickSimple = parsed.javaClass.methods.firstOrNull {
                    it.name == "toAwgQuickString" && it.parameterTypes.size == 1
                }
                quickSimple?.let {
                    runCatching { it.invoke(parsed, false) as? String }.getOrNull()
                }?.takeIf { it.isNotBlank() } ?: sanitizedIni
            }
        } else {
            sanitizedIni
        }

        // Build UAPI userspace string (required by official 3-arg awgTurnOn & wgTurnOn)
        var uapiResult: String? = null
        var uapiSource = "kotlin-uapi"

        val awgUserspaceCtx = parsed.javaClass.methods.firstOrNull {
            it.name == "toAwgUserspaceString" && it.parameterTypes.size == 2
        }
        if (awgUserspaceCtx != null) {
            val res = runCatching { awgUserspaceCtx.invoke(parsed, true, appContext) as? String }.getOrNull()
            if (!res.isNullOrBlank() && res.contains("private_key=")) {
                uapiResult = res
                uapiSource = "toAwgUserspaceString(2)"
            }
        }
        if (uapiResult == null) {
            val zeroArgUserspace = parsed.javaClass.methods.firstOrNull {
                (it.name == "toAwgUserspaceString" || it.name == "toWgUserspaceString") &&
                    it.parameterTypes.isEmpty()
            }
            if (zeroArgUserspace != null) {
                val res = runCatching { zeroArgUserspace.invoke(parsed) as? String }.getOrNull()
                if (!res.isNullOrBlank() && res.contains("private_key=")) {
                    uapiResult = res
                    uapiSource = "${zeroArgUserspace.name}()"
                }
            }
        }

        return PreparedAwgConfigs(
            quickIni = quickIni,
            uapi = uapiResult ?: fallbackUapi,
            uapiSource = uapiSource
        )
    }

    private fun filterSupportedIniKeys(rawIni: String): Pair<String, List<String>> =
        filterAwgIniKeys(rawIni, preserveExtendedKeys = isLocalAar)

    companion object {
        const val REPO_URL = "https://github.com/amnezia-vpn/amneziawg-android"
        val NATIVE_LIB_CANDIDATES = listOf("wg-go", "awg-go", "am-go")

        internal fun base64KeyToHex(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.matches(Regex("^[0-9a-fA-F]{64}$"))) return trimmed.lowercase()
            val decoded = runCatching { java.util.Base64.getDecoder().decode(trimmed) }.getOrNull()
            if (decoded != null && decoded.size == 32) {
                return decoded.joinToString("") { "%02x".format(it) }
            }
            return trimmed
        }

        /**
         * Pure-Kotlin conversion from WireGuard / AmneziaWG Quick INI to Go userspace UAPI format
         * expected by `device.IpcSet(...)` (`awgTurnOn(3)` / `wgTurnOn(3)`).
         * Strips Quick-only keys (`Address`, `DNS`, `MTU`, etc.) that cause Go UAPI to return `-1`.
         */
        fun convertAwgIniToUapi(rawIni: String): String {
            val quickOnlyInterfaceKeys = setOf(
                "address", "dns", "mtu", "table", "fwmark",
                "preup", "postup", "predown", "postdown", "saveconfig"
            )
            var section = ""
            var emittedReplacePeers = false
            val lines = mutableListOf<String>()

            rawIni.lineSequence().forEach { rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) return@forEach
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    section = trimmed.substring(1, trimmed.length - 1).trim().lowercase()
                    if (section == "peer" && !emittedReplacePeers) {
                        lines.add("replace_peers=true")
                        emittedReplacePeers = true
                    }
                    return@forEach
                }
                if (!trimmed.contains("=")) return@forEach
                val keyLower = trimmed.substringBefore("=").trim().lowercase()
                val value = trimmed.substringAfter("=").trim()
                if (value.isEmpty()) return@forEach

                when (section) {
                    "interface" -> {
                        if (keyLower in quickOnlyInterfaceKeys) return@forEach
                        when (keyLower) {
                            "privatekey", "private_key" -> lines.add("private_key=${base64KeyToHex(value)}")
                            "listenport", "listen_port" -> lines.add("listen_port=$value")
                            else -> lines.add("$keyLower=$value")
                        }
                    }
                    "peer" -> {
                        when (keyLower) {
                            "publickey", "public_key" -> lines.add("public_key=${base64KeyToHex(value)}")
                            "presharedkey", "preshared_key", "pre_shared_key", "psk" ->
                                lines.add("preshared_key=${base64KeyToHex(value)}")
                            "endpoint" -> lines.add("endpoint=$value")
                            "allowedips", "allowed_ips" -> {
                                value.split(",")
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                                    .forEach { cidr -> lines.add("allowed_ip=$cidr") }
                            }
                            "persistentkeepalive", "persistent_keepalive", "persistent_keepalive_interval" -> {
                                val ka = value.toIntOrNull()
                                if (ka != null && ka > 0) {
                                    lines.add("persistent_keepalive_interval=$ka")
                                }
                            }
                            else -> lines.add("$keyLower=$value")
                        }
                    }
                }
            }
            return lines.joinToString("\n") + if (lines.isNotEmpty()) "\n" else ""
        }

        fun tryCreate(context: Context): AmneziaWgCoreEngine? {
            // Inspect official `amnezia-vpn/amneziawg-android` (`org.amnezia.awg.backend.GoBackend`)
            // and legacy package (`org.amnezia.awg.GoBackend`) without running JNI static initializers.
            val candidateClasses = listOf(
                "org.amnezia.awg.backend.GoBackend",
                "org.amnezia.awg.GoBackend"
            )
            for (className in candidateClasses) {
                val cls = runCatching {
                    Class.forName(className, false, context.classLoader)
                }.getOrNull()
                if (cls != null) {
                    val hasJni = cls.declaredMethods.any { it.name == "awgTurnOn" || it.name == "wgTurnOn" }
                    if (hasJni) {
                        return AmneziaWgCoreEngine(
                            appContext = context.applicationContext,
                            jniClass = cls,
                            isAmneziaBackend = true,
                            isLocalAar = BuildConfig.AMNEZIAWG_LOCAL_AAR
                        )
                    }
                }
            }

            val wg = runCatching {
                Class.forName("com.wireguard.android.backend.GoBackend", false, context.classLoader)
            }.getOrNull()
            if (wg != null) {
                return AmneziaWgCoreEngine(
                    appContext = context.applicationContext,
                    jniClass = wg,
                    isAmneziaBackend = false,
                    isLocalAar = BuildConfig.AMNEZIAWG_LOCAL_AAR
                )
            }

            return null
        }

        fun filterAwgIniKeys(
            rawIni: String,
            preserveExtendedKeys: Boolean = false
        ): Pair<String, List<String>> {
            val canonicalInterface = mapOf(
                "privatekey" to "PrivateKey",
                "private_key" to "PrivateKey",
                "address" to "Address",
                "dns" to "DNS",
                "mtu" to "MTU",
                "listenport" to "ListenPort",
                "listen_port" to "ListenPort",
                "jc" to "Jc",
                "jmin" to "Jmin",
                "jmax" to "Jmax",
                "s1" to "S1",
                "s2" to "S2",
                "s3" to "S3",
                "s4" to "S4",
                "h1" to "H1",
                "h2" to "H2",
                "h3" to "H3",
                "h4" to "H4",
                "i1" to "I1",
                "i2" to "I2",
                "i3" to "I3",
                "i4" to "I4",
                "i5" to "I5"
            )
            val canonicalPeer = mapOf(
                "publickey" to "PublicKey",
                "public_key" to "PublicKey",
                "presharedkey" to "PreSharedKey",
                "preshared_key" to "PreSharedKey",
                "pre_shared_key" to "PreSharedKey",
                "psk" to "PreSharedKey",
                "endpoint" to "Endpoint",
                "allowedips" to "AllowedIPs",
                "allowed_ips" to "AllowedIPs",
                "persistentkeepalive" to "PersistentKeepalive",
                "persistent_keepalive" to "PersistentKeepalive",
                "persistent_keepalive_interval" to "PersistentKeepalive"
            )
            // Extended / AWG 3.x keys are preserved for self-built local amneziawg*.aar
            val droppedKeys = mutableListOf<String>()
            var section = ""
            val filtered = buildString {
                rawIni.lineSequence().forEach { line ->
                    val trimmed = line.trim()
                    when {
                        trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";") -> Unit
                        trimmed.startsWith("[") && trimmed.endsWith("]") -> {
                            section = trimmed.substring(1, trimmed.length - 1).trim().lowercase()
                            when (section) {
                                "interface" -> appendLine("[Interface]")
                                "peer" -> appendLine("[Peer]")
                                else -> appendLine(trimmed)
                            }
                        }
                        trimmed.contains("=") -> {
                            val rawKey = trimmed.substringBefore("=").trim()
                            val keyLower = rawKey.lowercase()
                            val value = trimmed.substringAfter("=").trim()
                            val canonicalKey = when (section) {
                                "interface" -> canonicalInterface[keyLower]
                                "peer" -> canonicalPeer[keyLower]
                                else -> null
                            }
                            if (canonicalKey != null && value.isNotEmpty()) {
                                appendLine("$canonicalKey = $value")
                            } else if (preserveExtendedKeys && value.isNotEmpty() && section in setOf("interface", "peer")) {
                                // Keep AWG 3.x / custom keys intact for self-built official AmneziaWG AARs
                                appendLine("$rawKey = $value")
                            } else if (value.isNotEmpty() && section in setOf("interface", "peer")) {
                                // Only record key name — NEVER record values (could contain secrets)
                                droppedKeys.add(rawKey)
                            }
                        }
                    }
                }
            }
            return filtered to droppedKeys
        }

        fun hasHashInCpsPacket(ini: String): Boolean {
            return ini.lineSequence().any { line ->
                val trimmed = line.trim()
                if (!trimmed.contains("=")) return@any false
                val key = trimmed.substringBefore("=").trim().lowercase()
                val value = trimmed.substringAfter("=").trim()
                key in setOf("i1", "i2", "i3", "i4", "i5") && value.contains("#")
            }
        }

        fun summarizeAwgIni(ini: String): String {
            var endpoint = ""
            var hasPriv = false
            var hasPub = false
            var hasPsk = false
            val params = linkedMapOf<String, String>()
            val safeKeys = setOf(
                "mtu", "jc", "jmin", "jmax", "s1", "s2", "s3", "s4",
                "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
                "j1", "j2", "j3", "itime", "persistentkeepalive", "allowedips"
            )
            ini.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.contains("=") && !trimmed.startsWith("#")) {
                    val key = trimmed.substringBefore("=").trim()
                    val keyLower = key.lowercase()
                    val value = trimmed.substringAfter("=").trim()
                    when {
                        keyLower == "endpoint" -> endpoint = value
                        keyLower == "privatekey" -> hasPriv = value.isNotBlank()
                        keyLower == "publickey" -> hasPub = value.isNotBlank()
                        keyLower == "presharedkey" -> hasPsk = value.isNotBlank()
                        keyLower in safeKeys -> {
                            params[key] = previewNonSecret(keyLower, value)
                        }
                    }
                }
            }
            val paramStr = params.entries.joinToString(", ") { (k, v) -> "$k=$v" }
            val keysStr = "priv=${if (hasPriv) "ok" else "no"}, pub=${if (hasPub) "ok" else "no"}, psk=${if (hasPsk) "ok" else "no"}"
            return "AWG конфиг подготовлен (Endpoint=$endpoint, $keysStr${if (paramStr.isNotBlank()) ", $paramStr" else ""})"
        }

        fun summarizeAwgUapiState(uapi: String): String {
            var endpoint = ""
            var listenPort = ""
            var hasPriv = false
            var hasPub = false
            var hasPsk = false
            var keepalive = ""
            val allowedIps = mutableListOf<String>()
            val awg = linkedMapOf<String, String>()
            val safeAwgKeys = setOf(
                "jc", "jmin", "jmax", "s1", "s2", "s3", "s4",
                "h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
                "j1", "j2", "j3", "itime"
            )
            uapi.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (!trimmed.contains("=")) return@forEach
                val key = trimmed.substringBefore("=").trim().lowercase()
                val value = trimmed.substringAfter("=").trim()
                when {
                    key == "private_key" -> hasPriv = value.isNotBlank() && !value.all { it == '0' }
                    key == "public_key" -> hasPub = value.isNotBlank() && !value.all { it == '0' }
                    key == "preshared_key" -> hasPsk = value.isNotBlank() && !value.all { it == '0' }
                    key == "listen_port" -> listenPort = value
                    key == "endpoint" -> endpoint = value
                    key == "persistent_keepalive_interval" -> keepalive = value
                    key == "allowed_ip" -> allowedIps.add(value)
                    key in safeAwgKeys -> awg[key] = previewNonSecret(key, value)
                }
            }
            val parts = buildList {
                if (endpoint.isNotBlank()) add("ep=$endpoint")
                if (listenPort.isNotBlank()) add("lport=$listenPort")
                add("priv=${if (hasPriv) "ok" else "no"}")
                add("pub=${if (hasPub) "ok" else "no"}")
                add("psk=${if (hasPsk) "ok" else "no"}")
                if (keepalive.isNotBlank()) add("ka=$keepalive")
                if (allowedIps.isNotEmpty()) add("allowed=${allowedIps.joinToString(",")}")
                awg.entries.forEach { (k, v) -> add("$k=$v") }
            }
            return "AWG UAPI (Go): ${parts.joinToString(", ")}"
        }

        private fun previewNonSecret(keyLower: String, value: String): String {
            return if (keyLower in setOf("i1", "i2", "i3", "i4", "i5")) {
                if (value.length <= 48) value else "${value.take(45)}…(len=${value.length})"
            } else {
                value.take(64)
            }
        }
    }
}

private fun unwrapInvocationError(t: Throwable): Throwable {
    var cur: Throwable = t
    while (cur is java.lang.reflect.InvocationTargetException && cur.targetException != null) {
        cur = cur.targetException
    }
    return cur.cause ?: cur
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
