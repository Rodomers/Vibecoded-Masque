package com.example.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress

/**
 * RFC 9297 / RFC 9484 (CONNECT-IP) QUIC Variable-Length Integer & Capsule framing codec.
 * Supports HTTP Datagram (Context ID = 0) and CONNECT-IP control capsules:
 * - DATAGRAM (0x00)
 * - ADDRESS_ASSIGN (0x01)
 * - ADDRESS_REQUEST (0x02)
 * - ROUTE_ADVERTISEMENT (0x03)
 */
object Rfc9484Codec {
    const val CAPSULE_DATAGRAM: Long = 0x00L
    const val CAPSULE_ADDRESS_ASSIGN: Long = 0x01L
    const val CAPSULE_ADDRESS_REQUEST: Long = 0x02L
    const val CAPSULE_ROUTE_ADVERTISEMENT: Long = 0x03L

    data class Capsule(val type: Long, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Capsule) return false
            return type == other.type && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = 31 * type.hashCode() + payload.contentHashCode()
    }

    data class AssignedIpAddress(
        val requestId: Long,
        val ipVersion: Int,
        val address: String,
        val prefixLength: Int
    ) {
        fun toCidr(): String = "$address/$prefixLength"
    }

    data class IpRouteRange(
        val ipVersion: Int,
        val startIp: String,
        val endIp: String,
        val ipProtocol: Int
    )

    fun encodeVarInt(value: Long): ByteArray {
        require(value in 0L..4611686018427387903L) { "VarInt out of range: $value" }
        return when {
            value < 64L -> byteArrayOf(value.toByte())
            value < 16384L -> byteArrayOf(
                (0x40 or ((value shr 8) and 0x3F).toInt()).toByte(),
                (value and 0xFF).toByte()
            )
            value < 1073741824L -> byteArrayOf(
                (0x80 or ((value shr 24) and 0x3F).toInt()).toByte(),
                ((value shr 16) and 0xFF).toByte(),
                ((value shr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
            else -> byteArrayOf(
                (0xC0 or ((value shr 56) and 0x3F).toInt()).toByte(),
                ((value shr 48) and 0xFF).toByte(),
                ((value shr 40) and 0xFF).toByte(),
                ((value shr 32) and 0xFF).toByte(),
                ((value shr 24) and 0xFF).toByte(),
                ((value shr 16) and 0xFF).toByte(),
                ((value shr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
        }
    }

    fun readVarInt(input: InputStream): Long? {
        val first = input.read()
        if (first == -1) return null
        val prefix = (first and 0xC0) shr 6
        val length = 1 shl prefix
        var value = (first and 0x3F).toLong()
        for (i in 1 until length) {
            val next = input.read()
            if (next == -1) return null
            value = (value shl 8) or (next and 0xFF).toLong()
        }
        return value
    }

    fun decodeVarInt(bytes: ByteArray, offset: Int, limit: Int = bytes.size): Pair<Long, Int>? {
        if (offset >= limit) return null
        val first = bytes[offset].toInt() and 0xFF
        val length = 1 shl ((first and 0xC0) shr 6)
        if (offset + length > limit) return null
        var value = (first and 0x3F).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF).toLong()
        }
        return value to (offset + length)
    }

    fun encodeIpDatagramCapsule(ipPacket: ByteArray, length: Int): ByteArray {
        val payloadLen = length + 1L
        val lenBytes = encodeVarInt(payloadLen)
        val total = 1 + lenBytes.size + 1 + length
        val out = ByteArray(total)
        out[0] = 0x00 // CAPSULE_DATAGRAM = 0x00 (1-byte varint)
        System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
        out[1 + lenBytes.size] = 0x00 // Context ID = 0
        System.arraycopy(ipPacket, 0, out, 2 + lenBytes.size, length)
        return out
    }

    fun encodeAddressRequestCapsule(
        requestId: Long = 1L,
        ipAddress: String = "0.0.0.0",
        prefixLength: Int = 32
    ): ByteArray {
        val rawAddr = InetAddress.getByName(ipAddress).address
        val ipVersion = if (rawAddr.size == 16) 6 else 4
        val payload = ByteArrayOutputStream(24).apply {
            write(encodeVarInt(requestId))
            write(ipVersion)
            write(rawAddr)
            write(prefixLength and 0xFF)
        }.toByteArray()

        return ByteArrayOutputStream(payload.size + 8).apply {
            write(encodeVarInt(CAPSULE_ADDRESS_REQUEST))
            write(encodeVarInt(payload.size.toLong()))
            write(payload)
        }.toByteArray()
    }

    fun parseAddressAssignCapsule(payload: ByteArray): List<AssignedIpAddress> {
        val result = mutableListOf<AssignedIpAddress>()
        val input = ByteArrayInputStream(payload)
        while (input.available() > 0) {
            val requestId = readVarInt(input) ?: break
            val version = input.read()
            if (version != 4 && version != 6) break
            val addrLen = if (version == 4) 4 else 16
            val addrBytes = ByteArray(addrLen)
            if (input.read(addrBytes) != addrLen) break
            val prefix = input.read()
            if (prefix < 0) break
            val ip = runCatching { InetAddress.getByAddress(addrBytes).hostAddress }.getOrNull() ?: break
            result.add(
                AssignedIpAddress(
                    requestId = requestId,
                    ipVersion = version,
                    address = ip,
                    prefixLength = prefix
                )
            )
        }
        return result
    }

    fun parseRouteAdvertisementCapsule(payload: ByteArray): List<IpRouteRange> {
        val result = mutableListOf<IpRouteRange>()
        val input = ByteArrayInputStream(payload)
        while (input.available() > 0) {
            val version = input.read()
            if (version != 4 && version != 6) break
            val addrLen = if (version == 4) 4 else 16
            val startBytes = ByteArray(addrLen)
            val endBytes = ByteArray(addrLen)
            if (input.read(startBytes) != addrLen) break
            if (input.read(endBytes) != addrLen) break
            val proto = input.read()
            if (proto < 0) break
            val startIp = runCatching { InetAddress.getByAddress(startBytes).hostAddress }.getOrNull() ?: break
            val endIp = runCatching { InetAddress.getByAddress(endBytes).hostAddress }.getOrNull() ?: break
            result.add(IpRouteRange(version, startIp, endIp, proto))
        }
        return result
    }

    fun readCapsule(input: InputStream, maxPayloadBytes: Int = 65536): Capsule? {
        val type = readVarInt(input) ?: return null
        val length = readVarInt(input) ?: return null
        if (length < 0L || length > maxPayloadBytes) return null
        val buf = ByteArray(length.toInt())
        var offset = 0
        while (offset < buf.size) {
            val read = input.read(buf, offset, buf.size - offset)
            if (read == -1) return null
            offset += read
        }
        return Capsule(type = type, payload = buf)
    }

    fun extractIpPacketFromDatagramCapsule(capsule: Capsule): ByteArray? {
        if (capsule.type != CAPSULE_DATAGRAM || capsule.payload.size < 21) return null
        val decoded = decodeVarInt(capsule.payload, 0) ?: return null
        if (decoded.first != 0L) return null
        val ipStart = decoded.second
        val ipLen = capsule.payload.size - ipStart
        if (ipLen < 20) return null
        val versionNibble = (capsule.payload[ipStart].toInt() ushr 4) and 0x0F
        if (versionNibble == 6 && ipLen < 40) return null
        return capsule.payload.copyOfRange(ipStart, capsule.payload.size)
    }

    class CapsuleStreamDecoder(private val maxPayloadBytes: Int = 65536) {
        private var buffer = ByteArray(4096)
        private var size = 0

        fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<Capsule> {
            if (length <= 0) return emptyList()
            ensureCapacity(size + length)
            System.arraycopy(chunk, offset, buffer, size, length)
            size += length

            val capsules = mutableListOf<Capsule>()
            var pos = 0
            while (pos < size) {
                val typeDec = decodeVarInt(buffer, pos, size) ?: break
                val lenDec = decodeVarInt(buffer, typeDec.second, size) ?: break
                val payloadLenLong = lenDec.first
                if (payloadLenLong < 0L || payloadLenLong > maxPayloadBytes) {
                    size = 0
                    maybeShrinkBuffer()
                    return capsules
                }
                val payloadLen = payloadLenLong.toInt()
                val payloadStart = lenDec.second
                val payloadEnd = payloadStart + payloadLen
                if (payloadEnd > size) break

                capsules.add(
                    Capsule(
                        type = typeDec.first,
                        payload = buffer.copyOfRange(payloadStart, payloadEnd)
                    )
                )
                pos = payloadEnd
            }

            if (pos > 0) {
                val remaining = size - pos
                if (remaining > 0) {
                    System.arraycopy(buffer, pos, buffer, 0, remaining)
                }
                size = remaining
                if (size == 0) {
                    maybeShrinkBuffer()
                }
            }
            return capsules
        }

        private fun ensureCapacity(needed: Int) {
            if (needed <= buffer.size) return
            var newCap = buffer.size * 2
            while (newCap < needed) newCap *= 2
            buffer = buffer.copyOf(newCap)
        }

        private fun maybeShrinkBuffer() {
            if (buffer.size > 65_536) {
                buffer = ByteArray(8192)
            }
        }
    }
}
