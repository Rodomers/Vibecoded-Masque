package com.example.core

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * RFC 9297 / RFC 9484 (CONNECT-IP) QUIC Variable-Length Integer & Capsule framing codec.
 * Supports HTTP Datagram (Context ID = 0) and CONNECT-IP control capsules:
 * - ADDRESS_ASSIGN (0x01)
 * - ADDRESS_REQUEST (0x02)
 * - ROUTE_ADVERTISEMENT (0x03)
 */
object Rfc9484Codec {
    const val CAPSULE_DATAGRAM: Long = 0x00L
    const val CAPSULE_ADDRESS_ASSIGN: Long = 0x01L
    const val CAPSULE_ADDRESS_REQUEST: Long = 0x02L
    const val CAPSULE_ROUTE_ADVERTISEMENT: Long = 0x03L

    data class Capsule(val type: Long, val payload: ByteArray)

    fun encodeVarInt(value: Long): ByteArray {
        require(value >= 0L && value <= 4611686018427387903L) { "VarInt out of range: $value" }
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

    /**
     * Encapsulates a raw IP packet as an RFC 9484 Section 6 CONNECT-IP DATAGRAM capsule
     * (Capsule Type = 0x00, Context ID = 0x00, followed by raw IP packet bytes).
     */
    fun encodeIpDatagramCapsule(ipPacket: ByteArray, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length + 8)
        out.write(encodeVarInt(CAPSULE_DATAGRAM))
        // Payload length = 1 byte Context ID (0x00) + raw IP packet length
        out.write(encodeVarInt((length + 1).toLong()))
        out.write(0x00) // Context ID = 0 (uncompressed IP packet)
        out.write(ipPacket, 0, length)
        return out.toByteArray()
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
        // Context ID 0x00 indicates uncompressed IPv4/IPv6 payload
        if (capsule.payload[0] != 0.toByte()) return null
        return capsule.payload.copyOfRange(1, capsule.payload.size)
    }
}
