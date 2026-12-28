package com.example.core

import android.os.Build
import android.util.Base64
import com.example.data.model.CoreEngineInfo
import com.example.data.model.LogLevel
import com.example.data.model.TunnelTrafficStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * RFC 9484 CONNECT-IP MASQUE engine over HTTP/2 Extended CONNECT (RFC 8441, ALPN "h2")
 * with HTTP/1.1 Upgrade fallback.
 */
class NativeMasqueCoreEngine : MasqueCoreEngine {

    override val engineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "Built-in MASQUE RFC 9484 Engine",
        version = "2.2.0-h2",
        protocolSpec = "RFC 9484 CONNECT-IP · HTTP/2 Coalesced Writer + HTTP/1.1 Upgrade + Capsule RFC 9297",
        isExternalGomobileAar = false,
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
        capabilities = listOf(
            "HTTP/2 Extended CONNECT-IP",
            "HTTP/2 Coalesced Async Writer",
            "HTTP/1.1 Upgrade Fallback",
            "IPv4/IPv6 ADDRESS_ASSIGN",
            "PING & Write-Stall Watchdog",
            "mTLS",
            "RFC 9484"
        )
    )

    private val running = AtomicBoolean(false)

    @Volatile
    private var activeSslSocket: SSLSocket? = null

    @Volatile
    private var activeHttp2: Http2MasqueTransport? = null

    @Volatile
    private var activeTunnelJob: Job? = null

    private val rxBytes = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val rxPackets = AtomicLong(0L)
    private val txPackets = AtomicLong(0L)

    override suspend fun startTunnel(
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks
    ) = withContext(Dispatchers.IO) {
        running.set(true)
        rxBytes.set(0L)
        txBytes.set(0L)
        rxPackets.set(0L)
        txPackets.set(0L)

        val profile = config.profile
        val targetHost = profile.serverHost
        val targetPort = profile.serverPort
        val sniHost = profile.sni.ifBlank { targetHost }
        val connectPath = profile.connectIpPath.ifBlank { "/.well-known/masque/ip/*/*/" }
        val authority = if (targetPort == 443) sniHost else "$sniHost:$targetPort"

        callbacks.onLog(LogLevel.INFO, "Разрешение DNS $targetHost:$targetPort (SNI: $sniHost)…")

        val resolvedCandidates = runCatching {
            InetAddress.getAllByName(targetHost).sortedBy { if (it is Inet4Address) 0 else 1 }
        }.getOrElse { err ->
            running.set(false)
            callbacks.onError("Не удалось разрешить DNS для $targetHost: ${err.message}")
            return@withContext
        }
        if (resolvedCandidates.isEmpty()) {
            running.set(false)
            callbacks.onError("DNS не вернул адресов для $targetHost")
            return@withContext
        }

        val sslContext = runCatching { buildSslContext(profile) }.getOrElse { err ->
            running.set(false)
            callbacks.onError("Ошибка TLS конфигурации: ${err.message}")
            return@withContext
        }

        val sslSocket = try {
            connectTlsSocket(
                candidates = resolvedCandidates,
                port = targetPort,
                sniHost = sniHost,
                profile = profile,
                sslContext = sslContext,
                protector = protector,
                callbacks = callbacks
            )
        } catch (e: Exception) {
            running.set(false)
            callbacks.onError("Ошибка TLS-рукопожатия с $targetHost:$targetPort: ${e.message}")
            return@withContext
        }
        activeSslSocket = sslSocket

        val negotiatedAlpn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { sslSocket.applicationProtocol }.getOrNull().orEmpty()
        } else {
            ""
        }
        callbacks.onLog(
            LogLevel.INFO,
            "TLS установлен (${sslSocket.session.protocol} · ${sslSocket.session.cipherSuite} · ALPN: ${negotiatedAlpn.ifBlank { "none" }})"
        )

        val authHeaderValue = buildAuthHeaderValue(profile)

        if (negotiatedAlpn.equals("h2", ignoreCase = true)) {
            val shouldFallbackToHttp11 = runHttp2ConnectIpSession(
                sslSocket = sslSocket,
                authority = authority,
                connectPath = connectPath,
                authHeaderValue = authHeaderValue,
                tunFactory = tunFactory,
                config = config,
                callbacks = callbacks
            )
            if (shouldFallbackToHttp11 && running.get()) {
                callbacks.onLog(
                    LogLevel.WARN,
                    "Сервер отклонил HTTP/2 Extended CONNECT — переключение на HTTP/1.1 Upgrade CONNECT-IP…"
                )
                val fallbackSocket = try {
                    connectTlsSocket(
                        candidates = resolvedCandidates,
                        port = targetPort,
                        sniHost = sniHost,
                        profile = profile,
                        sslContext = sslContext,
                        protector = protector,
                        callbacks = callbacks,
                        alpnOverride = listOf("http/1.1")
                    )
                } catch (e: Exception) {
                    running.set(false)
                    callbacks.onError("Ошибка резервного TLS-подключения HTTP/1.1: ${e.message}")
                    return@withContext
                }
                activeSslSocket = fallbackSocket
                runHttp11UpgradeSession(
                    sslSocket = fallbackSocket,
                    authority = authority,
                    connectPath = connectPath,
                    authHeaderValue = authHeaderValue,
                    tunFactory = tunFactory,
                    config = config,
                    callbacks = callbacks
                )
            }
        } else {
            runHttp11UpgradeSession(
                sslSocket = sslSocket,
                authority = authority,
                connectPath = connectPath,
                authHeaderValue = authHeaderValue,
                tunFactory = tunFactory,
                config = config,
                callbacks = callbacks
            )
        }
    }

    /**
     * Runs an HTTP/2 Extended CONNECT-IP session.
     * Returns `true` only when the server explicitly refused HTTP/2 Extended CONNECT before the
     * tunnel started and a clean fallback to HTTP/1.1 Upgrade CONNECT-IP should be attempted.
     */
    private suspend fun runHttp2ConnectIpSession(
        sslSocket: SSLSocket,
        authority: String,
        connectPath: String,
        authHeaderValue: String?,
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        callbacks: CoreEventCallbacks
    ): Boolean {
        val profile = config.profile
        val h2 = Http2MasqueTransport(
            rawInput = sslSocket.inputStream,
            rawOutput = sslSocket.outputStream,
            socketTimeoutController = { timeoutMs -> runCatching { sslSocket.soTimeout = timeoutMs } }
        )
        activeHttp2 = h2

        val response = try {
            sslSocket.soTimeout = 15_000
            h2.performHandshake()
            callbacks.onLog(
                LogLevel.INFO,
                "HTTP/2 SETTINGS завершены (CONNECT_PROTOCOL=${h2.peerEnableConnectProtocol}, maxFrame=${h2.peerMaxFrameSize})"
            )
            h2.openConnectIpStream(
                authority = authority,
                path = connectPath,
                proxyAuthorization = authHeaderValue,
                authorization = authHeaderValue,
                userAgent = "VbPN/2.1"
            )
        } catch (e: Http2MasqueTransport.Http2ResetException) {
            closeActiveSocket()
            activeHttp2 = null
            if (e.errorCode == 0xD || (e.errorCode == 0x1 && !h2.peerEnableConnectProtocol)) {
                return true
            }
            running.set(false)
            callbacks.onError("Ошибка HTTP/2 CONNECT-IP рукопожатия: ${e.message}")
            return false
        } catch (e: Exception) {
            closeActiveSocket()
            activeHttp2 = null
            running.set(false)
            callbacks.onError("Ошибка HTTP/2 CONNECT-IP рукопожатия: ${e.message}")
            return false
        }

        if (response.statusCode !in 200..299) {
            closeActiveSocket()
            activeHttp2 = null
            if (response.statusCode in setOf(405, 421, 501)) {
                return true
            }
            running.set(false)
            val errDetail = when (response.statusCode) {
                401, 407 -> "Сервер отклонил авторизацию (HTTP ${response.statusCode}). Проверьте логин и пароль."
                403 -> "Доступ запрещён сервером (HTTP 403)."
                404 -> "Путь CONNECT-IP «$connectPath» не найден на сервере (HTTP 404)."
                else -> "Сервер отклонил CONNECT-IP запрос (HTTP ${response.statusCode})."
            }
            callbacks.onError(errDetail)
            return false
        }

        callbacks.onLog(
            LogLevel.SUCCESS,
            "HTTP/2 CONNECT-IP принят (HTTP ${response.statusCode} · capsule-protocol=${response.headers["capsule-protocol"] ?: "?1"})"
        )

        val capsuleDecoder = Rfc9484Codec.CapsuleStreamDecoder()
        var assignedIpv4: String? = null
        var assignedIpv6: String? = null
        val pendingDownlinkPackets = mutableListOf<ByteArray>()

        fun processNegotiationCapsules(capsules: List<Rfc9484Codec.Capsule>) {
            for (capsule in capsules) {
                when (capsule.type) {
                    Rfc9484Codec.CAPSULE_ADDRESS_ASSIGN -> {
                        val addresses = Rfc9484Codec.parseAddressAssignCapsule(capsule.payload)
                        for (addr in addresses) {
                            if (addr.ipVersion == 4 && assignedIpv4 == null) {
                                assignedIpv4 = addr.toCidr()
                            } else if (addr.ipVersion == 6 && assignedIpv6 == null) {
                                assignedIpv6 = addr.toCidr()
                            }
                        }
                        if (addresses.isNotEmpty()) {
                            callbacks.onLog(
                                LogLevel.INFO,
                                "Получен ADDRESS_ASSIGN: ${addresses.joinToString { it.toCidr() }}"
                            )
                        }
                    }
                    Rfc9484Codec.CAPSULE_ROUTE_ADVERTISEMENT -> {
                        val routes = Rfc9484Codec.parseRouteAdvertisementCapsule(capsule.payload)
                        callbacks.onLog(LogLevel.INFO, "Получен ROUTE_ADVERTISEMENT (${routes.size} маршрутов)")
                    }
                    Rfc9484Codec.CAPSULE_DATAGRAM -> {
                        Rfc9484Codec.extractIpPacketFromDatagramCapsule(capsule)?.let {
                            pendingDownlinkPackets.add(it)
                        }
                    }
                }
            }
        }

        response.initialDataChunks.forEach { chunk ->
            processNegotiationCapsules(capsuleDecoder.feed(chunk))
        }

        if (assignedIpv4 == null) {
            try {
                val chunk = h2.readNextTunnelData(firstByteTimeoutMs = 500)
                if (chunk != null) {
                    processNegotiationCapsules(capsuleDecoder.feed(chunk))
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: IOException) {
            }
        }

        val wantIpv6 = config.settings.enableIpv6
        if (assignedIpv4 == null || (wantIpv6 && assignedIpv6 == null)) {
            runCatching {
                if (assignedIpv4 == null) {
                    val reqIpv4 = Rfc9484Codec.encodeAddressRequestCapsule(
                        requestId = 1L,
                        ipAddress = "0.0.0.0",
                        prefixLength = 32
                    )
                    h2.sendTunnelData(reqIpv4)
                }
                if (wantIpv6 && assignedIpv6 == null) {
                    val reqIpv6 = Rfc9484Codec.encodeAddressRequestCapsule(
                        requestId = 2L,
                        ipAddress = "::",
                        prefixLength = 128
                    )
                    h2.sendTunnelData(reqIpv6)
                }
                val chunk = h2.readNextTunnelData(firstByteTimeoutMs = 700)
                if (chunk != null) {
                    processNegotiationCapsules(capsuleDecoder.feed(chunk))
                }
            }
        }

        runCatching { sslSocket.soTimeout = 0 }

        val finalIpv4 = assignedIpv4 ?: profile.clientIpv4.ifBlank { "10.8.0.2/24" }
        val finalIpv6 = if (wantIpv6) {
            assignedIpv6 ?: profile.clientIpv6.takeIf { it.isNotBlank() }
        } else {
            null
        }

        val tunInterface = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = finalIpv4,
                ipv6Cidr = finalIpv6,
                mtu = config.settings.mtu.coerceIn(1200, 1500),
                blocking = true
            )
        )
        if (tunInterface == null) {
            closeActiveSocket()
            activeHttp2 = null
            running.set(false)
            callbacks.onError("Не удалось создать TUN-интерфейс Android")
            return false
        }

        val connectedSince = System.currentTimeMillis()
        val transportLabel = "MASQUE 2.2 · HTTP/2 CONNECT-IP"
        callbacks.onConnected(transportLabel, finalIpv4)

        h2.startAsyncWriter { writeErr ->
            if (running.get()) {
                callbacks.onLog(LogLevel.WARN, "Поток записи HTTP/2 прерван: ${writeErr.message}")
                closeActiveSocket()
            }
        }

        try {
            coroutineScope {
                activeTunnelJob = launch {
                    val tunIn = FileInputStream(tunInterface.fileDescriptor)
                    val tunOut = FileOutputStream(tunInterface.fileDescriptor)

                    for (pkt in pendingDownlinkPackets) {
                        runCatching {
                            tunOut.write(pkt)
                            rxBytes.addAndGet(pkt.size.toLong())
                            rxPackets.incrementAndGet()
                        }
                    }

                    val uplinkJob = launch(Dispatchers.IO) {
                        val buffer = ByteArray(config.settings.mtu.coerceAtLeast(1500) + 128)
                        while (isActive && running.get()) {
                            val read = try {
                                tunIn.read(buffer)
                            } catch (_: IOException) {
                                break
                            }
                            if (read <= 0) {
                                if (read == -1) break
                                continue
                            }
                            val capsuleBytes = Rfc9484Codec.encodeIpDatagramCapsule(buffer, read)
                            try {
                                h2.sendTunnelData(capsuleBytes)
                                txBytes.addAndGet(read.toLong())
                                txPackets.incrementAndGet()
                            } catch (e: IOException) {
                                if (running.get()) {
                                    callbacks.onLog(LogLevel.WARN, "Поток отправки HTTP/2 прерван: ${e.message}")
                                }
                                break
                            }
                        }
                    }

                    val downlinkJob = launch(Dispatchers.IO) {
                        while (isActive && running.get()) {
                            val chunk = try {
                                h2.readNextTunnelData()
                            } catch (e: IOException) {
                                if (running.get()) {
                                    callbacks.onLog(LogLevel.WARN, "Поток приёма HTTP/2 закрыт: ${e.message}")
                                }
                                break
                            } ?: break

                            val capsules = capsuleDecoder.feed(chunk)
                            for (capsule in capsules) {
                                when (capsule.type) {
                                    Rfc9484Codec.CAPSULE_DATAGRAM -> {
                                        val ipPacket = Rfc9484Codec.extractIpPacketFromDatagramCapsule(capsule)
                                        if (ipPacket != null) {
                                            try {
                                                tunOut.write(ipPacket)
                                                rxBytes.addAndGet(ipPacket.size.toLong())
                                                rxPackets.incrementAndGet()
                                            } catch (_: IOException) {
                                                break
                                            }
                                        }
                                    }
                                    Rfc9484Codec.CAPSULE_ADDRESS_ASSIGN -> {
                                        val addrs = Rfc9484Codec.parseAddressAssignCapsule(capsule.payload)
                                        if (addrs.isNotEmpty()) {
                                            callbacks.onLog(
                                                LogLevel.INFO,
                                                "Обновление ADDRESS_ASSIGN: ${addrs.joinToString { it.toCidr() }}"
                                            )
                                        }
                                    }
                                    Rfc9484Codec.CAPSULE_ROUTE_ADVERTISEMENT -> {
                                        val routes = Rfc9484Codec.parseRouteAdvertisementCapsule(capsule.payload)
                                        callbacks.onLog(
                                            LogLevel.INFO,
                                            "Обновление ROUTE_ADVERTISEMENT (${routes.size})"
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val keepaliveIntervalMs = (config.settings.masqueKeepaliveSec.coerceIn(10, 120)) * 1_000L
                    val keepaliveJob = launch(Dispatchers.IO) {
                        var elapsedSincePingMs = 0L
                        while (isActive && running.get()) {
                            delay(5_000L)
                            if (!running.get()) break
                            // Detect dead TCP send buffer stalls immediately without touching writeLock
                            if (config.settings.backgroundWatchdog &&
                                (h2.hasWriterError() || h2.currentWriteStallDurationMs() >= 10_000L)
                            ) {
                                callbacks.onLog(
                                    LogLevel.WARN,
                                    "MASQUE: зависание буфера отправки TCP (${h2.currentWriteStallDurationMs() / 1000L}с) — перезапуск канала…"
                                )
                                closeActiveSocket()
                                break
                            }
                            elapsedSincePingMs += 5_000L
                            if (elapsedSincePingMs < keepaliveIntervalMs) continue
                            elapsedSincePingMs = 0L

                            val pingSentMono = System.nanoTime() / 1_000_000L
                            try {
                                h2.sendPing()
                            } catch (_: IOException) {
                                closeActiveSocket()
                                break
                            }
                            if (config.settings.backgroundWatchdog) {
                                // Wait up to 10s (monotonic) for a PING ACK or fresh server frame
                                var acked = false
                                val deadlineMono = pingSentMono + 10_000L
                                while (isActive && running.get() && (System.nanoTime() / 1_000_000L) < deadlineMono) {
                                    delay(500L)
                                    if (!running.get()) return@launch
                                    if (h2.hasWriterError() || h2.currentWriteStallDurationMs() >= 10_000L) {
                                        break
                                    }
                                    if (h2.lastPingAckElapsedMsValue >= pingSentMono || h2.lastActivityElapsedMs >= pingSentMono) {
                                        acked = true
                                        break
                                    }
                                }
                                if (!acked && running.get()) {
                                    callbacks.onLog(
                                        LogLevel.WARN,
                                        "MASQUE: нет ответа на HTTP/2 PING (обрыв в фоне) — перезапуск канала…"
                                    )
                                    closeActiveSocket()
                                    break
                                }
                            }
                        }
                    }

                    val statsJob = launch(Dispatchers.Default) {
                        var lastRx = 0L
                        var lastTx = 0L
                        var idleTicks = 0
                        var lastTickMonoMs = System.nanoTime() / 1_000_000L
                        while (isActive && running.get()) {
                            delay(if (idleTicks >= 3) 5_000L else 1_000L)
                            val nowMonoMs = System.nanoTime() / 1_000_000L
                            val elapsedMs = (nowMonoMs - lastTickMonoMs).coerceAtLeast(1L)
                            lastTickMonoMs = nowMonoMs
                            val curRx = rxBytes.get()
                            val curTx = txBytes.get()
                            val dRx = (curRx - lastRx).coerceAtLeast(0L)
                            val dTx = (curTx - lastTx).coerceAtLeast(0L)
                            if (dRx == 0L && dTx == 0L) {
                                idleTicks = (idleTicks + 1).coerceAtMost(10)
                            } else {
                                idleTicks = 0
                            }
                            callbacks.onStatsUpdated(
                                TunnelTrafficStats(
                                    rxBytes = curRx,
                                    txBytes = curTx,
                                    rxBytesPerSec = (dRx * 1_000L / elapsedMs).coerceAtLeast(0L),
                                    txBytesPerSec = (dTx * 1_000L / elapsedMs).coerceAtLeast(0L),
                                    rxPackets = rxPackets.get(),
                                    txPackets = txPackets.get(),
                                    connectedSinceMs = connectedSince,
                                    activeTransport = transportLabel,
                                    assignedIp = finalIpv4
                                )
                            )
                            lastRx = curRx
                            lastTx = curTx
                        }
                    }

                    downlinkJob.join()
                    uplinkJob.cancel()
                    keepaliveJob.cancel()
                    statsJob.cancel()
                }
                activeTunnelJob?.join()
            }
        } catch (_: CancellationException) {
        } finally {
            if (running.get()) {
                h2.sendGoAway()
            }
            h2.stopAsyncWriter()
            activeHttp2 = null
            closeActiveSocket()
            running.set(false)
        }
        return false
    }

    private suspend fun runHttp11UpgradeSession(
        sslSocket: SSLSocket,
        authority: String,
        connectPath: String,
        authHeaderValue: String?,
        tunFactory: TunFactory,
        config: MasqueTunnelConfig,
        callbacks: CoreEventCallbacks
    ) {
        val profile = config.profile
        val safePath = sanitizeHttpHeaderToken(connectPath).ifBlank { "/.well-known/masque/ip/*/*/" }
        val safeAuthority = sanitizeHttpHeaderToken(authority)
        val safeAuthHeader = authHeaderValue?.let(::sanitizeHttpHeaderToken)?.takeIf { it.isNotBlank() }
        try {
            sslSocket.soTimeout = 15_000
            val req = StringBuilder()
                .append("GET $safePath HTTP/1.1\r\n")
                .append("Host: $safeAuthority\r\n")
                .append("Upgrade: connect-ip\r\n")
                .append("Connection: Upgrade\r\n")
                .append("Capsule-Protocol: ?1\r\n")
                .append("User-Agent: VbPN/2.1\r\n")
            if (!safeAuthHeader.isNullOrBlank()) {
                req.append("Proxy-Authorization: $safeAuthHeader\r\n")
                req.append("Authorization: $safeAuthHeader\r\n")
            }
            req.append("\r\n")
            sslSocket.outputStream.write(req.toString().toByteArray(Charsets.UTF_8))
            sslSocket.outputStream.flush()

            val statusLine = readHttp11ResponseHeaders(sslSocket.inputStream)
            val statusCode = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            if (statusCode != 101 && statusCode !in 200..299) {
                closeActiveSocket()
                running.set(false)
                callbacks.onError("Сервер отклонил HTTP/1.1 Upgrade CONNECT-IP: ${statusLine.ifBlank { "пустой ответ" }}")
                return
            }
            callbacks.onLog(LogLevel.SUCCESS, "HTTP/1.1 Upgrade CONNECT-IP принят: $statusLine")
            sslSocket.soTimeout = 0
        } catch (e: IOException) {
            closeActiveSocket()
            running.set(false)
            callbacks.onError("Ошибка HTTP/1.1 CONNECT-IP рукопожатия: ${e.message}")
            return
        }

        val assignedIp = profile.clientIpv4.ifBlank { "10.8.0.2/24" }
        val tunInterface = tunFactory.establishTun(
            TunParams(
                ipv4Cidr = assignedIp,
                ipv6Cidr = if (config.settings.enableIpv6) profile.clientIpv6.takeIf { it.isNotBlank() } else null,
                mtu = config.settings.mtu.coerceIn(1200, 1500),
                blocking = true
            )
        )
        if (tunInterface == null) {
            closeActiveSocket()
            running.set(false)
            callbacks.onError("Не удалось создать TUN-интерфейс Android")
            return
        }

        val connectedSince = System.currentTimeMillis()
        val transportLabel = "MASQUE 2.2 · HTTP/1.1 Upgrade"
        callbacks.onConnected(transportLabel, assignedIp)

        try {
            coroutineScope {
                activeTunnelJob = launch {
                    val tunIn = FileInputStream(tunInterface.fileDescriptor)
                    val tunOut = FileOutputStream(tunInterface.fileDescriptor)
                    val netOut = BufferedOutputStream(sslSocket.outputStream, 65_536)
                    val netIn = BufferedInputStream(sslSocket.inputStream, 65_536)

                    val uplinkJob = launch(Dispatchers.IO) {
                        val buffer = ByteArray(config.settings.mtu.coerceAtLeast(1500) + 128)
                        while (isActive && running.get()) {
                            val read = try {
                                tunIn.read(buffer)
                            } catch (_: IOException) {
                                break
                            }
                            if (read <= 0) {
                                if (read == -1) break
                                continue
                            }
                            val capsuleBytes = Rfc9484Codec.encodeIpDatagramCapsule(buffer, read)
                            try {
                                netOut.write(capsuleBytes)
                                netOut.flush()
                                txBytes.addAndGet(read.toLong())
                                txPackets.incrementAndGet()
                            } catch (_: IOException) {
                                break
                            }
                        }
                    }

                    val downlinkJob = launch(Dispatchers.IO) {
                        while (isActive && running.get()) {
                            val capsule = try {
                                Rfc9484Codec.readCapsule(netIn)
                            } catch (_: IOException) {
                                break
                            } ?: break
                            when (capsule.type) {
                                Rfc9484Codec.CAPSULE_DATAGRAM -> {
                                    val ipPacket = Rfc9484Codec.extractIpPacketFromDatagramCapsule(capsule)
                                    if (ipPacket != null) {
                                        try {
                                            tunOut.write(ipPacket)
                                            rxBytes.addAndGet(ipPacket.size.toLong())
                                            rxPackets.incrementAndGet()
                                        } catch (_: IOException) {
                                            break
                                        }
                                    }
                                }
                                Rfc9484Codec.CAPSULE_ADDRESS_ASSIGN -> {
                                    val addrs = Rfc9484Codec.parseAddressAssignCapsule(capsule.payload)
                                    if (addrs.isNotEmpty()) {
                                        callbacks.onLog(
                                            LogLevel.INFO,
                                            "HTTP/1.1 ADDRESS_ASSIGN: ${addrs.joinToString { it.toCidr() }}"
                                        )
                                    }
                                }
                                Rfc9484Codec.CAPSULE_ROUTE_ADVERTISEMENT -> {
                                    val routes = Rfc9484Codec.parseRouteAdvertisementCapsule(capsule.payload)
                                    callbacks.onLog(LogLevel.INFO, "HTTP/1.1 ROUTE_ADVERTISEMENT (${routes.size})")
                                }
                            }
                        }
                    }

                    val statsJob = launch(Dispatchers.Default) {
                        var lastRx = 0L
                        var lastTx = 0L
                        var activeStallMs = 0L
                        var stallTxAccum = 0L
                        var idleTicks = 0
                        var lastTickMonoMs = System.nanoTime() / 1_000_000L
                        while (isActive && running.get()) {
                            delay(if (idleTicks >= 3) 5_000L else 1_000L)
                            val nowMonoMs = System.nanoTime() / 1_000_000L
                            val elapsedMs = (nowMonoMs - lastTickMonoMs).coerceAtLeast(1L)
                            val tickDeltaMs = elapsedMs.coerceIn(0L, 2_000L)
                            lastTickMonoMs = nowMonoMs
                            val curRx = rxBytes.get()
                            val curTx = txBytes.get()
                            val dRx = (curRx - lastRx).coerceAtLeast(0L)
                            val dTx = (curTx - lastTx).coerceAtLeast(0L)
                            val rxRate = (dRx * 1_000L / elapsedMs).coerceAtLeast(0L)
                            val txRate = (dTx * 1_000L / elapsedMs).coerceAtLeast(0L)
                            if (dRx == 0L && dTx == 0L) {
                                idleTicks = (idleTicks + 1).coerceAtMost(10)
                            } else {
                                idleTicks = 0
                            }
                            if (config.settings.backgroundWatchdog && curRx > 0L) {
                                if (dRx > 0L) {
                                    activeStallMs = 0L
                                    stallTxAccum = 0L
                                } else if (dTx > 0L) {
                                    activeStallMs += tickDeltaMs
                                    stallTxAccum += dTx
                                    if (activeStallMs >= 25_000L && stallTxAccum >= 4_096L) {
                                        callbacks.onLog(
                                            LogLevel.WARN,
                                            "MASQUE HTTP/1.1: зависание канала в фоне — переподключение…"
                                        )
                                        closeActiveSocket()
                                        break
                                    }
                                }
                            }
                            callbacks.onStatsUpdated(
                                TunnelTrafficStats(
                                    rxBytes = curRx,
                                    txBytes = curTx,
                                    rxBytesPerSec = rxRate,
                                    txBytesPerSec = txRate,
                                    rxPackets = rxPackets.get(),
                                    txPackets = txPackets.get(),
                                    connectedSinceMs = connectedSince,
                                    activeTransport = transportLabel,
                                    assignedIp = assignedIp
                                )
                            )
                            lastRx = curRx
                            lastTx = curTx
                        }
                    }

                    downlinkJob.join()
                    uplinkJob.cancel()
                    statsJob.cancel()
                }
                activeTunnelJob?.join()
            }
        } catch (_: CancellationException) {
        } finally {
            closeActiveSocket()
            running.set(false)
        }
    }

    override suspend fun onNetworkChanged(hasNetwork: Boolean, hardReset: Boolean) {
        if (!running.get()) return
        if (!hasNetwork) return
        val h2 = activeHttp2
        if (h2 == null) {
            // HTTP/1.1 Upgrade has no PING frame; only recycle socket on hard physical interface switch
            if (hardReset) {
                closeActiveSocket()
            }
            return
        }
        withContext(Dispatchers.IO) {
            val probeStartMono = System.nanoTime() / 1_000_000L
            val sent = runCatching {
                h2.sendPing()
                true
            }.getOrDefault(false)
            if (!sent) {
                closeActiveSocket()
                return@withContext
            }
            // Wait up to 4 seconds (monotonic) for PING ACK on the new network; if dead, recycle socket cleanly
            val deadlineMono = probeStartMono + 4_000L
            while ((System.nanoTime() / 1_000_000L) < deadlineMono) {
                delay(250L)
                if (!running.get() || activeHttp2 !== h2) return@withContext
                if (h2.hasWriterError()) {
                    closeActiveSocket()
                    return@withContext
                }
                if (h2.lastPingAckElapsedMsValue >= probeStartMono || h2.lastActivityElapsedMs >= probeStartMono) {
                    return@withContext
                }
            }
            if (running.get() && activeHttp2 === h2) {
                closeActiveSocket()
            }
        }
    }

    override suspend fun stopTunnel() {
        running.set(false)
        activeHttp2 = null
        closeActiveSocket()
        activeTunnelJob?.cancel()
        activeTunnelJob = null
    }

    override suspend fun probeLatency(profile: VpnProfileSpec): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val start = System.nanoTime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(profile.serverHost, profile.serverPort), 4000)
            }
            ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
        }.getOrNull()
    }

    private fun connectTlsSocket(
        candidates: List<InetAddress>,
        port: Int,
        sniHost: String,
        profile: VpnProfileSpec,
        sslContext: SSLContext,
        protector: SocketProtector,
        callbacks: CoreEventCallbacks,
        alpnOverride: List<String>? = null
    ): SSLSocket {
        var lastError: Exception? = null
        for (addr in candidates) {
            val rawSocket = Socket()
            try {
                if (!protector.protectTcp(rawSocket)) {
                    callbacks.onLog(LogLevel.WARN, "VpnService.protect() вернул false для сокета управления")
                }
                // Size TCP receive/send buffers BEFORE connect() so TCP window scaling negotiates high BDP windows
                runCatching { rawSocket.receiveBufferSize = 512 * 1024 }
                runCatching { rawSocket.sendBufferSize = 512 * 1024 }
                rawSocket.soTimeout = 15_000
                rawSocket.tcpNoDelay = true
                rawSocket.keepAlive = true
                rawSocket.connect(InetSocketAddress(addr, port), 10_000)

                val wrapped = sslContext.socketFactory.createSocket(rawSocket, sniHost, port, true) as SSLSocket
                val params = wrapped.sslParameters
                if (!sniHost.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")) && !sniHost.contains(":")) {
                    params.serverNames = listOf(SNIHostName(sniHost))
                }
                if (!profile.insecureSkipVerify) {
                    params.endpointIdentificationAlgorithm = "HTTPS"
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val alpnList = alpnOverride ?: run {
                        val configuredTcpAlpn = profile.alpn
                            .split(",")
                            .map { it.trim() }
                            .filter { it.isNotBlank() && !it.equals("h3", ignoreCase = true) }
                        (configuredTcpAlpn + listOf("h2", "http/1.1")).distinct()
                    }
                    params.applicationProtocols = alpnList.toTypedArray()
                }
                wrapped.sslParameters = params
                wrapped.startHandshake()
                return wrapped
            } catch (e: Exception) {
                runCatching { rawSocket.close() }
                lastError = e
            }
        }
        throw lastError ?: IOException("Не удалось подключиться ни к одному IP-адресу")
    }

    private fun buildAuthHeaderValue(profile: VpnProfileSpec): String? = when {
        profile.hasBasicAuth -> {
            val creds = Base64.encodeToString(
                "${profile.authUsername}:${profile.authToken}".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            "Basic $creds"
        }
        profile.authToken.isNotBlank() -> "Bearer ${profile.authToken}"
        else -> null
    }

    private fun readHttp11ResponseHeaders(input: java.io.InputStream): String {
        val headerBytes = ByteArray(4096)
        var count = 0
        var state = 0
        while (count < headerBytes.size) {
            val b = input.read()
            if (b == -1) break
            headerBytes[count++] = b.toByte()
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                else -> 0
            }
        }
        return String(headerBytes, 0, count, Charsets.UTF_8).lineSequence().firstOrNull().orEmpty().trim()
    }

    private fun buildSslContext(profile: VpnProfileSpec): SSLContext {
        val sslContext = SSLContext.getInstance("TLS")

        val keyManagers = if (profile.hasMtlsCredentials) {
            runCatching {
                val certFactory = CertificateFactory.getInstance("X.509")
                val cert = certFactory.generateCertificate(
                    ByteArrayInputStream(profile.clientCertPem.toByteArray(Charsets.UTF_8))
                )
                val keyBase64 = profile.clientKeyPem
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replace("-----BEGIN EC PRIVATE KEY-----", "")
                    .replace("-----END EC PRIVATE KEY-----", "")
                    .replace("-----BEGIN RSA PRIVATE KEY-----", "")
                    .replace("-----END RSA PRIVATE KEY-----", "")
                    .replace("\\s+".toRegex(), "")
                val keyBytes = Base64.decode(keyBase64, Base64.DEFAULT)
                val privateKey = runCatching {
                    KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                }.getOrElse {
                    KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                }
                val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setKeyEntry("masque-client", privateKey, CharArray(0), arrayOf(cert))
                }
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(keyStore, CharArray(0))
                }.keyManagers
            }.getOrNull()
        } else null

        val trustManagers = when {
            profile.caCertPem.isNotBlank() -> {
                val certFactory = CertificateFactory.getInstance("X.509")
                val caCert = certFactory.generateCertificate(
                    ByteArrayInputStream(profile.caCertPem.toByteArray(Charsets.UTF_8))
                )
                val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("masque-ca", caCert)
                }
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(ks)
                }.trustManagers
            }
            profile.insecureSkipVerify -> {
                arrayOf(
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                )
            }
            else -> null
        }

        sslContext.init(keyManagers, trustManagers, SecureRandom())
        return sslContext
    }

    private fun closeActiveSocket() {
        runCatching { activeSslSocket?.close() }
        activeSslSocket = null
    }

    companion object {
        /** Strips CR/LF and ASCII control chars to prevent HTTP/1.1 header injection / request smuggling. */
        fun sanitizeHttpHeaderToken(raw: String): String {
            return raw.replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F]"), "").trim()
        }
    }
}
