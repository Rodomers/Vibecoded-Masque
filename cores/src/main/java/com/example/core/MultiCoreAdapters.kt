package com.example.core

import android.content.Context
import com.example.cores.BuildConfig
import com.example.data.model.CoreEngineInfo
import com.example.data.model.LogLevel
import com.example.data.model.TunnelTrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Reflection-bridged adapter for official open-source Xray-core Android library:
 * `libv2ray.aar` (`2dust/AndroidLibXrayLite`, downloadable via `./gradlew :cores:downloadVpnCores`).
 */
class XrayLibV2rayCoreEngine private constructor(
    private val appContext: Context,
    private val libClass: Class<*>,
    val bundledAarName: String = AAR_FILE_NAME,
    val bundledVersionLabel: String = ""
) : MasqueCoreEngine {

    private val running = AtomicBoolean(false)
    private val activeSessionSeq = AtomicLong(0L)
    @Volatile
    private var activeController: Any? = null

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "Xray-core (${bundledAarName.ifBlank { AAR_FILE_NAME }})",
        version = bundledVersionLabel.ifBlank { "libv2ray" },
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

        val mySessionId = activeSessionSeq.incrementAndGet()
        running.set(true)
        var fdDetached = false
        try {
            val assetsDir = File(appContext.filesDir, "xray_assets").apply { mkdirs() }.absolutePath
            runCatching {
                libClass.methods.firstOrNull { it.name == "initCoreEnv" && it.parameterTypes.size == 2 }
                    ?.invoke(null, assetsDir, "")
            }
            runCatching {
                val ver = libClass.methods.firstOrNull { it.name == "checkVersionX" && it.parameterTypes.isEmpty() }
                    ?.invoke(null)?.toString()?.trim().orEmpty()
                if (ver.isNotBlank()) {
                    CoreBinaryVersionDetector.saveRuntimeVersion(appContext, CoreBinaryVersionDetector.CORE_XRAY, ver)
                }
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
            val pm = appContext.getSystemService(android.os.PowerManager::class.java)
            while (running.get() && coroutineContext.isActive) {
                val interactive = runCatching { pm?.isInteractive != false }.getOrDefault(true)
                delay(if (interactive) 1_000L else 8_000L)
                if (!interactive) continue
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            callbacks.onError("Ошибка ядра Xray-core: ${t.cause?.message ?: t.message ?: t.javaClass.simpleName}")
        } finally {
            withContext(NonCancellable) {
                if (activeSessionSeq.get() == mySessionId) {
                    stopTunnel()
                }
                if (!fdDetached) {
                    runCatching { tunPfd.close() }
                }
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

        fun tryCreate(
            context: Context,
            bundledAarName: String = AAR_FILE_NAME,
            bundledVersionLabel: String = ""
        ): XrayLibV2rayCoreEngine? {
            return runCatching {
                val cls = Class.forName("libv2ray.Libv2ray", false, context.classLoader)
                XrayLibV2rayCoreEngine(
                    appContext = context.applicationContext,
                    libClass = cls,
                    bundledAarName = bundledAarName.ifBlank { AAR_FILE_NAME },
                    bundledVersionLabel = bundledVersionLabel
                )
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
    private val unexpectedStop = AtomicBoolean(false)
    private val activeSessionSeq = AtomicLong(0L)
    @Volatile
    private var activeCommandServer: Any? = null
    @Volatile
    private var activeCommandClient: Any? = null
    @Volatile
    private var activeLegacyService: Any? = null
    private val tunOpenLock = Any()
    @Volatile
    private var activeDetachedTunFd: Int = -1
    @Volatile
    private var activePhysicalNetwork: android.net.Network? = null
    @Volatile
    private var activeInterfaceListener: Any? = null
    @Volatile
    private var registeredNetworkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastPrimaryLinkSignature: String = ""
    @Volatile
    private var lastSoftResetElapsedMs: Long = 0L
    @Volatile
    private var lastHardResetElapsedMs: Long = 0L

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "sing-box-lx (${bundledAarName.ifBlank { AAR_FILE_NAME }})",
        // Do NOT call Libbox.version() eagerly here — it initializes libgojni.so at app startup,
        // which collides with libwg-go.so if the user connects to AmneziaWG first!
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

        // Detect whether this libbox.aar uses sing-box 1.12–1.14+ CommandServer(handler, platformInterface)
        // or legacy newService(config, platformInterface) API.
        val newCommandServerMethod = libboxClass.methods.firstOrNull {
            it.name == "newCommandServer" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[1].name.contains("PlatformInterface")
        }
        val legacyNewServiceMethod = libboxClass.methods.firstOrNull {
            it.name == "newService" && it.parameterTypes.size == 2
        }

        if (newCommandServerMethod == null && legacyNewServiceMethod == null) {
            callbacks.onError("Несовместимый libbox.aar: не найдены ни Libbox.newCommandServer(handler, platform), ни Libbox.newService")
            return@withContext
        }

        val useModernApi = newCommandServerMethod != null
        val tunIpv4Default = CoreConfigGenerators.effectiveSingBoxTunIpv4(profile)

        val vlessEnc = HybridMasqueCoreEngine.extractVlessEncryption(profile)
        if (vlessEnc.isNotBlank()) {
            val encScheme = vlessEnc.split(".").take(3).joinToString(".")
            callbacks.onLog(LogLevel.INFO, "VLESS с шифрованием $encScheme → sing-box-lx")
        }

        val mySessionId = activeSessionSeq.incrementAndGet()
        running.set(true)
        unexpectedStop.set(false)
        val tempDirFile = File(appContext.cacheDir, "singbox").apply { mkdirs() }
        val coreLogFile = File(tempDirFile, "singbox.log").apply {
            runCatching { if (exists()) delete() }
        }
        val directLogCount = java.util.concurrent.atomic.AtomicInteger(0)
        val fileLogCount = java.util.concurrent.atomic.AtomicInteger(0)
        val protectOkCount = java.util.concurrent.atomic.AtomicInteger(0)
        val protectFailCount = java.util.concurrent.atomic.AtomicInteger(0)
        val dnsQueryCount = java.util.concurrent.atomic.AtomicInteger(0)
        val ansiEscapeRegex = Regex("""\u001B\[[0-9;]*[a-zA-Z]""")
        val recentCoreLines = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        val emitCoreLog: (String) -> Unit = { rawLine ->
            val cleaned = ansiEscapeRegex.replace(rawLine, "").trim()
            if (cleaned.isNotEmpty() && synchronized(recentCoreLines) {
                    val isNew = recentCoreLines.add(cleaned)
                    if (recentCoreLines.size > 300) {
                        val iter = recentCoreLines.iterator()
                        if (iter.hasNext()) {
                            iter.next()
                            iter.remove()
                        }
                    }
                    isNew
                }
            ) {
                callbacks.onLog(classifySingBoxLogLevel(cleaned), "[sing-box] $cleaned")
            }
        }
        var logFileOffset = 0L
        val flushCoreLogFile: (Boolean) -> Unit = { flushTrailing ->
            if (coreLogFile.exists()) {
                runCatching {
                    val len = coreLogFile.length()
                    if (len < logFileOffset) logFileOffset = 0L
                    // If CommandClient / writeLog is already streaming live logs, just advance offset
                    // so we never duplicate every ERROR line 500ms later from the file tailer.
                    if (directLogCount.get() > 0 && !flushTrailing) {
                        logFileOffset = len
                        return@runCatching
                    }
                    if (len > logFileOffset) {
                        java.io.RandomAccessFile(coreLogFile, "r").use { raf ->
                            // If a huge burst occurred (e.g. DEBUG level), jump to the freshest 16 KiB tail
                            if (len - logFileOffset > 256 * 1024L) {
                                logFileOffset = (len - 16 * 1024L).coerceAtLeast(0L)
                                raf.seek(logFileOffset)
                                val skipped = raf.readLine()
                                if (skipped != null) {
                                    logFileOffset = raf.filePointer
                                }
                            }
                            raf.seek(logFileOffset)
                            val remaining = (len - logFileOffset).coerceAtMost(64 * 1024L).toInt()
                            if (remaining > 0) {
                                val buf = ByteArray(remaining)
                                val read = raf.read(buf)
                                if (read > 0) {
                                    val chunk = String(buf, 0, read, Charsets.UTF_8)
                                    val lastNl = chunk.lastIndexOf('\n')
                                    val complete = when {
                                        lastNl >= 0 -> {
                                            logFileOffset += chunk.substring(0, lastNl + 1).toByteArray(Charsets.UTF_8).size
                                            chunk.substring(0, lastNl)
                                        }
                                        flushTrailing -> {
                                            logFileOffset += read
                                            chunk
                                        }
                                        else -> ""
                                    }
                                    if (complete.isNotBlank()) {
                                        var emittedThisTick = 0
                                        complete.lineSequence().forEach { line ->
                                            if (emittedThisTick < MAX_SINGBOX_FILE_LOG_LINES_PER_FLUSH && line.isNotBlank()) {
                                                emittedThisTick++
                                                fileLogCount.incrementAndGet()
                                                emitCoreLog(line)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        try {
            // 1. Initialize sing-box writable directories (mandatory on Android / sing-box 1.10–1.15+)
            runCatching {
                val baseDir = File(appContext.filesDir, "singbox").apply { mkdirs() }.absolutePath
                val workDir = File(appContext.filesDir, "singbox/work").apply { mkdirs() }.absolutePath
                val tempDir = tempDirFile.absolutePath
                val optClass = Class.forName("io.nekohasekai.libbox.SetupOptions", true, loader)
                val opts = optClass.getDeclaredConstructor().newInstance()
                optClass.methods.firstOrNull { it.name.equals("setBasePath", ignoreCase = true) }?.invoke(opts, baseDir)
                optClass.methods.firstOrNull { it.name.equals("setWorkingPath", ignoreCase = true) }?.invoke(opts, workDir)
                optClass.methods.firstOrNull { it.name.equals("setTempPath", ignoreCase = true) }?.invoke(opts, tempDir)
                optClass.methods.firstOrNull { it.name.equals("setFixAndroidStack", ignoreCase = true) }?.invoke(opts, true)
                optClass.methods.firstOrNull { it.name.equals("setLogMaxLines", ignoreCase = true) && it.parameterTypes.size == 1 }?.invoke(opts, 500)
                libboxClass.methods.firstOrNull { it.name == "setup" && it.parameterTypes.size == 1 }?.invoke(null, opts)
                // Keep Go GC on standard Android behavior (false): Libbox.setMemoryLimit(true) sets iOS 30 MiB
                // soft cap + GOGC=10, which causes continuous 100% CPU GC thrashing & severe heating on Android.
                libboxClass.methods.firstOrNull {
                    it.name == "setMemoryLimit" && it.parameterTypes.size == 1
                }?.invoke(null, false)
            }

            // Record exact runtime Libbox.version() safely inside the `:vpn` process
            val runtimeVersion = runCatching {
                libboxClass.methods.firstOrNull { it.name == "version" && it.parameterTypes.isEmpty() }
                    ?.invoke(null)?.toString()?.trim().orEmpty()
            }.getOrDefault("")
            if (runtimeVersion.isNotBlank()) {
                CoreBinaryVersionDetector.saveRuntimeVersion(appContext, CoreBinaryVersionDetector.CORE_SINGBOX, runtimeVersion)
            }

            // Discover real physical network BEFORE establishing TUN so DNS and DefaultInterfaceMonitor never pick tun0
            val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
            activePhysicalNetwork = findBestPhysicalNetwork(cm)
            val physicalDns = findPhysicalIpv4Dns(cm, activePhysicalNetwork)
            val localDnsProxy = createLocalDnsTransportProxy(loader, cm, callbacks, dnsQueryCount)
            val connectionOwnerCache = java.util.concurrent.atomic.AtomicReference<ConnectionOwnerReflection?>(null)
            val connectionOwnerWarned = AtomicBoolean(false)
            val connectionOwnerLogged = AtomicBoolean(false)
            val interfacesLogged = AtomicBoolean(false)
            val protectFirstLogged = AtomicBoolean(false)
            val protectWarned = AtomicBoolean(false)
            val activeCallbacks = callbacks

            // 2. Build PlatformInterface proxy with real physical network monitoring, interface table, and local DNS
            val platformIface = Class.forName("io.nekohasekai.libbox.PlatformInterface", true, loader)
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
                                val opts = args?.getOrNull(0)
                                val requestedMtu = runCatching {
                                    (opts?.javaClass?.methods?.firstOrNull { it.name == "getMTU" }?.invoke(opts) as? Number)?.toInt()
                                }.getOrNull()?.takeIf { it in 1200..1500 } ?: profile.mtu.coerceIn(1200, 1500)

                                val autoRoute = runCatching {
                                    opts?.javaClass?.methods?.firstOrNull {
                                        it.name == "getAutoRoute" && it.parameterTypes.isEmpty()
                                    }?.invoke(opts) as? Boolean
                                }.getOrNull() ?: true

                                val requestedIpv4 = extractCidrsFromTunOptions(opts, "getInet4Address").firstOrNull()
                                    ?: tunIpv4Default
                                val requestedIpv6 = extractCidrsFromTunOptions(opts, "getInet6Address").firstOrNull()
                                    ?: profile.clientIpv6.takeIf { config.settings.enableIpv6 && it.isNotBlank() }

                                // Match official SagerNet/sing-box-for-android VPNService.openTun:
                                // Always configure VpnService.Builder with TunOptions.dnsServerAddress (typically 172.19.0.2),
                                // NEVER public 1.1.1.1/9.9.9.9 which Android Private DNS (Automatic) upgrades to DoT:853!
                                val tunDnsServers = extractDnsServersFromTunOptions(opts).ifEmpty {
                                    listOfNotNull(deriveTunPeerIpv4(requestedIpv4))
                                }

                                val ipv4Routes: List<String>
                                val ipv6Routes: List<String>
                                val ipv4ExcludeRoutes: List<String>
                                val ipv6ExcludeRoutes: List<String>
                                if (autoRoute) {
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                        ipv4Routes = extractCidrsFromTunOptions(opts, "getInet4RouteAddress")
                                        ipv6Routes = extractCidrsFromTunOptions(opts, "getInet6RouteAddress")
                                        ipv4ExcludeRoutes = extractCidrsFromTunOptions(opts, "getInet4RouteExcludeAddress")
                                        ipv6ExcludeRoutes = extractCidrsFromTunOptions(opts, "getInet6RouteExcludeAddress")
                                    } else {
                                        ipv4Routes = extractCidrsFromTunOptions(opts, "getInet4RouteRange")
                                        ipv6Routes = extractCidrsFromTunOptions(opts, "getInet6RouteRange")
                                        ipv4ExcludeRoutes = emptyList()
                                        ipv6ExcludeRoutes = emptyList()
                                    }
                                } else {
                                    ipv4Routes = emptyList()
                                    ipv6Routes = emptyList()
                                    ipv4ExcludeRoutes = emptyList()
                                    ipv6ExcludeRoutes = emptyList()
                                }

                                val established = tunFactory.establishTun(
                                    TunParams(
                                        ipv4Cidr = requestedIpv4,
                                        ipv6Cidr = requestedIpv6,
                                        mtu = requestedMtu,
                                        blocking = false,
                                        dnsServersOverride = tunDnsServers,
                                        hasDefaultRoute = autoRoute,
                                        ipv4Routes = ipv4Routes,
                                        ipv6Routes = ipv6Routes,
                                        ipv4ExcludeRoutes = ipv4ExcludeRoutes,
                                        ipv6ExcludeRoutes = ipv6ExcludeRoutes
                                    )
                                ) ?: throw IllegalStateException("VpnService.Builder.establish() вернул null для sing-box")
                                // Transfer exclusive fd ownership to libbox.so to prevent fdsan double-close SIGABRT
                                tunFactory.onTunDetached(established)
                                val detachedFd = established.detachFd()
                                activeDetachedTunFd = detachedFd
                                activeCallbacks.onLog(
                                    LogLevel.INFO,
                                    "[sing-box] TUN открыт (fd=$detachedFd, ipv4=$requestedIpv4" +
                                        "${if (!requestedIpv6.isNullOrBlank()) ", ipv6=$requestedIpv6" else ""}" +
                                        ", dns=${tunDnsServers.joinToString(",").ifBlank { "default" }}" +
                                        ", mtu=$requestedMtu, stack=${config.settings.singBoxTunStack.code}" +
                                        ", routes=${ipv4Routes.size}, excl=${ipv4ExcludeRoutes.size})"
                                )
                                detachedFd
                            }
                        }
                    }
                    "autoDetectInterfaceControl" -> {
                        val fd = (args?.getOrNull(0) as? Number)?.toInt()
                        if (fd != null && fd >= 0) {
                            val ok = protector.protectFd(fd)
                            if (ok) {
                                protectOkCount.incrementAndGet()
                            } else {
                                protectFailCount.incrementAndGet()
                            }
                            if (protectFirstLogged.compareAndSet(false, true)) {
                                activeCallbacks.onLog(
                                    if (ok) LogLevel.INFO else LogLevel.WARN,
                                    "[sing-box] autoDetectInterfaceControl(fd=$fd) → protect=$ok"
                                )
                            } else if (!ok && protectWarned.compareAndSet(false, true)) {
                                activeCallbacks.onLog(
                                    LogLevel.WARN,
                                    "[sing-box] VpnService.protect(fd=$fd) вернул false — исходящие сокеты могут зацикливаться"
                                )
                            }
                        }
                        null
                    }
                    "usePlatformAutoDetectInterfaceControl",
                    "usePlatformDefaultInterfaceMonitor",
                    "usePlatformInterfaceGetter" -> true
                    "useProcFS" -> false
                    "writeLog" -> {
                        val msg = args?.getOrNull(0)?.toString().orEmpty()
                        if (msg.isNotBlank()) {
                            directLogCount.incrementAndGet()
                            emitCoreLog(msg)
                        }
                        null
                    }
                    "getInterfaces" -> buildNetworkInterfaceIterator(loader, cm, activeCallbacks, interfacesLogged)
                    "startDefaultInterfaceMonitor" -> {
                        val listener = args?.getOrNull(0)
                        if (listener != null) {
                            startPhysicalNetworkMonitor(cm, listener, activeCallbacks)
                        }
                        null
                    }
                    "closeDefaultInterfaceMonitor" -> {
                        stopPhysicalNetworkMonitor(cm)
                        null
                    }
                    "localDNSTransport" -> localDnsProxy
                    "startNeighborMonitor", "closeNeighborMonitor",
                    "clearDNSCache", "registerMyInterface", "sendNotification", "cancelNotification" -> null
                    "underNetworkExtension", "underAppStore", "includeAllNetworks",
                    "usePlatformBridge", "usePlatformShell" -> false
                    "readWIFIState" -> null
                    "findConnectionOwner" -> {
                        val result = resolveConnectionOwner(
                            loader = loader,
                            cm = cm,
                            returnType = method.returnType,
                            args = args,
                            cache = connectionOwnerCache
                        )
                        if (result == null && method.returnType != Void.TYPE && connectionOwnerWarned.compareAndSet(false, true)) {
                            callbacks.onLog(
                                LogLevel.WARN,
                                "[sing-box] Не удалось создать объект ConnectionOwner (${method.returnType.name}) для findConnectionOwner"
                            )
                        } else if (result != null && connectionOwnerLogged.compareAndSet(false, true)) {
                            callbacks.onLog(LogLevel.INFO, "[sing-box] findConnectionOwner активен (${method.returnType.simpleName})")
                        }
                        result
                    }
                    "tailscaleHostname" -> ""
                    else -> defaultReturnValue(method.returnType)
                }
            }

            val verLabel = runtimeVersion.ifBlank { bundledVersionLabel }
            callbacks.onLog(
                LogLevel.INFO,
                "Запуск sing-box${if (verLabel.isNotBlank()) " ($verLabel)" else ""} " +
                    "(${if (useModernApi) "CommandServer" else "BoxService"} · ${profile.vpnProtocol.displayName} → ${profile.serverHost}:${profile.serverPort})…"
            )

            val singBoxJson: String
            if (useModernApi) {
                singBoxJson = CoreConfigGenerators.buildSingBoxJson(
                    profile = profile,
                    settings = config.settings,
                    tunFd = null,
                    useModernSchema = true,
                    useLocalDirectDns = localDnsProxy != null,
                    directDnsServer = physicalDns,
                    // Keep lightweight file log alongside CommandClient: at default WARN level a
                    // healthy tunnel writes 0 bytes (and we only poll when screen is on), while
                    // guaranteeing ERROR/WARN visibility across every libbox ABI variant.
                    logFilePath = coreLogFile.absolutePath
                )
                callbacks.onLog(LogLevel.INFO, summarizeSingBoxOutbound(singBoxJson))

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
                            if (msg.isNotBlank()) {
                                directLogCount.incrementAndGet()
                                emitCoreLog(msg)
                            }
                            null
                        }
                        "getSystemProxyStatus" -> systemProxyStatus
                        "serviceStop" -> {
                            if (running.getAndSet(false)) {
                                unexpectedStop.set(true)
                            }
                            null
                        }
                        "serviceReload", "setSystemProxyEnabled", "triggerNativeCrash" -> null
                        "connectSSHAgent" -> -1
                        else -> defaultReturnValue(method.returnType)
                    }
                }

                val server = newCommandServerMethod.invoke(null, handlerProxy, platformProxy)
                    ?: throw IllegalStateException("Libbox.newCommandServer вернул null")
                activeCommandServer = server

                server.javaClass.methods.firstOrNull { it.name == "start" && it.parameterTypes.isEmpty() }
                    ?.invoke(server)

                val overrideOptions = Class.forName("io.nekohasekai.libbox.OverrideOptions", true, loader)
                    .getDeclaredConstructor().newInstance()
                val startOrReload = server.javaClass.methods.firstOrNull {
                    it.name == "startOrReloadService" && it.parameterTypes.size == 2
                } ?: throw IllegalStateException("Метод CommandServer.startOrReloadService не найден в libbox.aar")

                try {
                    startOrReload.invoke(server, singBoxJson, overrideOptions)
                } catch (startErr: Throwable) {
                    val root = unwrapInvocationError(startErr)
                    val errMsg = root.message.orEmpty()
                    if (profile.vpnProtocol == com.example.data.model.VpnProtocol.MASQUE && errMsg.contains("unknown field", ignoreCase = true)) {
                        callbacks.onLog(
                            LogLevel.WARN,
                            "[sing-box] Текущая сборка libbox.aar не поддерживает опциональные поля masque-client ($errMsg) — повторный запуск с минимальным конфигом…"
                        )
                        val minimalJson = CoreConfigGenerators.buildMinimalSingBoxMasqueJson(singBoxJson)
                        startOrReload.invoke(server, minimalJson, overrideOptions)
                    } else {
                        throw startErr
                    }
                }

                // Subscribe to live CommandLog stream AFTER startOrReloadService so the service log
                // factory is already active (lines are deduplicated with singbox.log via recentCoreLines).
                activeCommandClient = tryAttachCommandLogClient(
                    loader = loader,
                    directLogCount = directLogCount,
                    emitCoreLog = emitCoreLog,
                    callbacks = activeCallbacks
                )

                flushCoreLogFile(false)
                if (activeDetachedTunFd < 0) {
                    throw IllegalStateException(
                        "sing-box не вызвал openTun() после старта сервиса — трафик не будет идти через VPN"
                    )
                }
            } else {
                // Legacy sing-box 1.10 / 1.11 path
                val established = tunFactory.establishTun(
                    TunParams(
                        ipv4Cidr = tunIpv4Default,
                        ipv6Cidr = profile.clientIpv6.takeIf { config.settings.enableIpv6 && it.isNotBlank() },
                        mtu = profile.mtu.coerceIn(1200, 1500),
                        blocking = false,
                        dnsServersOverride = listOfNotNull(deriveTunPeerIpv4(tunIpv4Default))
                    )
                ) ?: throw IllegalStateException("Не удалось создать TUN-интерфейс для sing-box")
                tunFactory.onTunDetached(established)
                val detachedFd = established.detachFd()
                synchronized(tunOpenLock) {
                    activeDetachedTunFd = detachedFd
                }

                singBoxJson = CoreConfigGenerators.buildSingBoxJson(
                    profile = profile,
                    settings = config.settings,
                    tunFd = detachedFd,
                    useModernSchema = false,
                    useLocalDirectDns = false,
                    directDnsServer = physicalDns,
                    logFilePath = coreLogFile.absolutePath
                )
                callbacks.onLog(LogLevel.INFO, summarizeSingBoxOutbound(singBoxJson))

                val service = legacyNewServiceMethod!!.invoke(null, singBoxJson, platformProxy)
                    ?: throw IllegalStateException("Libbox.newService вернул null")
                activeLegacyService = service
                service.javaClass.methods.firstOrNull { it.name == "start" && it.parameterTypes.isEmpty() }
                    ?.invoke(service)
                flushCoreLogFile(false)
            }

            val connectedAt = System.currentTimeMillis()
            val uid = android.os.Process.myUid()
            val baseRx = readUidRxBytes(uid)
            val baseTx = readUidTxBytes(uid)
            var lastRx = 0L
            var lastTx = 0L
            var tickCount = 0
            var zeroTrafficWarned = false
            var stallTxDeltaAccum = 0L
            var stallDnsAccum = 0
            var activeStallMs = 0L
            var idleNoTrafficMs = 0L
            var stageEnteredElapsedMs = 0L
            var stallStage = 0 // 0=healthy, 1=soft reset done, 2=hard reset done
            var lastResetElapsedMs = 0L
            var lastLoopElapsedMs = android.os.SystemClock.elapsedRealtime()
            var lastDnsCount = dnsQueryCount.get()
            callbacks.onConnected("sing-box · ${profile.vpnProtocol.shortBadge}", tunIpv4Default)

            val pm = appContext.getSystemService(android.os.PowerManager::class.java)
            while (running.get() && coroutineContext.isActive) {
                val interactive = runCatching { pm?.isInteractive != false }.getOrDefault(true)
                delay(if (interactive) 1_000L else 8_000L)
                tickCount++
                if (interactive) {
                    flushCoreLogFile(false)
                }
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                val rawDeltaMs = (nowElapsed - lastLoopElapsedMs).coerceAtLeast(1L)
                val tickDeltaMs = rawDeltaMs.coerceIn(0L, 2_000L)
                lastLoopElapsedMs = nowElapsed
                val curRawRx = readUidRxBytes(uid)
                val curRawTx = readUidTxBytes(uid)
                val totalRx = if (baseRx >= 0L && curRawRx >= baseRx) curRawRx - baseRx else lastRx
                val totalTx = if (baseTx >= 0L && curRawTx >= baseTx) curRawTx - baseTx else lastTx
                val rxDeltaBytes = (totalRx - lastRx).coerceAtLeast(0L)
                val txDeltaBytes = (totalTx - lastTx).coerceAtLeast(0L)
                val rxRate = (rxDeltaBytes * 1_000L / rawDeltaMs).coerceAtLeast(0L)
                val txRate = (txDeltaBytes * 1_000L / rawDeltaMs).coerceAtLeast(0L)
                val curDnsCount = dnsQueryCount.get()
                val dnsDelta = (curDnsCount - lastDnsCount).coerceAtLeast(0)
                lastRx = totalRx
                lastTx = totalTx
                lastDnsCount = curDnsCount
                if (!zeroTrafficWarned && tickCount >= 6 && totalRx < 16_384L) {
                    zeroTrafficWarned = true
                    flushCoreLogFile(true)
                    callbacks.onLog(
                        LogLevel.WARN,
                        "[sing-box] Диагностика (6с): rx=$totalRx Б, tx=$totalTx Б · protect ok=${protectOkCount.get()}/fail=${protectFailCount.get()} · " +
                            "dns=${dnsQueryCount.get()} · logs(cb=${directLogCount.get()}, file=${fileLogCount.get()})"
                    )
                }

                // Doze-safe stall watchdog: caps per-tick active stall accumulation at 2s so waking
                // from Doze never triggers false-positive closeConnections() or tunnel restarts,
                // while enforcing genuine grace windows between soft reset -> hard reset -> restart.
                if (config.settings.backgroundWatchdog && (totalRx > 0L || tickCount >= 10)) {
                    if (rxDeltaBytes > 0L) {
                        activeStallMs = 0L
                        idleNoTrafficMs = 0L
                        stallTxDeltaAccum = 0L
                        stallDnsAccum = 0
                        stallStage = 0
                        stageEnteredElapsedMs = 0L
                    } else if (txDeltaBytes > 0L || dnsDelta > 0) {
                        idleNoTrafficMs = 0L
                        activeStallMs += tickDeltaMs
                        stallTxDeltaAccum += txDeltaBytes
                        stallDnsAccum += dnsDelta
                        val hasRealAttempt = stallTxDeltaAccum >= 4_096L || stallDnsAccum >= 3
                        when {
                            stallStage == 0 && activeStallMs >= 16_000L && hasRealAttempt &&
                                (nowElapsed - lastResetElapsedMs >= 30_000L) -> {
                                stallStage = 1
                                stageEnteredElapsedMs = nowElapsed
                                lastResetElapsedMs = nowElapsed
                                callbacks.onLog(
                                    LogLevel.WARN,
                                    "[sing-box] Возможный простой канала (${activeStallMs / 1000L}с активного TX без RX) — мягкое обновление маршрута и DNS…"
                                )
                                resetSingBoxNetwork(closeAllConnections = false)
                            }
                            stallStage == 1 && activeStallMs >= 30_000L &&
                                (nowElapsed - stageEnteredElapsedMs >= 14_000L) &&
                                (stallTxDeltaAccum >= 8_192L || stallDnsAccum >= 5) -> {
                                stallStage = 2
                                stageEnteredElapsedMs = nowElapsed
                                lastResetElapsedMs = nowElapsed
                                callbacks.onLog(
                                    LogLevel.WARN,
                                    "[sing-box] Зависание канала подтверждено (${activeStallMs / 1000L}с без RX) — пересоздание сокетов…"
                                )
                                resetSingBoxNetwork(closeAllConnections = true)
                            }
                            stallStage == 2 && activeStallMs >= 46_000L &&
                                (nowElapsed - stageEnteredElapsedMs >= 16_000L) -> {
                                callbacks.onLog(
                                    LogLevel.WARN,
                                    "[sing-box] Канал не восстановился после сброса сокетов — перезапуск туннеля…"
                                )
                                break
                            }
                        }
                    } else if (activeStallMs > 0L || stallStage > 0) {
                        idleNoTrafficMs += tickDeltaMs
                        if (idleNoTrafficMs >= 25_000L) {
                            activeStallMs = 0L
                            idleNoTrafficMs = 0L
                            stallTxDeltaAccum = 0L
                            stallDnsAccum = 0
                            stallStage = 0
                            stageEnteredElapsedMs = 0L
                        }
                    }
                }

                if (interactive) {
                    callbacks.onStatsUpdated(
                        TunnelTrafficStats(
                            rxBytes = totalRx,
                            txBytes = totalTx,
                            rxBytesPerSec = rxRate,
                            txBytesPerSec = txRate,
                            connectedSinceMs = connectedAt,
                            activeTransport = "sing-box · ${profile.vpnProtocol.shortBadge}",
                            assignedIp = tunIpv4Default
                        )
                    )
                }
            }

            if (unexpectedStop.getAndSet(false)) {
                callbacks.onError("Сервис sing-box остановился неожиданно — проверьте журнал туннеля выше.")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            flushCoreLogFile(true)
            val rootCause = unwrapInvocationError(t)
            callbacks.onError("Ошибка ядра sing-box: ${rootCause.message ?: rootCause.javaClass.simpleName}")
        } finally {
            withContext(NonCancellable) {
                if (activeSessionSeq.get() == mySessionId) {
                    flushCoreLogFile(true)
                    stopTunnel()
                }
            }
        }
    }

    override suspend fun onNetworkChanged(hasNetwork: Boolean, hardReset: Boolean) {
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        val prevPhys = activePhysicalNetwork
        val phys = if (hasNetwork) findBestPhysicalNetwork(cm) else null
        activePhysicalNetwork = phys
        if (phys != null && cm != null) {
            lastPrimaryLinkSignature = computeStableLinkSignature(cm.getLinkProperties(phys))
        }
        activeInterfaceListener?.let { listener ->
            notifyDefaultInterface(cm, listener, phys)
        }
        if (!hasNetwork) return
        // CRITICAL: CommandServer.resetNetwork() calls http2.ClientConn.Close() on gRPC/HTTP2
        // transports, terminating every live stream immediately. Only call it on genuine physical
        // network switches (hardReset=true) or when the physical network handle actually changed!
        if (hardReset || (prevPhys != null && phys != null && phys != prevPhys)) {
            resetSingBoxNetwork(closeAllConnections = true)
        }
    }

    private fun resetSingBoxNetwork(closeAllConnections: Boolean) {
        val server = activeCommandServer ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (closeAllConnections) {
            if (now - lastHardResetElapsedMs < 1_500L) return
            lastHardResetElapsedMs = now
            lastSoftResetElapsedMs = now
        } else {
            if (now - lastSoftResetElapsedMs < 2_000L) return
            lastSoftResetElapsedMs = now
        }
        runCatching {
            server.javaClass.methods.firstOrNull { it.name == "resetNetwork" && it.parameterTypes.isEmpty() }
                ?.invoke(server)
        }
        if (closeAllConnections) {
            runCatching {
                server.javaClass.methods.firstOrNull { it.name == "closeConnections" && it.parameterTypes.isEmpty() }
                    ?.invoke(server)
            }
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        val client = activeCommandClient
        activeCommandClient = null
        if (client != null) {
            runCatching {
                client.javaClass.methods.firstOrNull { it.name == "disconnect" && it.parameterTypes.isEmpty() }
                    ?.invoke(client)
            }
        }
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        stopPhysicalNetworkMonitor(cm)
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
        lastReportedInterfaceKey = ""
        synchronized(tunOpenLock) {
            activeDetachedTunFd = -1
        }
        runCatching {
            File(appContext.cacheDir, "singbox/singbox.log").delete()
        }
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = tcpProbe(profile)

    private fun startPhysicalNetworkMonitor(
        cm: android.net.ConnectivityManager?,
        listener: Any,
        callbacks: CoreEventCallbacks? = null
    ) {
        activeInterfaceListener = listener
        val initial = findBestPhysicalNetwork(cm)
        activePhysicalNetwork = initial
        lastPrimaryLinkSignature = if (initial != null && cm != null) {
            computeStableLinkSignature(cm.getLinkProperties(initial))
        } else {
            ""
        }
        notifyDefaultInterface(cm, listener, initial, callbacks)

        if (cm == null) return
        stopPhysicalNetworkMonitor(cm, clearListener = false)
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val prev = activePhysicalNetwork
                val best = findBestPhysicalNetwork(cm) ?: network
                if (best != prev && shouldSwitchToCandidate(cm, prev, best)) {
                    activePhysicalNetwork = best
                    lastPrimaryLinkSignature = computeStableLinkSignature(cm.getLinkProperties(best))
                    activeInterfaceListener?.let { notifyDefaultInterface(cm, it, best, callbacks) }
                    if (prev != null) {
                        resetSingBoxNetwork(closeAllConnections = true)
                    }
                }
            }

            override fun onLinkPropertiesChanged(
                network: android.net.Network,
                linkProperties: android.net.LinkProperties
            ) {
                // Ignore secondary/standby network updates (e.g., LTE rmnet while on Wi-Fi)
                val currentPrimary = activePhysicalNetwork ?: findBestPhysicalNetwork(cm)
                if (currentPrimary != null && network != currentPrimary) return
                val newSig = computeStableLinkSignature(linkProperties)
                val prevSig = lastPrimaryLinkSignature
                if (newSig.isBlank() || newSig == prevSig) return
                val prevIpPart = prevSig.substringBeforeLast('|', "")
                val newIpPart = newSig.substringBeforeLast('|', "")
                lastPrimaryLinkSignature = newSig
                activePhysicalNetwork = network
                activeInterfaceListener?.let { notifyDefaultInterface(cm, it, network, callbacks) }
                // Only reset sing-box sockets if the actual interface IP changed — routine DNS or
                // router advertisement refreshes must NEVER call resetNetwork() (which kills gRPC/H2).
                if (prevIpPart.isNotBlank() && newIpPart != prevIpPart) {
                    resetSingBoxNetwork(closeAllConnections = true)
                }
            }

            override fun onCapabilitiesChanged(
                network: android.net.Network,
                networkCapabilities: android.net.NetworkCapabilities
            ) {
                if (!networkCapabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return
                val prev = activePhysicalNetwork
                val best = findBestPhysicalNetwork(cm) ?: return
                if (best != prev && shouldSwitchToCandidate(cm, prev, best)) {
                    activePhysicalNetwork = best
                    lastPrimaryLinkSignature = computeStableLinkSignature(cm.getLinkProperties(best))
                    activeInterfaceListener?.let { notifyDefaultInterface(cm, it, best, callbacks) }
                    if (prev != null) {
                        resetSingBoxNetwork(closeAllConnections = true)
                    }
                }
            }

            override fun onLost(network: android.net.Network) {
                val prev = activePhysicalNetwork
                val next = findBestPhysicalNetwork(cm)
                if (network != prev && next == prev) return
                activePhysicalNetwork = next
                lastPrimaryLinkSignature = if (next != null) {
                    computeStableLinkSignature(cm.getLinkProperties(next))
                } else {
                    ""
                }
                activeInterfaceListener?.let { notifyDefaultInterface(cm, it, next, callbacks) }
                if (next != null && next != prev) {
                    resetSingBoxNetwork(closeAllConnections = true)
                }
            }
        }
        val req = android.net.NetworkRequest.Builder()
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            cm.registerNetworkCallback(req, callback)
            registeredNetworkCallback = callback
        }.onFailure { err ->
            callbacks?.onLog(LogLevel.WARN, "[sing-box] Ошибка мониторинга сети: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    private fun stopPhysicalNetworkMonitor(
        cm: android.net.ConnectivityManager?,
        clearListener: Boolean = true
    ) {
        val cb = registeredNetworkCallback
        registeredNetworkCallback = null
        lastPrimaryLinkSignature = ""
        if (cb != null && cm != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        if (clearListener) {
            activeInterfaceListener = null
        }
    }

    private fun computeStableLinkSignature(lp: android.net.LinkProperties?): String {
        if (lp == null) return ""
        val ifName = lp.interfaceName?.trim().orEmpty()
        val addrs = lp.linkAddresses
            .mapNotNull { it.address?.hostAddress?.substringBefore('%')?.trim() }
            .filter { it.isNotBlank() && !it.startsWith("fe80:", ignoreCase = true) }
            .distinct()
            .sorted()
        val dns = lp.dnsServers
            .mapNotNull { it.hostAddress?.substringBefore('%')?.trim() }
            .filter { it.isNotBlank() && !it.startsWith("fe80:", ignoreCase = true) }
            .distinct()
            .sorted()
        return "$ifName|${addrs.joinToString(",")}|${dns.joinToString(",")}"
    }

    @Suppress("DEPRECATION")
    private fun findBestPhysicalNetwork(cm: android.net.ConnectivityManager?): android.net.Network? {
        if (cm == null) return null
        return runCatching {
            val all = cm.allNetworks.orEmpty()
            var bestNet: android.net.Network? = null
            var bestScore = -1
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val lp = cm.getLinkProperties(net)
                val ifName = lp?.interfaceName.orEmpty()
                if (ifName.startsWith("tun", ignoreCase = true)) continue
                val validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val transportScore = when {
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> 40
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> 30
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
                    else -> 10
                }
                val score = if (validated) transportScore * 10 else transportScore
                if (score > bestScore) {
                    bestScore = score
                    bestNet = net
                }
            }
            bestNet
        }.getOrNull()
    }

    private fun shouldSwitchToCandidate(
        cm: android.net.ConnectivityManager?,
        current: android.net.Network?,
        candidate: android.net.Network
    ): Boolean {
        if (current == null || cm == null) return true
        if (current == candidate) return false
        val currentCaps = runCatching { cm.getNetworkCapabilities(current) }.getOrNull()
        val candidateCaps = runCatching { cm.getNetworkCapabilities(candidate) }.getOrNull() ?: return false
        val currentAlive = currentCaps != null &&
            currentCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            currentCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val currentTier = transportTier(currentCaps)
        val candidateTier = transportTier(candidateCaps)
        val candidateValidated = candidateCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return shouldSwitchPrimaryNetwork(
            currentAlive = currentAlive,
            currentTransportTier = currentTier,
            candidateTransportTier = candidateTier,
            candidateValidated = candidateValidated
        )
    }

    private fun transportTier(caps: android.net.NetworkCapabilities?): Int {
        if (caps == null) return 0
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> 40
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> 30
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
            else -> 10
        }
    }

    private fun findPhysicalIpv4Dns(
        cm: android.net.ConnectivityManager?,
        network: android.net.Network?
    ): String? {
        if (cm == null || network == null) return null
        return runCatching {
            cm.getLinkProperties(network)
                ?.dnsServers
                ?.firstOrNull { it is java.net.Inet4Address }
                ?.hostAddress
        }.getOrNull()
    }

    private var lastReportedInterfaceKey: String = ""

    private fun notifyDefaultInterface(
        cm: android.net.ConnectivityManager?,
        listener: Any,
        network: android.net.Network?,
        callbacks: CoreEventCallbacks? = null
    ) {
        runCatching {
            val updateMethod = listener.javaClass.methods.firstOrNull {
                it.name == "updateDefaultInterface"
            } ?: return
            if (cm == null || network == null) {
                if (lastReportedInterfaceKey != "none") {
                    lastReportedInterfaceKey = "none"
                    callbacks?.onLog(LogLevel.WARN, "[sing-box] Физический интерфейс по умолчанию недоступен")
                }
                when (updateMethod.parameterTypes.size) {
                    2 -> updateMethod.invoke(listener, "", -1)
                    4 -> updateMethod.invoke(listener, "", -1, false, false)
                }
                return
            }
            val lp = cm.getLinkProperties(network) ?: return
            val ifName = lp.interfaceName ?: return
            if (ifName.startsWith("tun", ignoreCase = true)) return
            val ifIndex = resolveInterfaceIndex(ifName)
            val caps = cm.getNetworkCapabilities(network)
            val isExpensive = caps != null && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val isConstrained = false
            val key = "$ifName:$ifIndex:$isExpensive"
            if (lastReportedInterfaceKey != key) {
                lastReportedInterfaceKey = key
                callbacks?.onLog(LogLevel.INFO, "[sing-box] Интерфейс по умолчанию: $ifName (idx=$ifIndex, metered=$isExpensive)")
            }
            when (updateMethod.parameterTypes.size) {
                2 -> updateMethod.invoke(listener, ifName, ifIndex)
                4 -> updateMethod.invoke(listener, ifName, ifIndex, isExpensive, isConstrained)
            }
        }.onFailure { err ->
            callbacks?.onLog(LogLevel.WARN, "[sing-box] Ошибка updateDefaultInterface: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * Builds a real `io.nekohasekai.libbox.NetworkInterfaceIterator` populated from Android's active
     * non-TUN physical networks so sing-box `InterfaceFinder` / `auto_detect_interface` resolves interfaces cleanly.
     */
    private fun tryAttachCommandLogClient(
        loader: ClassLoader,
        directLogCount: java.util.concurrent.atomic.AtomicInteger,
        emitCoreLog: (String) -> Unit,
        callbacks: CoreEventCallbacks?
    ): Any? {
        return runCatching {
            val newClientMethod = libboxClass.methods.firstOrNull {
                it.name == "newCommandClient" && it.parameterTypes.size == 2
            } ?: return@runCatching null
            val optionsClass = Class.forName("io.nekohasekai.libbox.CommandClientOptions", true, loader)
            val handlerIface = Class.forName("io.nekohasekai.libbox.CommandClientHandler", true, loader)
            val options = optionsClass.getDeclaredConstructor().newInstance()
            val commandLogValue = runCatching {
                (libboxClass.fields.firstOrNull { it.name == "CommandLog" }?.get(null) as? Number)?.toInt()
            }.getOrNull() ?: 0
            configureCommandClientOptions(
                options = options,
                command = commandLogValue,
                statusIntervalNs = 5_000_000_000L
            )

            val handlerProxy = Proxy.newProxyInstance(loader, arrayOf(handlerIface)) { _, method, args ->
                when (method.name) {
                    "writeLog" -> {
                        val msg = extractLibboxLogLine(args?.getOrNull(0))
                        if (msg.isNotBlank()) {
                            directLogCount.incrementAndGet()
                            emitCoreLog(msg)
                        }
                        null
                    }
                    "writeLogs" -> {
                        val iter = args?.getOrNull(0)
                        if (iter != null) {
                            val hasNext = iter.javaClass.methods.firstOrNull { it.name == "hasNext" }
                            val next = iter.javaClass.methods.firstOrNull { it.name == "next" }
                            var count = 0
                            while (count < 50 && (runCatching { hasNext?.invoke(iter) as? Boolean }.getOrDefault(false) == true)) {
                                val line = runCatching { extractLibboxLogLine(next?.invoke(iter)) }.getOrDefault("")
                                if (line.isNotBlank()) {
                                    directLogCount.incrementAndGet()
                                    emitCoreLog(line)
                                }
                                count++
                            }
                        }
                        null
                    }
                    "disconnected" -> {
                        val reason = args?.getOrNull(0)?.toString()?.trim().orEmpty()
                        if (running.get() && reason.isNotBlank()) {
                            callbacks?.onLog(LogLevel.WARN, "[sing-box] CommandClient(log) отключён: $reason")
                        }
                        null
                    }
                    "clearLogs", "connected" -> null
                    else -> defaultReturnValue(method.returnType)
                }
            }

            val client = newClientMethod.invoke(null, handlerProxy, options) ?: return@runCatching null
            val connectMethod = client.javaClass.methods.firstOrNull {
                it.name == "connect" && it.parameterTypes.isEmpty()
            }
            if (connectMethod != null) {
                try {
                    connectMethod.invoke(client)
                } catch (_: Throwable) {
                    // CommandServer Unix socket may still be binding right after server.start(); retry once.
                    runCatching { Thread.sleep(60L) }
                    connectMethod.invoke(client)
                }
            }
            client
        }.onFailure { err ->
            callbacks?.onLog(
                LogLevel.WARN,
                "[sing-box] CommandClient(log) не подключён: ${err.cause?.message ?: err.message ?: err.javaClass.simpleName}"
            )
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun buildNetworkInterfaceIterator(
        loader: ClassLoader,
        cm: android.net.ConnectivityManager?,
        callbacks: CoreEventCallbacks? = null,
        interfacesLogged: AtomicBoolean? = null
    ): Any? {
        return runCatching {
            val iterIface = Class.forName("io.nekohasekai.libbox.NetworkInterfaceIterator", true, loader)
            val niClass = Class.forName("io.nekohasekai.libbox.NetworkInterface", true, loader)
            val items = mutableListOf<Any>()
            val seenNames = mutableSetOf<String>()

            if (cm != null) {
                for (net in cm.allNetworks.orEmpty()) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                    val lp = cm.getLinkProperties(net) ?: continue
                    val ifName = lp.interfaceName ?: continue
                    if (ifName.startsWith("tun", ignoreCase = true) || !seenNames.add(ifName)) continue

                    val sysNi = runCatching { java.net.NetworkInterface.getByName(ifName) }.getOrNull()
                    val ni = niClass.getDeclaredConstructor().newInstance()
                    val ifIndex = resolveInterfaceIndex(ifName, sysNi)
                    val mtu = runCatching { lp.mtu }.getOrDefault(0).takeIf { it > 0 }
                        ?: runCatching { sysNi?.mtu }.getOrNull()?.takeIf { it > 0 }
                        ?: 1500
                    val ifaceType = when {
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> 0
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                        else -> 3
                    }
                    val metered = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    val addresses = lp.linkAddresses.mapNotNull { la ->
                        val host = la.address?.hostAddress?.substringBefore('%')?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        "$host/${la.prefixLength}"
                    }
                    val dnsList = lp.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }
                    val flags = computeGoInterfaceFlags(sysNi)

                    invokeSetter(ni, "setName", ifName)
                    invokeSetter(ni, "setIndex", ifIndex)
                    invokeSetter(ni, "setMTU", mtu)
                    invokeSetter(ni, "setType", ifaceType)
                    invokeSetter(ni, "setMetered", metered)
                    invokeSetter(ni, "setFlags", flags)
                    buildStringIterator(loader, addresses)?.let { invokeSetter(ni, "setAddresses", it) }
                    buildStringIterator(loader, dnsList)?.let { invokeSetter(ni, "setDNSServer", it) }
                    items.add(ni)
                }
            }

            // Fallback to java.net.NetworkInterface enumeration if ConnectivityManager had none
            if (items.isEmpty()) {
                val sysIfaces = runCatching { java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
                for (sysNi in sysIfaces) {
                    val ifName = sysNi.name.orEmpty()
                    if (ifName.isBlank() || ifName.startsWith("tun", ignoreCase = true) || !seenNames.add(ifName)) continue
                    if (!runCatching { sysNi.isUp }.getOrDefault(false)) continue
                    val addrs = sysNi.interfaceAddresses.mapNotNull { ia ->
                        val host = ia.address?.hostAddress?.substringBefore('%')?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        "$host/${ia.networkPrefixLength}"
                    }
                    if (addrs.isEmpty()) continue
                    val ni = niClass.getDeclaredConstructor().newInstance()
                    invokeSetter(ni, "setName", ifName)
                    invokeSetter(ni, "setIndex", sysNi.index)
                    invokeSetter(ni, "setMTU", runCatching { sysNi.mtu }.getOrDefault(1500).coerceAtLeast(1280))
                    invokeSetter(ni, "setType", 3)
                    invokeSetter(ni, "setFlags", computeGoInterfaceFlags(sysNi))
                    buildStringIterator(loader, addrs)?.let { invokeSetter(ni, "setAddresses", it) }
                    items.add(ni)
                }
            }

            if (interfacesLogged?.compareAndSet(false, true) == true) {
                callbacks?.onLog(
                    LogLevel.INFO,
                    "[sing-box] getInterfaces вернул ${items.size} шт.: ${seenNames.take(5).joinToString(", ").ifBlank { "нет" }}"
                )
            }

            val iterator = items.iterator()
            Proxy.newProxyInstance(loader, arrayOf(iterIface)) { _, m, _ ->
                when (m.name) {
                    "len" -> items.size
                    "hasNext" -> iterator.hasNext()
                    "next" -> if (iterator.hasNext()) iterator.next() else null
                    else -> defaultReturnValue(m.returnType)
                }
            }
        }.onFailure { err ->
            callbacks?.onLog(LogLevel.WARN, "[sing-box] Ошибка getInterfaces: ${err.message ?: err.javaClass.simpleName}")
        }.getOrNull()
    }

    private fun buildStringIterator(loader: ClassLoader, values: List<String>): Any? {
        return runCatching {
            val strIterIface = Class.forName("io.nekohasekai.libbox.StringIterator", true, loader)
            val iterator = values.iterator()
            Proxy.newProxyInstance(loader, arrayOf(strIterIface)) { _, m, _ ->
                when (m.name) {
                    "len" -> values.size
                    "hasNext" -> iterator.hasNext()
                    "next" -> if (iterator.hasNext()) iterator.next() else ""
                    else -> defaultReturnValue(m.returnType)
                }
            }
        }.getOrNull()
    }

    /**
     * Bridges sing-box `"type": "local"` DNS queries directly to Android's active physical network
     * (`Network.getAllByName`), avoiding `/etc/resolv.conf` failures and ISP UDP-53 blocks.
     */
    private fun createLocalDnsTransportProxy(
        loader: ClassLoader,
        cm: android.net.ConnectivityManager?,
        callbacks: CoreEventCallbacks? = null,
        dnsQueryCount: java.util.concurrent.atomic.AtomicInteger? = null
    ): Any? {
        return runCatching {
            val dnsIface = Class.forName("io.nekohasekai.libbox.LocalDNSTransport", true, loader)
            val ctxClass = Class.forName("io.nekohasekai.libbox.ExchangeContext", true, loader)
            val hasLookup = dnsIface.methods.any { it.name == "lookup" && it.parameterTypes.size == 3 }
            val hasSuccess = ctxClass.methods.any {
                it.name == "success" && it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
            }
            val hasExchange = dnsIface.methods.any {
                it.name == "exchange" && it.parameterTypes.size == 2 && it.parameterTypes[1] == ByteArray::class.java
            }
            val hasRawSuccess = ctxClass.methods.any {
                it.name == "rawSuccess" && it.parameterTypes.size == 1 && it.parameterTypes[0] == ByteArray::class.java
            }
            val supportsRaw = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
                hasExchange && hasRawSuccess
            if (!hasLookup || !hasSuccess) return@runCatching null

            Proxy.newProxyInstance(loader, arrayOf(dnsIface)) { _, method, args ->
                when (method.name) {
                    "raw" -> supportsRaw
                    "exchange" -> {
                        val ctx = args?.getOrNull(0)
                        val message = args?.getOrNull(1) as? ByteArray
                        val qNum = dnsQueryCount?.incrementAndGet() ?: 0
                        if (ctx != null && message != null && message.isNotEmpty() &&
                            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                        ) {
                            exchangeRawDnsForSingBox(cm, ctx, message, callbacks, qNum)
                        } else if (ctx != null) {
                            invokeDnsError(ctx, 2) // SERVFAIL
                        }
                        null
                    }
                    "lookup" -> {
                        val ctx = args?.getOrNull(0)
                        val networkType = args?.getOrNull(1)?.toString().orEmpty().lowercase()
                        val domain = args?.getOrNull(2)?.toString().orEmpty().trim().trimEnd('.')
                        val qNum = dnsQueryCount?.incrementAndGet() ?: 0
                        if (ctx != null) {
                            if (domain.isNotBlank()) {
                                if (qNum in 1..5) {
                                    callbacks?.onLog(LogLevel.INFO, "[sing-box] LocalDNS lookup #$qNum: $domain ($networkType)")
                                }
                                resolveLocalDnsForSingBox(cm, ctx, networkType, domain, callbacks)
                            } else {
                                invokeDnsError(ctx, 1) // FORMERR
                            }
                        }
                        null
                    }
                    else -> defaultReturnValue(method.returnType)
                }
            }
        }.onFailure { err ->
            callbacks?.onLog(LogLevel.WARN, "[sing-box] Ошибка создания LocalDNSTransport: ${err.message ?: err.javaClass.simpleName}")
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.Q)
    private fun exchangeRawDnsForSingBox(
        cm: android.net.ConnectivityManager?,
        exchangeContext: Any,
        message: ByteArray,
        callbacks: CoreEventCallbacks? = null,
        queryNumber: Int = 0
    ) {
        val initialPhys = activePhysicalNetwork ?: findBestPhysicalNetwork(cm)
        val tunIsOpen = activeDetachedTunFd >= 0
        if (initialPhys == null && tunIsOpen) {
            // Never pass null to DnsResolver.rawQuery while TUN is active — null routes into tun0
            // and causes an infinite DNS resolution loop (Leadaxe/LxBox #119).
            callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS rawQuery пропущен: физическая сеть не найдена")
            invokeDnsError(exchangeContext, 2) // SERVFAIL
            return
        }
        val firstOutcome = executeRawDnsAttempt(initialPhys, message, callbacks, queryNumber)
        if (firstOutcome.succeeded) {
            deliverRawDnsOutcome(exchangeContext, firstOutcome)
            return
        }
        // Cached physical Network handle may have gone stale after Doze/network transition; refresh
        // and retry ONLY if a different, non-null physical network is discovered.
        val refreshed = findBestPhysicalNetwork(cm)
        activePhysicalNetwork = refreshed
        if (refreshed != null && refreshed != initialPhys) {
            val secondOutcome = executeRawDnsAttempt(refreshed, message, callbacks, queryNumber)
            deliverRawDnsOutcome(exchangeContext, secondOutcome)
            return
        }
        deliverRawDnsOutcome(exchangeContext, firstOutcome)
    }

    private data class RawDnsOutcome(
        val succeeded: Boolean,
        val answer: ByteArray? = null,
        val rcode: Int = 2,
        val errno: Int? = null
    )

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.Q)
    private fun executeRawDnsAttempt(
        network: android.net.Network?,
        message: ByteArray,
        callbacks: CoreEventCallbacks?,
        queryNumber: Int
    ): RawDnsOutcome {
        val signal = android.os.CancellationSignal()
        val latch = java.util.concurrent.CountDownLatch(1)
        val resultRef = java.util.concurrent.atomic.AtomicReference<RawDnsOutcome?>(null)
        val directExecutor = java.util.concurrent.Executor { it.run() }

        val rawCallback = object : android.net.DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) {
                if (queryNumber in 1..5) {
                    callbacks?.onLog(LogLevel.INFO, "[sing-box] LocalDNS rawQuery #$queryNumber → rcode=$rcode, bytes=${answer.size}")
                }
                resultRef.compareAndSet(null, RawDnsOutcome(succeeded = true, answer = answer, rcode = rcode))
                latch.countDown()
            }

            override fun onError(error: android.net.DnsResolver.DnsException) {
                val cause = error.cause
                val errno = (cause as? android.system.ErrnoException)?.errno
                resultRef.compareAndSet(null, RawDnsOutcome(succeeded = false, rcode = 2, errno = errno))
                callbacks?.onLog(
                    LogLevel.WARN,
                    "[sing-box] LocalDNS rawQuery ошибка: ${error.message ?: error.javaClass.simpleName}"
                )
                latch.countDown()
            }
        }

        return try {
            android.net.DnsResolver.getInstance().rawQuery(
                network,
                message,
                android.net.DnsResolver.FLAG_EMPTY,
                directExecutor,
                signal,
                rawCallback
            )
            if (!latch.await(4L, java.util.concurrent.TimeUnit.SECONDS)) {
                runCatching { signal.cancel() }
                callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS rawQuery таймаут (4с)")
                resultRef.get() ?: RawDnsOutcome(succeeded = false, rcode = 2)
            } else {
                resultRef.get() ?: RawDnsOutcome(succeeded = false, rcode = 2)
            }
        } catch (err: Throwable) {
            callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS rawQuery сбой: ${err.message ?: err.javaClass.simpleName}")
            RawDnsOutcome(succeeded = false, rcode = 2)
        }
    }

    private fun deliverRawDnsOutcome(exchangeContext: Any, outcome: RawDnsOutcome) {
        if (outcome.succeeded && outcome.answer != null) {
            if (outcome.rcode == 0) {
                runCatching {
                    exchangeContext.javaClass.methods.firstOrNull {
                        it.name == "rawSuccess" && it.parameterTypes.size == 1 && it.parameterTypes[0] == ByteArray::class.java
                    }?.invoke(exchangeContext, outcome.answer)
                }.onFailure {
                    invokeDnsError(exchangeContext, 2)
                }
            } else {
                invokeDnsError(exchangeContext, outcome.rcode)
            }
        } else if (outcome.errno != null) {
            invokeDnsErrno(exchangeContext, outcome.errno)
        } else {
            invokeDnsError(exchangeContext, outcome.rcode)
        }
    }

    private fun resolveLocalDnsForSingBox(
        cm: android.net.ConnectivityManager?,
        exchangeContext: Any,
        networkType: String,
        domain: String,
        callbacks: CoreEventCallbacks? = null
    ) {
        try {
            val phys = activePhysicalNetwork ?: findBestPhysicalNetwork(cm)
            val tunIsOpen = activeDetachedTunFd >= 0
            if (phys == null && tunIsOpen) {
                callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS lookup пропущен для $domain: физическая сеть не найдена")
                invokeDnsError(exchangeContext, 2) // SERVFAIL
                return
            }
            val addrs = runCatching {
                if (phys != null) phys.getAllByName(domain) else java.net.InetAddress.getAllByName(domain)
            }.getOrElse { firstErr ->
                val refreshed = findBestPhysicalNetwork(cm)
                activePhysicalNetwork = refreshed
                when {
                    refreshed != null && refreshed != phys -> refreshed.getAllByName(domain)
                    !tunIsOpen -> java.net.InetAddress.getAllByName(domain)
                    else -> throw firstErr
                }
            }
            val filtered = filterLocalDnsAddresses(addrs.toList(), networkType)

            if (filtered.isNotEmpty()) {
                invokeDnsSuccess(exchangeContext, filtered.joinToString("\n"))
            } else if (addrs.isNotEmpty()) {
                // Domain exists, just has no records for the requested address family (DNS NODATA / NOERROR)
                if (isIpv4DnsNetwork(networkType)) {
                    val v4Count = addrs.count { it is java.net.Inet4Address }
                    val v6Count = addrs.count { it is java.net.Inet6Address }
                    callbacks?.onLog(
                        LogLevel.WARN,
                        "[sing-box] LocalDNS нет IPv4 для $domain ($networkType, v4=$v4Count, v6=$v6Count) — возвращён NOERROR/NODATA"
                    )
                }
                invokeDnsSuccess(exchangeContext, "")
            } else {
                callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS пустой ответ для $domain ($networkType)")
                invokeDnsError(exchangeContext, 3) // NXDOMAIN
            }
        } catch (_: java.net.UnknownHostException) {
            callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS не разрешил $domain ($networkType)")
            invokeDnsError(exchangeContext, 3)
        } catch (err: Throwable) {
            callbacks?.onLog(LogLevel.WARN, "[sing-box] LocalDNS ошибка для $domain: ${err.message ?: err.javaClass.simpleName}")
            invokeDnsError(exchangeContext, 2) // SERVFAIL
        }
    }

    private fun invokeDnsSuccess(exchangeContext: Any, resultStr: String) {
        runCatching {
            exchangeContext.javaClass.methods.firstOrNull {
                it.name == "success" && it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
            }?.invoke(exchangeContext, resultStr)
        }
    }

    private fun invokeDnsErrno(exchangeContext: Any, errno: Int) {
        runCatching {
            val errMethod = exchangeContext.javaClass.methods.firstOrNull {
                it.name == "errnoCode" && it.parameterTypes.size == 1
            } ?: exchangeContext.javaClass.methods.firstOrNull {
                it.name == "errorCode" && it.parameterTypes.size == 1
            }
            errMethod?.invoke(exchangeContext, errno)
        }
    }

    private fun invokeDnsError(exchangeContext: Any, rcode: Int) {
        runCatching {
            val errMethod = exchangeContext.javaClass.methods.firstOrNull {
                it.name == "errorCode" && it.parameterTypes.size == 1
            } ?: exchangeContext.javaClass.methods.firstOrNull {
                it.name == "errnoCode" && it.parameterTypes.size == 1
            }
            errMethod?.invoke(exchangeContext, rcode)
        }
    }

    private fun resolveInterfaceIndex(
        ifName: String,
        sysNi: java.net.NetworkInterface? = null
    ): Int {
        val osIdx = runCatching { android.system.Os.if_nametoindex(ifName) }.getOrDefault(0)
        if (osIdx > 0) return osIdx
        val sysIdx = runCatching { sysNi?.index ?: java.net.NetworkInterface.getByName(ifName)?.index }.getOrNull() ?: 0
        return sysIdx.coerceAtLeast(0)
    }

    private fun computeGoInterfaceFlags(sysNi: java.net.NetworkInterface?): Int {
        if (sysNi == null) return 1 or 2 or 32 // FlagUp | FlagBroadcast | FlagRunning
        var flags = 0
        if (runCatching { sysNi.isUp }.getOrDefault(true)) flags = flags or 1 or 32
        val isP2p = runCatching { sysNi.isPointToPoint }.getOrDefault(false)
        val isLoopback = runCatching { sysNi.isLoopback }.getOrDefault(false)
        if (!isP2p && !isLoopback) flags = flags or 2 // FlagBroadcast
        if (isLoopback) flags = flags or 4
        if (isP2p) flags = flags or 8
        if (runCatching { sysNi.supportsMulticast() }.getOrDefault(true)) flags = flags or 16
        return flags
    }

    private fun invokeSetter(target: Any, methodName: String, value: Any) {
        runCatching {
            target.javaClass.methods.firstOrNull { m ->
                m.name == methodName && m.parameterTypes.size == 1
            }?.invoke(target, value)
        }
    }

    private fun classifySingBoxLogLevel(message: String): LogLevel {
        val upper = message.uppercase()
        return when {
            upper.contains(" FATAL ") || upper.contains(" ERROR ") || upper.startsWith("FATAL") ||
                upper.startsWith("ERROR") -> LogLevel.ERROR
            upper.contains(" WARN ") || upper.startsWith("WARN") -> LogLevel.WARN
            upper.contains(" DEBUG ") || upper.contains(" INFO ") -> LogLevel.INFO
            upper.contains("EOF") || upper.contains("CONNECTION RESET") ||
                upper.contains("FAILED") || upper.contains("REFUSED") ||
                upper.contains("TIMEOUT") -> LogLevel.ERROR
            else -> LogLevel.INFO
        }
    }

    private fun summarizeSingBoxOutbound(configJson: String): String {
        return runCatching {
            val root = org.json.JSONObject(configJson)
            val out = root.optJSONArray("endpoints")?.optJSONObject(0)
                ?: root.optJSONArray("outbounds")?.optJSONObject(0)
                ?: return@runCatching "sing-box конфиг сформирован"
            val type = out.optString("type")
            val server = out.optString("server")
            val port = out.optInt("server_port")
            val transport = out.optJSONObject("transport")
            val tls = out.optJSONObject("tls")
            val dnsServersArr = root.optJSONObject("dns")?.optJSONArray("servers")
            val proxyDns = dnsServersArr?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optString("tag") == "dns-0" }
            }
            val directDns = dnsServersArr?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optString("tag") == "dns-direct" }
            }
            val parts = mutableListOf<String>()
            parts.add("$type://$server:$port")
            if (type == "masque-client") {
                val ver = out.optInt("version", 3)
                val noFallback = out.optBoolean("disable_version_fallback", false)
                val path = out.optString("path")
                parts.add("http=v$ver${if (noFallback) "" else "(auto)"}")
                if (path.isNotBlank()) parts.add("path=$path")
            }
            if (type in setOf("vless", "vmess", "tuic")) {
                val hasUuid = out.optString("uuid").isNotBlank()
                parts.add(if (hasUuid) "uuid=ok" else "uuid=MISSING")
            }
            val enc = out.optString("encryption").trim()
            if (enc.isNotBlank()) {
                parts.add("enc=${enc.split(".").take(3).joinToString(".")}")
            }
            if (transport != null) {
                val tType = transport.optString("type")
                val path = transport.optString("path")
                val svc = transport.optString("service_name")
                val ed = transport.optInt("max_early_data", 0)
                val tHost = transport.optJSONObject("headers")?.optString("Host").orEmpty()
                    .ifBlank { transport.optString("host").takeUnless { it.startsWith("[") }.orEmpty() }
                val detail = buildList {
                    if (path.isNotBlank()) add("path=$path")
                    if (svc.isNotBlank()) add("svc=$svc")
                    if (tHost.isNotBlank()) add("host=$tHost")
                    if (ed > 0) add("ed=$ed")
                }.joinToString(",")
                parts.add(if (detail.isNotBlank()) "transport=$tType($detail)" else "transport=$tType")
            }
            val pkt = out.optString("packet_encoding")
            val flow = out.optString("flow")
            if (flow.isNotBlank()) parts.add("flow=$flow")
            if (pkt.isNotBlank()) parts.add("pkt=$pkt")
            val muxObj = out.optJSONObject("multiplex")
            if (muxObj != null && muxObj.optBoolean("enabled", false)) {
                parts.add("mux=${muxObj.optString("protocol").ifBlank { "on" }}")
            }
            if (tls != null && tls.optBoolean("enabled", false)) {
                val sni = tls.optString("server_name")
                val insecure = tls.optBoolean("insecure", false)
                val fp = tls.optJSONObject("utls")?.optString("fingerprint").orEmpty()
                val isReality = tls.optJSONObject("reality")?.optBoolean("enabled", false) == true
                val alpnArr = tls.optJSONArray("alpn")
                val alpnStr = if (alpnArr != null && alpnArr.length() > 0) {
                    (0 until alpnArr.length()).joinToString(",") { alpnArr.optString(it) }
                } else ""
                val secLabel = if (isReality) "reality" else "tls"
                val tlsDetails = buildList {
                    add("sni=$sni")
                    if (alpnStr.isNotBlank()) add("alpn=$alpnStr")
                    if (fp.isNotBlank()) add("fp=$fp")
                    if (insecure) add("insecure=true")
                }.joinToString(",")
                parts.add("$secLabel($tlsDetails)")
            }
            if (proxyDns != null) {
                val dnsType = proxyDns.optString("type").ifBlank { "legacy" }
                val dnsSrv = proxyDns.optString("server").ifBlank { proxyDns.optString("address") }
                parts.add("dns-proxy=$dnsType${if (dnsSrv.isNotBlank()) "($dnsSrv)" else ""}")
            }
            if (directDns != null) {
                val dnsType = directDns.optString("type").ifBlank { "legacy" }
                val dnsSrv = directDns.optString("server").ifBlank { directDns.optString("address") }
                parts.add("dns-direct=$dnsType${if (dnsSrv.isNotBlank()) "($dnsSrv)" else ""}")
            }
            "sing-box профиль: ${parts.joinToString(" · ")}"
        }.getOrDefault("sing-box конфиг сформирован")
    }

    private fun readUidRxBytes(uid: Int): Long = runCatching {
        android.net.TrafficStats.getUidRxBytes(uid)
    }.getOrDefault(-1L)

    private fun readUidTxBytes(uid: Int): Long = runCatching {
        android.net.TrafficStats.getUidTxBytes(uid)
    }.getOrDefault(-1L)

    private fun resolveConnectionOwner(
        loader: ClassLoader,
        cm: android.net.ConnectivityManager?,
        returnType: Class<*>,
        args: Array<out Any?>?,
        cache: java.util.concurrent.atomic.AtomicReference<ConnectionOwnerReflection?>
    ): Any? {
        val (ipProto, srcAddr, srcPort, dstAddr, dstPort) = extractConnectionOwnerArgs(args)
        val uid = lookupConnectionOwnerUid(cm, ipProto, srcAddr, srcPort, dstAddr, dstPort)
        val packageName = if (uid >= 0) {
            runCatching { appContext.packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty() }.getOrDefault("")
        } else {
            ""
        }
        return buildConnectionOwnerReturnValue(
            loader = loader,
            returnType = returnType,
            uid = uid,
            packageName = packageName,
            cache = cache
        )
    }

    private fun lookupConnectionOwnerUid(
        cm: android.net.ConnectivityManager?,
        ipProto: Int,
        srcAddr: String,
        srcPort: Int,
        dstAddr: String,
        dstPort: Int
    ): Int {
        if (cm == null) return android.os.Process.INVALID_UID
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            return android.os.Process.INVALID_UID
        }
        if (ipProto != android.system.OsConstants.IPPROTO_TCP && ipProto != android.system.OsConstants.IPPROTO_UDP) {
            return android.os.Process.INVALID_UID
        }
        if (srcPort !in 0..65535 || dstPort !in 0..65535) return android.os.Process.INVALID_UID
        val srcInet = parseNumericAddressOrNull(srcAddr) ?: return android.os.Process.INVALID_UID
        val dstInet = parseNumericAddressOrNull(dstAddr) ?: return android.os.Process.INVALID_UID
        return runCatching {
            cm.getConnectionOwnerUid(
                ipProto,
                java.net.InetSocketAddress(srcInet, srcPort),
                java.net.InetSocketAddress(dstInet, dstPort)
            )
        }.getOrDefault(android.os.Process.INVALID_UID)
    }

    private fun parseNumericAddressOrNull(raw: String): java.net.InetAddress? {
        val cleaned = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (cleaned.isEmpty()) return null
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                android.net.InetAddresses.parseNumericAddress(cleaned)
            } else {
                val isLiteral = cleaned.matches(IPV4_LITERAL_REGEX) || cleaned.contains(':')
                if (!isLiteral) return@runCatching null
                java.net.InetAddress.getByName(cleaned)
            }
        }.getOrNull()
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

    data class ConnectionOwnerArgs(
        val ipProto: Int,
        val srcAddr: String,
        val srcPort: Int,
        val dstAddr: String,
        val dstPort: Int
    )

    class ConnectionOwnerReflection(
        val ownerClass: Class<*>,
        private val constructor: java.lang.reflect.Constructor<*>,
        private val setUserId: java.lang.reflect.Method?,
        private val setUserName: java.lang.reflect.Method?,
        private val setAndroidPackageName: java.lang.reflect.Method?,
        private val setProcessPath: java.lang.reflect.Method?
    ) {
        fun newInstance(uid: Int, packageName: String): Any {
            val instance = constructor.newInstance()
            runCatching { setUserId?.invoke(instance, uid) }
            runCatching { setUserName?.invoke(instance, "") }
            runCatching { setAndroidPackageName?.invoke(instance, packageName) }
            runCatching { setProcessPath?.invoke(instance, "") }
            return instance
        }
    }

    companion object {
        const val AAR_FILE_NAME = "libbox.aar"
        const val REPO_URL = "https://github.com/Leadaxe/sing-box-lx"
        private const val MAX_SINGBOX_FILE_LOG_LINES_PER_FLUSH = 25
        private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        fun shouldSwitchPrimaryNetwork(
            currentAlive: Boolean,
            currentTransportTier: Int,
            candidateTransportTier: Int,
            candidateValidated: Boolean
        ): Boolean {
            if (!currentAlive) return true
            return candidateTransportTier > currentTransportTier && candidateValidated
        }

        fun isIpv4DnsNetwork(networkType: String): Boolean {
            val norm = networkType.trim().lowercase()
            return norm == "ip4" || norm == "ipv4" || norm == "a" || norm == "tcp4" || norm == "udp4"
        }

        fun isIpv6DnsNetwork(networkType: String): Boolean {
            val norm = networkType.trim().lowercase()
            return norm == "ip6" || norm == "ipv6" || norm == "aaaa" || norm == "tcp6" || norm == "udp6"
        }

        fun filterLocalDnsAddresses(
            addrs: List<java.net.InetAddress>,
            networkType: String
        ): List<String> {
            val wantsV4 = isIpv4DnsNetwork(networkType)
            val wantsV6 = isIpv6DnsNetwork(networkType)
            return addrs.mapNotNull { addr ->
                when {
                    wantsV4 -> if (addr is java.net.Inet4Address) addr.hostAddress else null
                    wantsV6 -> if (addr is java.net.Inet6Address) addr.hostAddress?.substringBefore('%') else null
                    else -> addr.hostAddress?.substringBefore('%')
                }
            }.distinct()
        }

        /**
         * Configures a `libbox.CommandClientOptions` instance across both modern sing-box 1.13–1.15+
         * (`addCommand(int)`) and legacy sing-box 1.12 (`setCommand(int)`).
         */
        fun configureCommandClientOptions(
            options: Any,
            command: Int,
            statusIntervalNs: Long
        ): Boolean {
            val cls = options.javaClass
            val cmdMethod = cls.methods.firstOrNull {
                it.name.equals("addCommand", ignoreCase = true) && it.parameterTypes.size == 1
            } ?: cls.methods.firstOrNull {
                it.name.equals("setCommand", ignoreCase = true) && it.parameterTypes.size == 1
            }
            val subscribed = cmdMethod != null && runCatching {
                val paramType = cmdMethod.parameterTypes[0]
                val coercedCmd: Any = when (paramType) {
                    Long::class.javaPrimitiveType, Long::class.javaObjectType -> command.toLong()
                    else -> command
                }
                cmdMethod.invoke(options, coercedCmd)
                true
            }.getOrDefault(false)
            runCatching {
                cls.methods.firstOrNull {
                    it.name.equals("setStatusInterval", ignoreCase = true) && it.parameterTypes.size == 1
                }?.let { m ->
                    val paramType = m.parameterTypes[0]
                    val coercedInterval: Any = when (paramType) {
                        Int::class.javaPrimitiveType, Int::class.javaObjectType -> statusIntervalNs.toInt()
                        else -> statusIntervalNs
                    }
                    m.invoke(options, coercedInterval)
                }
            }
            return subscribed
        }

        /**
         * Extracts human-readable log text from either a raw `String` (sing-box 1.12) or a
         * `io.nekohasekai.libbox.LogEntry` (`getMessage()` + optional `getLevel()`, sing-box 1.13–1.15+).
         */
        fun extractLibboxLogLine(entry: Any?): String {
            if (entry == null) return ""
            if (entry is String) return entry.trim()
            val cls = entry.javaClass
            val msg = runCatching {
                val getter = cls.methods.firstOrNull {
                    (it.name == "getMessage" || it.name == "message") && it.parameterTypes.isEmpty()
                }
                getter?.invoke(entry)?.toString()?.trim().orEmpty()
            }.getOrDefault("")
            if (msg.isNotBlank()) {
                val level = runCatching {
                    val lvlGetter = cls.methods.firstOrNull {
                        (it.name == "getLevel" || it.name == "level") && it.parameterTypes.isEmpty()
                    }
                    (lvlGetter?.invoke(entry) as? Number)?.toInt()
                }.getOrNull()
                val upper = msg.uppercase()
                val hasTag = upper.contains("FATAL") || upper.contains("ERROR") ||
                    upper.contains("WARN") || upper.contains("INFO") || upper.contains("DEBUG")
                return if (!hasTag && level != null) {
                    when (level) {
                        0, 1 -> "FATAL $msg"
                        2 -> "ERROR $msg"
                        3 -> "WARN $msg"
                        else -> msg
                    }
                } else {
                    msg
                }
            }
            return entry.toString().trim()
        }

        /**
         * Derives the TUN peer IPv4 DNS address matching sing-box's `tun` inbound convention
         * (e.g. `172.19.0.1/30` → `172.19.0.2`), used as fallback if `TunOptions.getDNSServerAddress()`
         * is absent on an older libbox build.
         */
        fun deriveTunPeerIpv4(ipv4Cidr: String): String? {
            val ip = ipv4Cidr.trim().substringBefore('/').trim()
            val parts = ip.split('.')
            if (parts.size != 4) return null
            val octets = parts.map { it.toIntOrNull() ?: return null }
            if (octets.any { it !in 0..255 }) return null
            val peerLast = when {
                octets[3] < 254 -> octets[3] + 1
                octets[3] > 1 -> octets[3] - 1
                else -> return null
            }
            return "${octets[0]}.${octets[1]}.${octets[2]}.$peerLast"
        }

        /**
         * Extracts all route/address CIDRs from a `libbox.TunOptions` iterator getter
         * (e.g., `getInet4Address`, `getInet4RouteAddress`, `getInet4RouteRange`,
         * `getInet4RouteExcludeAddress`).
         */
        fun extractCidrsFromTunOptions(opts: Any?, getterName: String): List<String> {
            if (opts == null) return emptyList()
            return runCatching {
                val iter = opts.javaClass.methods.firstOrNull {
                    it.name.equals(getterName, ignoreCase = true) && it.parameterTypes.isEmpty()
                }?.invoke(opts) ?: return@runCatching emptyList()
                val hasNextMethod = iter.javaClass.methods.firstOrNull {
                    it.name == "hasNext" && it.parameterTypes.isEmpty()
                } ?: return@runCatching emptyList()
                val nextMethod = iter.javaClass.methods.firstOrNull {
                    it.name == "next" && it.parameterTypes.isEmpty()
                } ?: return@runCatching emptyList()
                val result = mutableListOf<String>()
                var guard = 0
                while (guard < 512 && (hasNextMethod.invoke(iter) as? Boolean) == true) {
                    guard++
                    val prefixObj = nextMethod.invoke(iter) ?: continue
                    val cidr = extractCidrFromRoutePrefix(prefixObj)
                    if (!cidr.isNullOrBlank()) result.add(cidr)
                }
                result
            }.getOrDefault(emptyList())
        }

        private fun extractCidrFromRoutePrefix(prefixObj: Any): String? {
            if (prefixObj is String) return prefixObj.trim().takeIf { it.contains('/') }
            val methods = prefixObj.javaClass.methods
            val asString = runCatching {
                methods.firstOrNull { it.name == "string" && it.parameterTypes.isEmpty() }
                    ?.invoke(prefixObj)?.toString()?.trim()
            }.getOrNull()
            if (!asString.isNullOrBlank() && asString.contains('/')) return asString
            val addr = runCatching {
                methods.firstOrNull {
                    (it.name == "address" || it.name == "getAddress") && it.parameterTypes.isEmpty()
                }?.invoke(prefixObj)?.toString()?.trim().orEmpty()
            }.getOrDefault("")
            val prefix = runCatching {
                (methods.firstOrNull {
                    (it.name == "prefix" || it.name == "getPrefix") && it.parameterTypes.isEmpty()
                }?.invoke(prefixObj) as? Number)?.toInt()
            }.getOrNull()
            if (addr.isNotBlank() && prefix != null) return "$addr/$prefix"
            val fallbackStr = prefixObj.toString().trim()
            return fallbackStr.takeIf { it.contains('/') && !it.contains('@') }
        }

        /**
         * Extracts DNS server IP(s) from `libbox.TunOptions.getDNSServerAddress()`.
         * Supports both `libbox.StringBox` (`getValue()` / `value()`) and `libbox.StringIterator`
         * (`hasNext()` / `next()`), as well as raw `String`.
         */
        fun extractDnsServersFromTunOptions(opts: Any?): List<String> {
            if (opts == null) return emptyList()
            return runCatching {
                val raw = opts.javaClass.methods.firstOrNull {
                    it.name.equals("getDNSServerAddress", ignoreCase = true) && it.parameterTypes.isEmpty()
                }?.invoke(opts) ?: return@runCatching emptyList()
                val out = mutableListOf<String>()
                when (raw) {
                    is String -> out.addAll(CoreConfigGenerators.parseDnsList(raw, allowIpv6 = true))
                    else -> {
                        val methods = raw.javaClass.methods
                        val getValue = methods.firstOrNull {
                            (it.name == "getValue" || it.name == "value") && it.parameterTypes.isEmpty()
                        }
                        val hasNext = methods.firstOrNull { it.name == "hasNext" && it.parameterTypes.isEmpty() }
                        val next = methods.firstOrNull { it.name == "next" && it.parameterTypes.isEmpty() }
                        when {
                            getValue != null -> {
                                val v = getValue.invoke(raw)?.toString()?.trim().orEmpty()
                                if (v.isNotBlank()) out.addAll(CoreConfigGenerators.parseDnsList(v, allowIpv6 = true))
                            }
                            hasNext != null && next != null -> {
                                var guard = 0
                                while (guard < 32 && (hasNext.invoke(raw) as? Boolean) == true) {
                                    guard++
                                    val item = next.invoke(raw)?.toString()?.trim().orEmpty()
                                    if (item.isNotBlank()) out.addAll(CoreConfigGenerators.parseDnsList(item, allowIpv6 = true))
                                }
                            }
                        }
                    }
                }
                out.distinct()
            }.getOrDefault(emptyList())
        }

        fun extractConnectionOwnerArgs(args: Array<out Any?>?): ConnectionOwnerArgs {
            if (args == null || args.isEmpty()) {
                return ConnectionOwnerArgs(0, "", 0, "", 0)
            }
            if (args.size >= 5) {
                return ConnectionOwnerArgs(
                    ipProto = (args[0] as? Number)?.toInt() ?: 0,
                    srcAddr = args[1]?.toString().orEmpty(),
                    srcPort = (args[2] as? Number)?.toInt() ?: 0,
                    dstAddr = args[3]?.toString().orEmpty(),
                    dstPort = (args[4] as? Number)?.toInt() ?: 0
                )
            }
            val req = args[0] ?: return ConnectionOwnerArgs(0, "", 0, "", 0)
            val methods = req.javaClass.methods
            fun readInt(name: String): Int = runCatching {
                (methods.firstOrNull { it.name.equals(name, ignoreCase = true) && it.parameterTypes.isEmpty() }
                    ?.invoke(req) as? Number)?.toInt() ?: 0
            }.getOrDefault(0)
            fun readStr(name: String): String = runCatching {
                methods.firstOrNull { it.name.equals(name, ignoreCase = true) && it.parameterTypes.isEmpty() }
                    ?.invoke(req)?.toString().orEmpty()
            }.getOrDefault("")
            return ConnectionOwnerArgs(
                ipProto = readInt("getIpProtocol"),
                srcAddr = readStr("getSourceAddress"),
                srcPort = readInt("getSourcePort"),
                dstAddr = readStr("getDestinationAddress"),
                dstPort = readInt("getDestinationPort")
            )
        }

        fun buildConnectionOwnerReturnValue(
            loader: ClassLoader,
            returnType: Class<*>,
            uid: Int,
            packageName: String,
            cache: java.util.concurrent.atomic.AtomicReference<ConnectionOwnerReflection?>? = null
        ): Any? {
            if (returnType == Int::class.javaPrimitiveType || returnType == Int::class.javaObjectType) {
                return uid
            }
            if (returnType == Void.TYPE) return null

            val targetClass = when {
                returnType.name.contains("ConnectionOwner") -> returnType
                else -> runCatching {
                    Class.forName("io.nekohasekai.libbox.ConnectionOwner", true, loader)
                }.getOrNull() ?: return null
            }
            val existing = cache?.get()
            val reflection = if (existing != null && existing.ownerClass == targetClass) {
                existing
            } else {
                val created = runCatching {
                    val ctor = targetClass.getDeclaredConstructor().apply { isAccessible = true }
                    val methods = targetClass.methods
                    fun findIntSetter(name: String) = methods.firstOrNull {
                        it.name.equals(name, ignoreCase = true) &&
                            it.parameterTypes.size == 1 &&
                            (it.parameterTypes[0] == Int::class.javaPrimitiveType || it.parameterTypes[0] == Int::class.javaObjectType)
                    }
                    fun findStrSetter(name: String) = methods.firstOrNull {
                        it.name.equals(name, ignoreCase = true) &&
                            it.parameterTypes.size == 1 &&
                            it.parameterTypes[0] == String::class.java
                    }
                    ConnectionOwnerReflection(
                        ownerClass = targetClass,
                        constructor = ctor,
                        setUserId = findIntSetter("setUserId"),
                        setUserName = findStrSetter("setUserName"),
                        setAndroidPackageName = findStrSetter("setAndroidPackageName"),
                        setProcessPath = findStrSetter("setProcessPath")
                    )
                }.getOrNull() ?: return null
                cache?.set(created)
                created
            }

            return runCatching {
                reflection.newInstance(uid, packageName)
            }.getOrNull()
        }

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
    private val activeSessionSeq = AtomicLong(0L)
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

        val mySessionId = activeSessionSeq.incrementAndGet()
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
                }?.apply { isAccessible = true }?.invoke(null)?.toString()?.trim()
            }.getOrNull()
            if (!coreVersion.isNullOrBlank()) {
                CoreBinaryVersionDetector.saveRuntimeVersion(appContext, CoreBinaryVersionDetector.CORE_AMNEZIA, coreVersion)
            }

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
            var awgStallSinceElapsedMs = 0L
            var awgStallTxAccum = 0L
            var awgReprotectedForStall = false

            val awgPm = appContext.getSystemService(android.os.PowerManager::class.java)
            while (running.get() && coroutineContext.isActive) {
                val interactive = runCatching { awgPm?.isInteractive != false }.getOrDefault(true)
                val sleepSec = if (interactive || !handshakeLogged) 1 else 8
                delay(sleepSec * 1_000L)
                elapsedSec += sleepSec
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

                // Wall-clock background stall recovery for AmneziaWG (immune to Doze delay stretching)
                val rxDelta = (curRx - lastRx).coerceAtLeast(0L)
                val txDelta = (curTx - lastTx).coerceAtLeast(0L)
                if (config.settings.backgroundWatchdog && handshakeLogged) {
                    val nowEpochSec = System.currentTimeMillis() / 1000L
                    val nowElapsed = android.os.SystemClock.elapsedRealtime()
                    val handshakeAgeSec = if (lastHandshakeSec > 0L) (nowEpochSec - lastHandshakeSec) else 0L
                    if (rxDelta > 0L) {
                        awgStallSinceElapsedMs = 0L
                        awgStallTxAccum = 0L
                        awgReprotectedForStall = false
                    } else if (txDelta > 0L) {
                        if (awgStallSinceElapsedMs == 0L) {
                            awgStallSinceElapsedMs = nowElapsed
                        }
                        awgStallTxAccum += txDelta
                        val stallElapsedMs = nowElapsed - awgStallSinceElapsedMs
                        val rekeyExpired = handshakeAgeSec > 135L && stallElapsedMs >= 12_000L
                        val silentNatDrop = awgStallTxAccum >= 2_048L && stallElapsedMs >= 20_000L
                        if (!awgReprotectedForStall && (rekeyExpired || silentNatDrop)) {
                            awgReprotectedForStall = true
                            callbacks.onLog(
                                LogLevel.WARN,
                                "AmneziaWG: нет ответа RX (${stallElapsedMs / 1000L}с, рукопожатие ${handshakeAgeSec}с назад) — обновление защиты UDP-сокетов…"
                            )
                            protectActiveSockets(initializedClass, handle, protector)
                        } else if (awgReprotectedForStall && stallElapsedMs >= 35_000L) {
                            callbacks.onLog(
                                LogLevel.WARN,
                                "AmneziaWG: туннель не отвечает после простоя — перезапуск соединения…"
                            )
                            break
                        }
                    }
                }

                callbacks.onStatsUpdated(
                    TunnelTrafficStats(
                        rxBytes = curRx,
                        txBytes = curTx,
                        rxBytesPerSec = rxDelta,
                        txBytesPerSec = txDelta,
                        connectedSinceMs = connectedAt,
                        activeTransport = profile.vpnProtocol.shortBadge,
                        assignedIp = profile.clientIpv4
                    )
                )
                lastRx = curRx
                lastTx = curTx
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val rootCause = unwrapInvocationError(t)
            callbacks.onError("Ошибка ядра ${engineInfo.engineName}: ${rootCause.message ?: rootCause.javaClass.simpleName}")
        } finally {
            withContext(NonCancellable) {
                if (activeSessionSeq.get() == mySessionId) {
                    stopTunnel()
                }
                if (!fdDetached) {
                    runCatching { tunPfd.close() }
                }
            }
        }
    }

    override suspend fun onNetworkChanged(hasNetwork: Boolean, hardReset: Boolean) {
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
