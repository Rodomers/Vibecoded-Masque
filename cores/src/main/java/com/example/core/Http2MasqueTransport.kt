package com.example.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * High-throughput, RFC-compliant HTTP/2 Extended CONNECT (RFC 9113 + RFC 8441 + RFC 7541 HPACK)
 * transport for MASQUE CONNECT-IP (RFC 9484) over TLS (ALPN "h2").
 *
 * Uses buffered TLS streams and an optional dedicated coalescing writer thread so downlink
 * (`WINDOW_UPDATE` / `PING ACK`) and keepalive (`PING`) NEVER block on slow uplink writes.
 */
class Http2MasqueTransport(
    private val rawInput: InputStream,
    private val rawOutput: OutputStream,
    private val socketTimeoutController: ((Int) -> Unit)? = null
) {
    class Http2ResetException(
        val errorCode: Int,
        message: String
    ) : IOException(message)

    private val bufferedInput = BufferedInputStream(rawInput, IO_BUFFER_BYTES)
    private val bufferedOutput = BufferedOutputStream(rawOutput, IO_BUFFER_BYTES)
    private val input = DataInputStream(bufferedInput)
    private val writeLock = ReentrantLock()
    private val windowLock = ReentrantLock()
    private val windowCondition = windowLock.newCondition()

    // Non-blocking priority writer state (eliminates uplink/downlink writeLock deadlocks)
    private val asyncWriterActive = AtomicBoolean(false)
    private val controlQueue = ConcurrentLinkedQueue<Frame>()
    private val dataQueue = ArrayBlockingQueue<ByteArray>(OUTBOUND_DATA_QUEUE_CAPACITY)
    private val writerLock = ReentrantLock()
    private val writerCondition = writerLock.newCondition()
    @Volatile
    private var writerError: IOException? = null
    @Volatile
    private var writerThread: Thread? = null

    private val hpackDecoder = HpackDecoder()

    @Volatile
    var peerEnableConnectProtocol: Boolean = false
        private set

    @Volatile
    var peerMaxFrameSize: Int = DEFAULT_MAX_FRAME_SIZE
        private set

    @Volatile
    private var remoteStreamEnded: Boolean = false

    private var peerInitialWindowSize: Long = INITIAL_FLOW_CONTROL_WINDOW.toLong()
    private val peerConnectionSendWindow = AtomicLong(INITIAL_FLOW_CONTROL_WINDOW.toLong())
    private val peerStreamSendWindow = AtomicLong(INITIAL_FLOW_CONTROL_WINDOW.toLong())
    private val lastFrameReceivedAtMs = AtomicLong(System.currentTimeMillis())
    private val lastFrameReceivedElapsedMs = AtomicLong(monotonicNowMs())
    private val lastPingSentAtMs = AtomicLong(0L)
    private val lastPingSentElapsedMs = AtomicLong(0L)
    private val lastPingAckAtMs = AtomicLong(0L)
    private val lastPingAckElapsedMs = AtomicLong(0L)
    private val lastPingRttMs = AtomicLong(-1L)
    private val activeWriteStartedElapsedMs = AtomicLong(0L)
    private val pingSequence = AtomicLong(1L)

    @Volatile
    private var lastPingOpaque: ByteArray = ByteArray(8)

    val lastActivityTimestampMs: Long
        get() = lastFrameReceivedAtMs.get()

    val lastActivityElapsedMs: Long
        get() = lastFrameReceivedElapsedMs.get()

    val lastPingAckTimestampMs: Long
        get() = lastPingAckAtMs.get()

    val lastPingAckElapsedMsValue: Long
        get() = lastPingAckElapsedMs.get()

    val lastPingRttMsValue: Long
        get() = lastPingRttMs.get()

    fun currentWriteStallDurationMs(): Long {
        val started = activeWriteStartedElapsedMs.get()
        if (started <= 0L) return 0L
        return (monotonicNowMs() - started).coerceAtLeast(0L)
    }

    fun hasWriterError(): Boolean = writerError != null

    private var unackedConnRecvBytes = 0
    private var unackedStreamRecvBytes = 0
    private val frameHeaderScratch = ByteArray(9)

    data class Frame(
        val type: Int,
        val flags: Int,
        val streamId: Int,
        val payload: ByteArray
    )

    data class ConnectIpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val initialDataChunks: List<ByteArray>
    )

    /**
     * Starts the dedicated non-blocking writer thread that drains high-priority HTTP/2 control
     * frames (`WINDOW_UPDATE`, `PING`, `SETTINGS ACK`) ahead of batched `DATA` frames.
     */
    fun startAsyncWriter(onFatalWriteError: ((IOException) -> Unit)? = null) {
        if (!asyncWriterActive.compareAndSet(false, true)) return
        writerError = null
        val t = Thread(
            {
                runAsyncWriterLoop(onFatalWriteError)
            },
            "masque-h2-writer"
        ).apply {
            isDaemon = true
        }
        writerThread = t
        t.start()
    }

    fun stopAsyncWriter() {
        if (!asyncWriterActive.getAndSet(false)) return
        signalWriter()
        signalWindow()
        val t = writerThread
        writerThread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            runCatching { t.join(500L) }
        }
        controlQueue.clear()
        dataQueue.clear()
        activeWriteStartedElapsedMs.set(0L)
    }

    private fun signalWriter() {
        writerLock.withLock {
            writerCondition.signalAll()
        }
    }

    private fun signalWindow() {
        windowLock.withLock {
            windowCondition.signalAll()
        }
    }

    private fun runAsyncWriterLoop(onFatalWriteError: ((IOException) -> Unit)?) {
        val coalesceBuf = ByteArray(MAX_COALESCE_FRAME_BYTES)
        var pendingRemainder: ByteArray? = null
        var pendingOffset = 0

        try {
            while (asyncWriterActive.get() && !Thread.currentThread().isInterrupted) {
                var wroteAnything = false

                // 1. Always drain ALL pending control frames first (WINDOW_UPDATE, PING, SETTINGS ACK)
                while (true) {
                    val ctrl = controlQueue.poll() ?: break
                    writeFrameDirect(ctrl.type, ctrl.flags, ctrl.streamId, ctrl.payload, 0, ctrl.payload.size)
                    wroteAnything = true
                }

                // 2. Drain & coalesce queued uplink capsules into a single DATA frame respecting flow control
                val hasData = pendingRemainder != null || dataQueue.isNotEmpty()
                if (hasData) {
                    val maxFrame = peerMaxFrameSize.coerceIn(DEFAULT_MAX_FRAME_SIZE, MAX_COALESCE_FRAME_BYTES)
                    val availableWindow = minOf(peerConnectionSendWindow.get(), peerStreamSendWindow.get())
                    if (availableWindow > 0L) {
                        val budget = minOf(maxFrame.toLong(), availableWindow, coalesceBuf.size.toLong()).toInt()
                        var filled = 0

                        // First consume any split remainder from a previous capsule
                        val rem = pendingRemainder
                        if (rem != null) {
                            val remLen = rem.size - pendingOffset
                            val take = minOf(remLen, budget - filled)
                            System.arraycopy(rem, pendingOffset, coalesceBuf, filled, take)
                            filled += take
                            pendingOffset += take
                            if (pendingOffset >= rem.size) {
                                pendingRemainder = null
                                pendingOffset = 0
                            }
                        }

                        // Coalesce additional queued capsules into the same DATA frame
                        while (pendingRemainder == null && filled < budget) {
                            val next = dataQueue.poll() ?: break
                            val remainingSpace = budget - filled
                            if (next.size <= remainingSpace) {
                                System.arraycopy(next, 0, coalesceBuf, filled, next.size)
                                filled += next.size
                            } else {
                                System.arraycopy(next, 0, coalesceBuf, filled, remainingSpace)
                                filled += remainingSpace
                                pendingRemainder = next
                                pendingOffset = remainingSpace
                                break
                            }
                        }

                        if (filled > 0) {
                            windowLock.withLock {
                                peerConnectionSendWindow.addAndGet(-filled.toLong())
                                peerStreamSendWindow.addAndGet(-filled.toLong())
                            }
                            writeFrameDirect(FRAME_DATA, 0x00, TUNNEL_STREAM_ID, coalesceBuf, 0, filled)
                            wroteAnything = true
                        }
                    }
                }

                // Flush once per drained batch (or whenever queues are momentarily drained / window full)
                if (wroteAnything) {
                    val moreControl = controlQueue.isNotEmpty()
                    val moreSendableData = (pendingRemainder != null || dataQueue.isNotEmpty()) &&
                        minOf(peerConnectionSendWindow.get(), peerStreamSendWindow.get()) > 0L
                    if (!moreControl && !moreSendableData) {
                        flushOutputTracked()
                    }
                    continue
                }

                // Pure event-driven wait: zero CPU wakeups when idle; signalWriter() wakes immediately
                // on new uplink data, control frames, peer window updates, or stopAsyncWriter().
                writerLock.withLock {
                    if (!asyncWriterActive.get()) return
                    if (controlQueue.isNotEmpty()) return@withLock
                    val canSendMoreData = (pendingRemainder != null || dataQueue.isNotEmpty()) &&
                        minOf(peerConnectionSendWindow.get(), peerStreamSendWindow.get()) > 0L
                    if (canSendMoreData) return@withLock
                    writerCondition.await()
                }
            }
        } catch (e: IOException) {
            writerError = e
            if (asyncWriterActive.get()) {
                onFatalWriteError?.invoke(e)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            activeWriteStartedElapsedMs.set(0L)
        }
    }

    private fun writeFrameDirect(
        type: Int,
        flags: Int,
        streamId: Int,
        payload: ByteArray,
        offset: Int,
        length: Int
    ) {
        activeWriteStartedElapsedMs.compareAndSet(0L, monotonicNowMs())
        try {
            frameHeaderScratch[0] = ((length ushr 16) and 0xFF).toByte()
            frameHeaderScratch[1] = ((length ushr 8) and 0xFF).toByte()
            frameHeaderScratch[2] = (length and 0xFF).toByte()
            frameHeaderScratch[3] = (type and 0xFF).toByte()
            frameHeaderScratch[4] = (flags and 0xFF).toByte()
            frameHeaderScratch[5] = ((streamId ushr 24) and 0x7F).toByte()
            frameHeaderScratch[6] = ((streamId ushr 16) and 0xFF).toByte()
            frameHeaderScratch[7] = ((streamId ushr 8) and 0xFF).toByte()
            frameHeaderScratch[8] = (streamId and 0xFF).toByte()
            bufferedOutput.write(frameHeaderScratch, 0, 9)
            if (length > 0) {
                bufferedOutput.write(payload, offset, length)
            }
        } catch (e: IOException) {
            activeWriteStartedElapsedMs.set(0L)
            throw e
        }
    }

    private fun flushOutputTracked() {
        activeWriteStartedElapsedMs.compareAndSet(0L, monotonicNowMs())
        try {
            bufferedOutput.flush()
        } finally {
            activeWriteStartedElapsedMs.set(0L)
        }
    }

    private fun enqueueOrWriteControlFrame(type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        if (asyncWriterActive.get()) {
            writerError?.let { throw it }
            controlQueue.offer(Frame(type, flags, streamId, payload))
            signalWriter()
            return
        }
        writeLock.withLock {
            writeFrameDirect(type, flags, streamId, payload, 0, payload.size)
            flushOutputTracked()
        }
    }

    fun performHandshake() {
        writeLock.withLock {
            activeWriteStartedElapsedMs.compareAndSet(0L, monotonicNowMs())
            bufferedOutput.write(CLIENT_PREFACE)
            val settingsPayload = ByteArrayOutputStream(24).apply {
                writeSetting(this, SETTING_ENABLE_PUSH, 0)
                writeSetting(this, SETTING_INITIAL_WINDOW_SIZE, LOCAL_WINDOW_SIZE)
                writeSetting(this, SETTING_MAX_FRAME_SIZE, LOCAL_MAX_FRAME_SIZE)
                writeSetting(this, SETTING_ENABLE_CONNECT_PROTOCOL, 1)
            }.toByteArray()
            writeFrameDirect(FRAME_SETTINGS, 0x00, 0, settingsPayload, 0, settingsPayload.size)
            writeWindowUpdateDirect(0, LOCAL_WINDOW_SIZE - INITIAL_FLOW_CONTROL_WINDOW)
            flushOutputTracked()
        }

        var gotServerSettings = false
        var safetyFrames = 0
        while (!gotServerSettings && safetyFrames < 16) {
            val frame = readFrame() ?: throw EOFException("Сервер закрыл HTTP/2 соединение до SETTINGS")
            safetyFrames++
            when (frame.type) {
                FRAME_SETTINGS -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        applyPeerSettings(frame.payload)
                        sendSettingsAck()
                        gotServerSettings = true
                    }
                }
                FRAME_WINDOW_UPDATE -> handleWindowUpdate(frame)
                FRAME_PING -> handlePing(frame)
                FRAME_GOAWAY -> throw buildGoAwayException(frame.payload)
                else -> Unit
            }
        }
    }

    fun openConnectIpStream(
        authority: String,
        path: String,
        proxyAuthorization: String? = null,
        authorization: String? = null,
        userAgent: String = "VbPN/2.2"
    ): ConnectIpResponse {
        val headerBlock = encodeExtendedConnectHeaders(
            authority = authority,
            path = path,
            proxyAuthorization = proxyAuthorization,
            authorization = authorization,
            userAgent = userAgent
        )

        writeLock.withLock {
            writeFrameDirect(FRAME_HEADERS, FLAG_END_HEADERS, TUNNEL_STREAM_ID, headerBlock, 0, headerBlock.size)
            flushOutputTracked()
        }

        val initialData = mutableListOf<ByteArray>()
        while (true) {
            val frame = readFrame() ?: throw EOFException("Сервер закрыл соединение при ожидании ответа CONNECT-IP")
            when (frame.type) {
                FRAME_HEADERS -> {
                    if (frame.streamId == TUNNEL_STREAM_ID) {
                        val fullBlock = collectHeaderBlock(frame)
                        val headers = hpackDecoder.decode(fullBlock)
                        val status = headers[":status"]?.toIntOrNull() ?: 0
                        if ((frame.flags and FLAG_END_STREAM) != 0) {
                            remoteStreamEnded = true
                        }
                        return ConnectIpResponse(
                            statusCode = status,
                            headers = headers,
                            initialDataChunks = initialData
                        )
                    }
                }
                FRAME_DATA -> {
                    if (frame.streamId == TUNNEL_STREAM_ID) {
                        val stripped = stripDataPadding(frame)
                        if (stripped.isNotEmpty()) {
                            initialData.add(stripped)
                            ackReceivedBytes(stripped.size)
                        }
                        if ((frame.flags and FLAG_END_STREAM) != 0) {
                            remoteStreamEnded = true
                        }
                    }
                }
                FRAME_SETTINGS -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        applyPeerSettings(frame.payload)
                        sendSettingsAck()
                    }
                }
                FRAME_WINDOW_UPDATE -> handleWindowUpdate(frame)
                FRAME_PING -> handlePing(frame)
                FRAME_RST_STREAM -> {
                    if (frame.streamId == TUNNEL_STREAM_ID) {
                        val code = readInt32(frame.payload, 0)
                        throw Http2ResetException(
                            errorCode = code,
                            message = "HTTP/2 RST_STREAM на потоке CONNECT-IP: ${errorCodeName(code)} ($code)"
                        )
                    }
                }
                FRAME_GOAWAY -> throw buildGoAwayException(frame.payload)
                else -> Unit
            }
        }
    }

    fun readNextTunnelData(firstByteTimeoutMs: Int = 0): ByteArray? {
        if (remoteStreamEnded) return null
        while (true) {
            val frame = readFrame(firstByteTimeoutMs) ?: return null
            when (frame.type) {
                FRAME_DATA -> {
                    if (frame.streamId == TUNNEL_STREAM_ID) {
                        val data = stripDataPadding(frame)
                        if (data.isNotEmpty()) {
                            ackReceivedBytes(data.size)
                        }
                        if ((frame.flags and FLAG_END_STREAM) != 0) {
                            remoteStreamEnded = true
                            if (data.isEmpty()) return null
                        }
                        return data
                    }
                }
                FRAME_SETTINGS -> {
                    if ((frame.flags and FLAG_ACK) == 0) {
                        applyPeerSettings(frame.payload)
                        sendSettingsAck()
                    }
                }
                FRAME_PING -> handlePing(frame)
                FRAME_WINDOW_UPDATE -> handleWindowUpdate(frame)
                FRAME_HEADERS -> {
                    val fullBlock = collectHeaderBlock(frame)
                    runCatching { hpackDecoder.decode(fullBlock) }
                    if (frame.streamId == TUNNEL_STREAM_ID && (frame.flags and FLAG_END_STREAM) != 0) {
                        remoteStreamEnded = true
                        return null
                    }
                }
                FRAME_RST_STREAM -> {
                    if (frame.streamId == TUNNEL_STREAM_ID) {
                        val code = readInt32(frame.payload, 0)
                        throw Http2ResetException(
                            errorCode = code,
                            message = "Поток CONNECT-IP сброшен сервером: ${errorCodeName(code)}"
                        )
                    }
                }
                FRAME_GOAWAY -> throw buildGoAwayException(frame.payload)
                else -> Unit
            }
        }
    }

    fun sendTunnelData(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (length <= 0) return
        if (asyncWriterActive.get()) {
            writerError?.let { throw it }
            val packet = if (offset == 0 && length == data.size) data else data.copyOfRange(offset, offset + length)
            // Bounded non-deadlocking backpressure: if queue is temporarily full (slow uplink),
            // wait briefly; if still full, drop oldest IP datagram capsule (standard L3 tail-drop)
            // so uplink never stalls control frames or deadlocks the tunnel.
            if (!dataQueue.offer(packet)) {
                val enqueued = try {
                    dataQueue.offer(packet, 100L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                if (!enqueued) {
                    writerError?.let { throw it }
                    dataQueue.poll()
                    dataQueue.offer(packet)
                }
            }
            signalWriter()
            return
        }

        val initialPos = offset
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val maxFrame = peerMaxFrameSize.coerceIn(DEFAULT_MAX_FRAME_SIZE, MAX_COALESCE_FRAME_BYTES)
            var chunkLen = minOf(end - pos, maxFrame)

            var canSend = true
            windowLock.withLock {
                var waitedMs = 0L
                while (minOf(peerConnectionSendWindow.get(), peerStreamSendWindow.get()) <= 0L && waitedMs < 3000L) {
                    try {
                        windowCondition.await(50L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    waitedMs += 50L
                }
                val available = minOf(peerConnectionSendWindow.get(), peerStreamSendWindow.get())
                if (available > 0L) {
                    chunkLen = minOf(chunkLen.toLong(), available).toInt()
                    peerConnectionSendWindow.addAndGet(-chunkLen.toLong())
                    peerStreamSendWindow.addAndGet(-chunkLen.toLong())
                } else {
                    canSend = false
                }
            }
            if (!canSend) {
                if (pos > initialPos) {
                    throw IOException("Окно отправки HTTP/2 исчерпано во время передачи капсулы")
                }
                return
            }

            writeLock.withLock {
                writeFrameDirect(FRAME_DATA, 0x00, TUNNEL_STREAM_ID, data, pos, chunkLen)
                flushOutputTracked()
            }
            pos += chunkLen
        }
    }

    fun sendPing(opaque: ByteArray? = null) {
        val payload = when {
            opaque != null && opaque.size == 8 -> opaque.copyOf()
            opaque != null -> opaque.copyOf(8)
            else -> {
                val seq = pingSequence.getAndIncrement()
                ByteArray(8) { idx -> ((seq ushr (56 - idx * 8)) and 0xFFL).toByte() }
            }
        }
        lastPingOpaque = payload
        lastPingSentAtMs.set(System.currentTimeMillis())
        lastPingSentElapsedMs.set(monotonicNowMs())
        enqueueOrWriteControlFrame(FRAME_PING, 0x00, 0, payload)
    }

    fun sendGoAway() {
        runCatching {
            val payload = ByteArray(8)
            if (asyncWriterActive.get()) {
                controlQueue.offer(Frame(FRAME_GOAWAY, 0x00, 0, payload))
                signalWriter()
            } else {
                writeLock.withLock {
                    writeFrameDirect(FRAME_GOAWAY, 0x00, 0, payload, 0, payload.size)
                    flushOutputTracked()
                }
            }
        }
    }

    private fun ackReceivedBytes(count: Int) {
        unackedConnRecvBytes += count
        unackedStreamRecvBytes += count
        val sendConnUpdate = unackedConnRecvBytes >= WINDOW_UPDATE_THRESHOLD
        val sendStreamUpdate = unackedStreamRecvBytes >= WINDOW_UPDATE_THRESHOLD
        if (!sendConnUpdate && !sendStreamUpdate) return

        val connInc = if (sendConnUpdate) unackedConnRecvBytes.also { unackedConnRecvBytes = 0 } else 0
        val streamInc = if (sendStreamUpdate) unackedStreamRecvBytes.also { unackedStreamRecvBytes = 0 } else 0
        if (asyncWriterActive.get()) {
            if (connInc > 0) controlQueue.offer(Frame(FRAME_WINDOW_UPDATE, 0x00, 0, buildWindowUpdatePayload(connInc)))
            if (streamInc > 0) controlQueue.offer(Frame(FRAME_WINDOW_UPDATE, 0x00, TUNNEL_STREAM_ID, buildWindowUpdatePayload(streamInc)))
            signalWriter()
        } else {
            writeLock.withLock {
                if (connInc > 0) writeWindowUpdateDirect(0, connInc)
                if (streamInc > 0) writeWindowUpdateDirect(TUNNEL_STREAM_ID, streamInc)
                flushOutputTracked()
            }
        }
    }

    private fun readFrame(firstByteTimeoutMs: Int = 0): Frame? {
        val header = ByteArray(9)
        val timeoutCtrl = socketTimeoutController
        if (firstByteTimeoutMs > 0 && timeoutCtrl != null) {
            timeoutCtrl.invoke(firstByteTimeoutMs)
            val firstByte = try {
                bufferedInput.read()
            } finally {
                runCatching { timeoutCtrl.invoke(15_000) }
            }
            if (firstByte == -1) return null
            header[0] = firstByte.toByte()
            try {
                input.readFully(header, 1, 8)
            } catch (_: EOFException) {
                return null
            }
        } else {
            try {
                input.readFully(header)
            } catch (_: EOFException) {
                return null
            }
        }
        val length = ((header[0].toInt() and 0xFF) shl 16) or
            ((header[1].toInt() and 0xFF) shl 8) or
            (header[2].toInt() and 0xFF)
        val type = header[3].toInt() and 0xFF
        val flags = header[4].toInt() and 0xFF
        val streamId = ((header[5].toInt() and 0x7F) shl 24) or
            ((header[6].toInt() and 0xFF) shl 16) or
            ((header[7].toInt() and 0xFF) shl 8) or
            (header[8].toInt() and 0xFF)
        if (length > 1_048_576) {
            throw IOException("Слишком большой HTTP/2 фрейм: $length Б")
        }
        val payload = ByteArray(length)
        if (length > 0) {
            input.readFully(payload)
        }
        lastFrameReceivedAtMs.set(System.currentTimeMillis())
        lastFrameReceivedElapsedMs.set(monotonicNowMs())
        return Frame(type, flags, streamId, payload)
    }

    private fun collectHeaderBlock(firstHeadersFrame: Frame): ByteArray {
        val out = ByteArrayOutputStream()
        var offset = 0
        var end = firstHeadersFrame.payload.size
        if ((firstHeadersFrame.flags and FLAG_PADDED) != 0 && end > 0) {
            val padLen = firstHeadersFrame.payload[0].toInt() and 0xFF
            offset += 1
            end = (end - padLen).coerceAtLeast(offset)
        }
        if ((firstHeadersFrame.flags and FLAG_PRIORITY) != 0 && end - offset >= 5) {
            offset += 5
        }
        if (end > offset) {
            out.write(firstHeadersFrame.payload, offset, end - offset)
        }
        var done = (firstHeadersFrame.flags and FLAG_END_HEADERS) != 0
        while (!done) {
            val cont = readFrame() ?: throw EOFException("Незавершённый блок CONTINUATION")
            if (cont.type != FRAME_CONTINUATION || cont.streamId != firstHeadersFrame.streamId) {
                throw IOException("Ожидался HTTP/2 CONTINUATION, получен тип ${cont.type}")
            }
            out.write(cont.payload)
            done = (cont.flags and FLAG_END_HEADERS) != 0
        }
        return out.toByteArray()
    }

    private fun stripDataPadding(frame: Frame): ByteArray {
        if ((frame.flags and FLAG_PADDED) == 0 || frame.payload.isEmpty()) return frame.payload
        val padLen = frame.payload[0].toInt() and 0xFF
        val end = (frame.payload.size - padLen).coerceAtLeast(1)
        return frame.payload.copyOfRange(1, end)
    }

    private fun applyPeerSettings(payload: ByteArray) {
        var i = 0
        while (i + 6 <= payload.size) {
            val id = ((payload[i].toInt() and 0xFF) shl 8) or (payload[i + 1].toInt() and 0xFF)
            val value = readInt32(payload, i + 2)
            when (id) {
                SETTING_INITIAL_WINDOW_SIZE -> {
                    val newWindow = value.toLong() and 0xFFFFFFFFL
                    if (newWindow <= 0x7FFFFFFFL) {
                        windowLock.withLock {
                            val delta = newWindow - peerInitialWindowSize
                            peerInitialWindowSize = newWindow
                            peerStreamSendWindow.addAndGet(delta)
                            windowCondition.signalAll()
                        }
                        if (asyncWriterActive.get()) signalWriter()
                    }
                }
                SETTING_MAX_FRAME_SIZE -> {
                    if (value in DEFAULT_MAX_FRAME_SIZE..16_777_215) {
                        peerMaxFrameSize = value
                    }
                }
                SETTING_ENABLE_CONNECT_PROTOCOL -> {
                    peerEnableConnectProtocol = (value == 1)
                }
            }
            i += 6
        }
    }

    private fun handleWindowUpdate(frame: Frame) {
        if (frame.payload.size < 4) return
        val inc = (readInt32(frame.payload, 0) and 0x7FFFFFFF).toLong()
        if (inc <= 0L) return
        windowLock.withLock {
            if (frame.streamId == 0) {
                peerConnectionSendWindow.addAndGet(inc)
            } else if (frame.streamId == TUNNEL_STREAM_ID) {
                peerStreamSendWindow.addAndGet(inc)
            }
            windowCondition.signalAll()
        }
        if (asyncWriterActive.get()) signalWriter()
    }

    private fun handlePing(frame: Frame) {
        if ((frame.flags and FLAG_ACK) != 0) {
            val nowWall = System.currentTimeMillis()
            val nowMono = monotonicNowMs()
            lastPingAckAtMs.set(nowWall)
            lastPingAckElapsedMs.set(nowMono)
            val sentMono = lastPingSentElapsedMs.get()
            if (sentMono > 0L && frame.payload.size == 8 && frame.payload.contentEquals(lastPingOpaque)) {
                lastPingRttMs.set((nowMono - sentMono).coerceAtLeast(1L))
            }
            return
        }
        val opaque = if (frame.payload.size == 8) frame.payload else frame.payload.copyOf(8)
        enqueueOrWriteControlFrame(FRAME_PING, FLAG_ACK, 0, opaque)
    }

    private fun sendSettingsAck() {
        enqueueOrWriteControlFrame(FRAME_SETTINGS, FLAG_ACK, 0, ByteArray(0))
    }

    private fun buildWindowUpdatePayload(increment: Int): ByteArray {
        val inc = increment and 0x7FFFFFFF
        return byteArrayOf(
            ((inc ushr 24) and 0x7F).toByte(),
            ((inc ushr 16) and 0xFF).toByte(),
            ((inc ushr 8) and 0xFF).toByte(),
            (inc and 0xFF).toByte()
        )
    }

    private fun writeWindowUpdateDirect(streamId: Int, increment: Int) {
        val payload = buildWindowUpdatePayload(increment)
        writeFrameDirect(FRAME_WINDOW_UPDATE, 0x00, streamId, payload, 0, payload.size)
    }

    private fun writeSetting(out: ByteArrayOutputStream, id: Int, value: Int) {
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readInt32(buf: ByteArray, offset: Int): Int {
        if (offset + 4 > buf.size) return 0
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    private fun buildGoAwayException(payload: ByteArray): Http2ResetException {
        val errorCode = readInt32(payload, 4)
        return Http2ResetException(errorCode = errorCode, message = describeGoAway(payload))
    }

    private fun describeGoAway(payload: ByteArray): String {
        val lastStream = readInt32(payload, 0) and 0x7FFFFFFF
        val errorCode = readInt32(payload, 4)
        val debug = if (payload.size > 8) {
            String(payload, 8, payload.size - 8, Charsets.UTF_8).take(120)
        } else ""
        return "HTTP/2 GOAWAY (${errorCodeName(errorCode)}, stream=$lastStream${if (debug.isNotBlank()) ", $debug" else ""})"
    }

    private fun errorCodeName(code: Int): String = when (code) {
        0x0 -> "NO_ERROR"
        0x1 -> "PROTOCOL_ERROR"
        0x2 -> "INTERNAL_ERROR"
        0x3 -> "FLOW_CONTROL_ERROR"
        0x4 -> "SETTINGS_TIMEOUT"
        0x5 -> "STREAM_CLOSED"
        0x6 -> "FRAME_SIZE_ERROR"
        0x7 -> "REFUSED_STREAM"
        0x8 -> "CANCEL"
        0x9 -> "COMPRESSION_ERROR"
        0xA -> "CONNECT_ERROR"
        0xB -> "ENHANCE_YOUR_CALM"
        0xC -> "INADEQUATE_SECURITY"
        0xD -> "HTTP_1_1_REQUIRED"
        else -> "ERROR_$code"
    }

    companion object {
        private val CLIENT_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII)

        private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

        const val TUNNEL_STREAM_ID = 1
        const val INITIAL_FLOW_CONTROL_WINDOW = 65_535
        const val LOCAL_WINDOW_SIZE = 16 * 1024 * 1024
        const val WINDOW_UPDATE_THRESHOLD = 262_144
        const val DEFAULT_MAX_FRAME_SIZE = 16_384
        const val MAX_COALESCE_FRAME_BYTES = 65_536
        const val IO_BUFFER_BYTES = 65_536
        const val OUTBOUND_DATA_QUEUE_CAPACITY = 512
        const val LOCAL_MAX_FRAME_SIZE = 65_536

        const val FRAME_DATA = 0x00
        const val FRAME_HEADERS = 0x01
        const val FRAME_RST_STREAM = 0x03
        const val FRAME_SETTINGS = 0x04
        const val FRAME_PING = 0x06
        const val FRAME_GOAWAY = 0x07
        const val FRAME_WINDOW_UPDATE = 0x08
        const val FRAME_CONTINUATION = 0x09

        const val FLAG_END_STREAM = 0x01
        const val FLAG_ACK = 0x01
        const val FLAG_END_HEADERS = 0x04
        const val FLAG_PADDED = 0x08
        const val FLAG_PRIORITY = 0x20

        const val SETTING_ENABLE_PUSH = 0x02
        const val SETTING_INITIAL_WINDOW_SIZE = 0x04
        const val SETTING_MAX_FRAME_SIZE = 0x05
        const val SETTING_ENABLE_CONNECT_PROTOCOL = 0x08

        fun encodeExtendedConnectHeaders(
            authority: String,
            path: String,
            proxyAuthorization: String? = null,
            authorization: String? = null,
            userAgent: String = "VbPN/1.0"
        ): ByteArray {
            val out = ByteArrayOutputStream(256)
            writeLiteralIndexedName(out, 2, "CONNECT", neverIndexed = false)
            writeLiteralNewName(out, ":protocol", "connect-ip", neverIndexed = false)
            out.write(0x87)
            writeLiteralIndexedName(out, 1, authority, neverIndexed = false)
            writeLiteralIndexedName(out, 4, path, neverIndexed = false)
            writeLiteralNewName(out, "capsule-protocol", "?1", neverIndexed = false)
            writeLiteralIndexedName(out, 58, userAgent, neverIndexed = false)
            if (!proxyAuthorization.isNullOrBlank()) {
                writeLiteralIndexedName(out, 49, proxyAuthorization, neverIndexed = true)
            }
            if (!authorization.isNullOrBlank()) {
                writeLiteralIndexedName(out, 23, authorization, neverIndexed = true)
            }
            return out.toByteArray()
        }

        private fun writeLiteralIndexedName(
            out: ByteArrayOutputStream,
            nameIndex: Int,
            value: String,
            neverIndexed: Boolean
        ) {
            val prefixByte = if (neverIndexed) 0x10 else 0x00
            writeHpackInt(out, nameIndex, 4, prefixByte)
            writeHpackString(out, value)
        }

        private fun writeLiteralNewName(
            out: ByteArrayOutputStream,
            name: String,
            value: String,
            neverIndexed: Boolean
        ) {
            out.write(if (neverIndexed) 0x10 else 0x00)
            writeHpackString(out, name)
            writeHpackString(out, value)
        }

        private fun writeHpackInt(out: ByteArrayOutputStream, value: Int, prefixBits: Int, prefixMask: Int) {
            val maxPrefix = (1 shl prefixBits) - 1
            if (value < maxPrefix) {
                out.write(prefixMask or value)
                return
            }
            out.write(prefixMask or maxPrefix)
            var rem = value - maxPrefix
            while (rem >= 128) {
                out.write((rem and 0x7F) or 0x80)
                rem = rem ushr 7
            }
            out.write(rem)
        }

        private fun writeHpackString(out: ByteArrayOutputStream, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            writeHpackInt(out, bytes.size, 7, 0x00)
            out.write(bytes)
        }
    }
}

class HpackDecoder(private var maxDynamicTableSize: Int = 4096) {
    private val dynamicTable = ArrayDeque<Pair<String, String>>()
    private var dynamicTableBytes = 0

    fun decode(block: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var pos = 0
        while (pos < block.size) {
            val b = block[pos].toInt() and 0xFF
            when {
                (b and 0x80) != 0 -> {
                    val (index, nextPos) = readInt(block, pos, 7)
                    pos = nextPos
                    val (name, value) = resolveEntry(index)
                    result[name] = value
                }
                (b and 0xC0) == 0x40 -> {
                    val (nameIdx, afterIdx) = readInt(block, pos, 6)
                    val (name, afterName) = if (nameIdx == 0) {
                        readString(block, afterIdx)
                    } else {
                        resolveEntry(nameIdx).first to afterIdx
                    }
                    val (value, afterVal) = readString(block, afterName)
                    pos = afterVal
                    addDynamic(name, value)
                    result[name] = value
                }
                (b and 0xE0) == 0x20 -> {
                    val (newMax, nextPos) = readInt(block, pos, 5)
                    pos = nextPos
                    maxDynamicTableSize = newMax
                    evictDynamic()
                }
                else -> {
                    val (nameIdx, afterIdx) = readInt(block, pos, 4)
                    val (name, afterName) = if (nameIdx == 0) {
                        readString(block, afterIdx)
                    } else {
                        resolveEntry(nameIdx).first to afterIdx
                    }
                    val (value, afterVal) = readString(block, afterName)
                    pos = afterVal
                    result[name] = value
                }
            }
        }
        return result
    }

    private fun resolveEntry(index: Int): Pair<String, String> {
        if (index in 1..STATIC_TABLE.size) return STATIC_TABLE[index - 1]
        val dynIdx = index - STATIC_TABLE.size - 1
        return if (dynIdx in dynamicTable.indices) dynamicTable[dynIdx] else ("" to "")
    }

    private fun addDynamic(name: String, value: String) {
        val entrySize = name.length + value.length + 32
        if (entrySize > maxDynamicTableSize) {
            dynamicTable.clear()
            dynamicTableBytes = 0
            return
        }
        dynamicTable.addFirst(name to value)
        dynamicTableBytes += entrySize
        evictDynamic()
    }

    private fun evictDynamic() {
        while (dynamicTableBytes > maxDynamicTableSize && dynamicTable.isNotEmpty()) {
            val removed = dynamicTable.removeLast()
            dynamicTableBytes -= (removed.first.length + removed.second.length + 32)
        }
    }

    private fun readInt(buf: ByteArray, start: Int, prefixBits: Int): Pair<Int, Int> {
        val mask = (1 shl prefixBits) - 1
        var value = (buf[start].toInt() and mask)
        var pos = start + 1
        if (value < mask) return value to pos
        var shift = 0
        while (pos < buf.size) {
            val b = buf[pos++].toInt() and 0xFF
            value += (b and 0x7F) shl shift
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return value to pos
    }

    private fun readString(buf: ByteArray, start: Int): Pair<String, Int> {
        val huffman = (buf[start].toInt() and 0x80) != 0
        val (len, dataStart) = readInt(buf, start, 7)
        val end = (dataStart + len).coerceAtMost(buf.size)
        val raw = buf.copyOfRange(dataStart, end)
        val decoded = if (huffman) HpackHuffman.decode(raw) else raw
        return String(decoded, Charsets.UTF_8) to end
    }

    companion object {
        private val STATIC_TABLE: List<Pair<String, String>> = listOf(
            ":authority" to "", ":method" to "GET", ":method" to "POST", ":path" to "/",
            ":path" to "/index.html", ":scheme" to "http", ":scheme" to "https", ":status" to "200",
            ":status" to "204", ":status" to "206", ":status" to "304", ":status" to "400",
            ":status" to "404", ":status" to "500", "accept-charset" to "", "accept-encoding" to "gzip, deflate",
            "accept-language" to "", "accept-ranges" to "", "accept" to "", "access-control-allow-origin" to "",
            "age" to "", "allow" to "", "authorization" to "", "cache-control" to "",
            "content-disposition" to "", "content-encoding" to "", "content-language" to "", "content-length" to "",
            "content-location" to "", "content-range" to "", "content-type" to "", "cookie" to "",
            "date" to "", "etag" to "", "expect" to "", "expires" to "",
            "from" to "", "host" to "", "if-match" to "", "if-modified-since" to "",
            "if-none-match" to "", "if-range" to "", "if-unmodified-since" to "", "last-modified" to "",
            "link" to "", "location" to "", "max-forwards" to "", "proxy-authenticate" to "",
            "proxy-authorization" to "", "range" to "", "referer" to "", "refresh" to "",
            "retry-after" to "", "server" to "", "set-cookie" to "", "strict-transport-security" to "",
            "transfer-encoding" to "", "user-agent" to "", "vary" to "", "via" to "",
            "www-authenticate" to ""
        )
    }
}

internal object HpackHuffman {
    private class Node {
        var left: Node? = null
        var right: Node? = null
        var symbol: Int = -1
    }

    private val CODES = intArrayOf(
        0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
        0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
        0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
        0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
        0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
        0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
        0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
        0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
        0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
        0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
        0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
        0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
        0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
        0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
        0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
        0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
        0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
        0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
        0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3,
        0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5, 0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef,
        0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde,
        0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0, 0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec,
        0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2, 0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef,
        0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4, 0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1,
        0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1, 0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec,
        0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde, 0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed,
        0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0, 0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2,
        0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9, 0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5,
        0xfffec, 0xfffff3, 0xfffed, 0x1fffe6, 0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3,
        0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef, 0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4,
        0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed, 0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea,
        0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed, 0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee
    )

    private val LENGTHS = byteArrayOf(
        13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
        28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
        5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
        13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
        7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
        15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
        6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
        20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
        24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
        22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
        21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
        26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
        19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
        20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
        26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26
    )

    private val root: Node by lazy {
        val r = Node()
        for (sym in CODES.indices) {
            val code = CODES[sym]
            val len = LENGTHS[sym].toInt()
            var cur = r
            for (bit in len - 1 downTo 0) {
                val isOne = ((code ushr bit) and 1) == 1
                cur = if (isOne) {
                    cur.right ?: Node().also { cur.right = it }
                } else {
                    cur.left ?: Node().also { cur.left = it }
                }
            }
            cur.symbol = sym
        }
        r
    }

    fun decode(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size * 2)
        var node = root
        for (byte in input) {
            val v = byte.toInt() and 0xFF
            for (bit in 7 downTo 0) {
                val isOne = ((v ushr bit) and 1) == 1
                node = (if (isOne) node.right else node.left) ?: return out.toByteArray()
                if (node.symbol >= 0) {
                    out.write(node.symbol)
                    node = root
                }
            }
        }
        return out.toByteArray()
    }
}
