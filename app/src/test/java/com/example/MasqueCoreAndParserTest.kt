package com.example

import com.example.core.Rfc9484Codec
import com.example.data.model.IntervalSource
import com.example.data.subscription.MasqueConfigParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MasqueCoreAndParserTest {

    @Test
    fun `parses server profile-update-interval header and base64 masque uri`() {
        val rawUri = "masque://tok123@vpn.example.com:443?sni=edge.example.com&transport=quic&mtu=1360#Frankfurt%20H3"
        val b64Body = Base64.getEncoder().encodeToString(rawUri.toByteArray(Charsets.UTF_8))

        val parsed = MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://sub.example.com:2096/sub/demo",
            headers = mapOf(
                "profile-update-interval" to "6",
                "profile-title" to "MASQUE Prod",
                "subscription-userinfo" to "upload=100; download=200; total=1000; expire=1900000000"
            ),
            rawBody = b64Body,
            subscriptionId = 1L
        )

        assertEquals("MASQUE Prod", parsed.title)
        assertEquals(360, parsed.intervalMinutes)
        assertEquals(IntervalSource.HTTP_HEADER, parsed.intervalSource)
        assertEquals(1000L, parsed.userInfo?.totalBytes)
        assertEquals(1, parsed.profiles.size)

        val node = parsed.profiles.first()
        assertEquals("Frankfurt H3", node.name)
        assertEquals("vpn.example.com", node.serverHost)
        assertEquals(443, node.serverPort)
        assertEquals("edge.example.com", node.sni)
        assertEquals(1360, node.mtu)
        assertEquals("quic", node.transport)
    }

    @Test
    fun `parses interval from subscription url query when header absent`() {
        val jsonBody = """
            {
              "name": "SelfHosted MASQUE",
              "server": "masque.example.org",
              "port": 443,
              "sni": "masque.example.org",
              "transport": "auto",
              "mtu": 1340
            }
        """.trimIndent()

        val parsed = MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://sub.example.org/sub/abc?interval=45m",
            headers = emptyMap(),
            rawBody = jsonBody,
            subscriptionId = 2L
        )

        assertEquals(45, parsed.intervalMinutes)
        assertEquals(IntervalSource.URL_PARAM, parsed.intervalSource)
        assertEquals(1, parsed.profiles.size)
        assertEquals("SelfHosted MASQUE", parsed.profiles.first().name)
    }

    @Test
    fun `encodes and decodes RFC 9484 CONNECT-IP datagram capsule`() {
        val fakeIpv4Packet = ByteArray(28) { idx -> (idx + 1).toByte() }
        val encoded = Rfc9484Codec.encodeIpDatagramCapsule(fakeIpv4Packet, fakeIpv4Packet.size)
        val capsule = Rfc9484Codec.readCapsule(ByteArrayInputStream(encoded))

        assertNotNull(capsule)
        assertEquals(Rfc9484Codec.CAPSULE_DATAGRAM, capsule!!.type)
        val extracted = Rfc9484Codec.extractIpPacketFromDatagramCapsule(capsule)
        assertNotNull(extracted)
        assertArrayEquals(fakeIpv4Packet, extracted)
    }
}
