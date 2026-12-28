package com.example

import com.example.core.HpackDecoder
import com.example.core.Http2MasqueTransport
import com.example.core.Rfc9484Codec
import com.example.data.model.IntervalSource
import com.example.data.subscription.MasqueConfigParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.util.Base64
import kotlin.concurrent.thread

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
    fun `encodes and decodes RFC 9484 CONNECT-IP datagram and control capsules`() {
        val fakeIpv4Packet = ByteArray(28) { idx -> (idx + 1).toByte() }
        val encoded = Rfc9484Codec.encodeIpDatagramCapsule(fakeIpv4Packet, fakeIpv4Packet.size)
        val capsule = Rfc9484Codec.readCapsule(ByteArrayInputStream(encoded))

        assertNotNull(capsule)
        assertEquals(Rfc9484Codec.CAPSULE_DATAGRAM, capsule!!.type)
        val extracted = Rfc9484Codec.extractIpPacketFromDatagramCapsule(capsule)
        assertNotNull(extracted)
        assertArrayEquals(fakeIpv4Packet, extracted)

        // Test ADDRESS_ASSIGN parsing (IPv4 10.66.0.2/32)
        val assignPayload = ByteArrayOutputStream().apply {
            write(Rfc9484Codec.encodeVarInt(1L))
            write(4)
            write(InetAddress.getByName("10.66.0.2").address)
            write(32)
        }.toByteArray()
        val assigned = Rfc9484Codec.parseAddressAssignCapsule(assignPayload)
        assertEquals(1, assigned.size)
        assertEquals("10.66.0.2/32", assigned.first().toCidr())

        // Test streaming CapsuleStreamDecoder with fragmented chunks
        val reqCapsule = Rfc9484Codec.encodeAddressRequestCapsule(1L, "0.0.0.0", 32)
        val combined = reqCapsule + encoded
        val decoder = Rfc9484Codec.CapsuleStreamDecoder()
        val part1 = decoder.feed(combined, 0, 5)
        val part2 = decoder.feed(combined, 5, combined.size - 5)
        val all = part1 + part2
        assertEquals(2, all.size)
        assertEquals(Rfc9484Codec.CAPSULE_ADDRESS_REQUEST, all[0].type)
        assertEquals(Rfc9484Codec.CAPSULE_DATAGRAM, all[1].type)
        assertArrayEquals(fakeIpv4Packet, Rfc9484Codec.extractIpPacketFromDatagramCapsule(all[1]))
    }

    @Test
    fun `extracts masque outbound with h2 h3 alpn from xray json array subscription`() {
        val xrayJsonArray = """
            [
              {
                "dns": {
                  "servers": [
                    { "address": "8.8.8.8", "skipFallback": false }
                  ]
                },
                "outbounds": [
                  {
                    "protocol": "vless",
                    "tag": "proxy",
                    "settings": { "address": "vpn.example.com", "port": 8443 }
                  },
                  { "protocol": "freedom", "tag": "direct" }
                ],
                "remarks": "websocket-test"
              },
              {
                "dns": {
                  "servers": [
                    { "address": "8.8.8.8", "skipFallback": false }
                  ]
                },
                "outbounds": [
                  {
                    "protocol": "masque",
                    "tag": "proxy",
                    "streamSettings": {
                      "masqueSettings": {
                        "pass": "sample_pass_123",
                        "path": "/.well-known/masque/ip/*/*/",
                        "user": "demo_user"
                      },
                      "network": "masque",
                      "security": "tls",
                      "tlsSettings": {
                        "alpn": ["h2", "h3"],
                        "fingerprint": "random",
                        "serverName": "edge.example.com"
                      }
                    },
                    "settings": {
                      "address": "vpn.example.com",
                      "port": 25538
                    }
                  },
                  { "protocol": "freedom", "tag": "direct" },
                  { "protocol": "blackhole", "tag": "block" }
                ],
                "remarks": "masque"
              }
            ]
        """.trimIndent()

        val parsed = MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://sub.example.com:2096/json/demo",
            headers = mapOf("profile-update-interval" to "12"),
            rawBody = xrayJsonArray,
            subscriptionId = 5L
        )

        assertEquals(720, parsed.intervalMinutes)
        assertEquals(IntervalSource.HTTP_HEADER, parsed.intervalSource)
        assertEquals(2, parsed.profiles.size)

        val vlessNode = parsed.profiles.first { it.vpnProtocol == com.example.data.model.VpnProtocol.VLESS }
        assertEquals("websocket-test", vlessNode.name)
        assertEquals("vpn.example.com", vlessNode.serverHost)
        assertEquals(8443, vlessNode.serverPort)

        val node = parsed.profiles.first { it.vpnProtocol == com.example.data.model.VpnProtocol.MASQUE }
        assertEquals("masque", node.name)
        assertEquals("vpn.example.com", node.serverHost)
        assertEquals(25538, node.serverPort)
        assertEquals("edge.example.com", node.sni)
        assertEquals("/.well-known/masque/ip/*/*/", node.connectIpPath)
        assertEquals("demo_user", node.authUsername)
        assertEquals("sample_pass_123", node.authToken)
        assertEquals("h2, h3", node.alpn)
        assertEquals("auto", node.transport)
        assertEquals("8.8.8.8", node.dnsServers)
    }

    @Test
    fun `performs HTTP2 RFC 8441 Extended CONNECT-IP handshake and exchanges capsules`() {
        val clientToServerIn = PipedInputStream(65536)
        val clientToServerOut = PipedOutputStream(clientToServerIn)
        val serverToClientIn = PipedInputStream(65536)
        val serverToClientOut = PipedOutputStream(serverToClientIn)

        var receivedHeaders: Map<String, String> = emptyMap()
        var receivedClientCapsule: Rfc9484Codec.Capsule? = null

        val serverThread = thread(start = true) {
            val sIn = DataInputStream(clientToServerIn)
            // 1. Verify HTTP/2 client preface
            val preface = ByteArray(24)
            sIn.readFully(preface)
            assertEquals("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", String(preface, Charsets.US_ASCII))

            // 2. Send server SETTINGS advertising ENABLE_CONNECT_PROTOCOL = 1
            val serverSettings = byteArrayOf(0x00, 0x08, 0x00, 0x00, 0x00, 0x01)
            writeRawH2Frame(serverToClientOut, Http2MasqueTransport.FRAME_SETTINGS, 0, 0, serverSettings)
            serverToClientOut.flush()

            // 3. Read frames until Extended CONNECT HEADERS on stream 1
            val serverHpack = HpackDecoder()
            while (true) {
                val (type, flags, streamId, payload) = readRawH2Frame(sIn)
                if (type == Http2MasqueTransport.FRAME_SETTINGS && (flags and Http2MasqueTransport.FLAG_ACK) == 0) {
                    writeRawH2Frame(serverToClientOut, Http2MasqueTransport.FRAME_SETTINGS, Http2MasqueTransport.FLAG_ACK, 0, ByteArray(0))
                    serverToClientOut.flush()
                } else if (type == Http2MasqueTransport.FRAME_HEADERS && streamId == 1) {
                    receivedHeaders = serverHpack.decode(payload)
                    // Reply with :status = 200 (HPACK static index 8 -> 0x88) + capsule-protocol: ?1
                    val respHeaderBlock = ByteArrayOutputStream().apply {
                        write(0x88) // :status 200
                        write(0x00)
                        val name = "capsule-protocol".toByteArray()
                        write(name.size); write(name)
                        val value = "?1".toByteArray()
                        write(value.size); write(value)
                    }.toByteArray()
                    writeRawH2Frame(
                        serverToClientOut,
                        Http2MasqueTransport.FRAME_HEADERS,
                        Http2MasqueTransport.FLAG_END_HEADERS,
                        1,
                        respHeaderBlock
                    )
                    // Send ADDRESS_ASSIGN capsule (10.77.0.5/32) in DATA frame on stream 1
                    val assignPayload = ByteArrayOutputStream().apply {
                        write(Rfc9484Codec.encodeVarInt(0L))
                        write(4)
                        write(InetAddress.getByName("10.77.0.5").address)
                        write(32)
                    }.toByteArray()
                    val assignCapsule = ByteArrayOutputStream().apply {
                        write(Rfc9484Codec.encodeVarInt(Rfc9484Codec.CAPSULE_ADDRESS_ASSIGN))
                        write(Rfc9484Codec.encodeVarInt(assignPayload.size.toLong()))
                        write(assignPayload)
                    }.toByteArray()
                    writeRawH2Frame(serverToClientOut, Http2MasqueTransport.FRAME_DATA, 0, 1, assignCapsule)
                    serverToClientOut.flush()
                    break
                }
            }

            // 4. Read client's DATAGRAM capsule on stream 1
            while (true) {
                val (type, _, streamId, payload) = readRawH2Frame(sIn)
                if (type == Http2MasqueTransport.FRAME_DATA && streamId == 1) {
                    receivedClientCapsule = Rfc9484Codec.readCapsule(ByteArrayInputStream(payload))
                    break
                }
            }
        }

        val h2 = Http2MasqueTransport(serverToClientIn, clientToServerOut)
        h2.performHandshake()
        assertTrue(h2.peerEnableConnectProtocol)

        val resp = h2.openConnectIpStream(
            authority = "edge.example.com:25538",
            path = "/.well-known/masque/ip/*/*/",
            proxyAuthorization = "Basic ZGVtbzpwYXNz",
            authorization = "Basic ZGVtbzpwYXNz"
        )
        assertEquals(200, resp.statusCode)
        assertEquals("?1", resp.headers["capsule-protocol"])

        val serverData = h2.readNextTunnelData()
        assertNotNull(serverData)
        val decoder = Rfc9484Codec.CapsuleStreamDecoder()
        val capsules = decoder.feed(serverData!!)
        assertEquals(1, capsules.size)
        assertEquals(Rfc9484Codec.CAPSULE_ADDRESS_ASSIGN, capsules.first().type)
        val assigned = Rfc9484Codec.parseAddressAssignCapsule(capsules.first().payload)
        assertEquals("10.77.0.5/32", assigned.first().toCidr())

        val testIpPacket = ByteArray(24) { (it + 10).toByte() }
        h2.sendTunnelData(Rfc9484Codec.encodeIpDatagramCapsule(testIpPacket, testIpPacket.size))

        serverThread.join(5000)

        assertEquals("CONNECT", receivedHeaders[":method"])
        assertEquals("connect-ip", receivedHeaders[":protocol"])
        assertEquals("https", receivedHeaders[":scheme"])
        assertEquals("edge.example.com:25538", receivedHeaders[":authority"])
        assertEquals("/.well-known/masque/ip/*/*/", receivedHeaders[":path"])
        assertEquals("?1", receivedHeaders["capsule-protocol"])
        assertEquals("Basic ZGVtbzpwYXNz", receivedHeaders["proxy-authorization"])
        assertNotNull(receivedClientCapsule)
        assertArrayEquals(testIpPacket, Rfc9484Codec.extractIpPacketFromDatagramCapsule(receivedClientCapsule!!))
    }

    @Test
    fun `parses and exports split tunnel app lists for v2rayNG, Happ, Hiddify, Incy, and sing-box`() {
        // 1. v2rayNG / NekoBox / Incy plain newline list
        val v2rayNgText = """
            # mode=bypass
            com.google.android.youtube
            org.telegram.messenger
            ru.sberbankmobile
            invalid-token
        """.trimIndent()
        val parsedTxt = com.example.data.subscription.SplitTunnelListCodec.parseAppList(v2rayNgText)
        assertEquals(
            listOf("com.google.android.youtube", "org.telegram.messenger", "ru.sberbankmobile"),
            parsedTxt.packages
        )
        assertEquals(com.example.data.model.SplitTunnelMode.BYPASS, parsedTxt.detectedMode)

        // 2. Happ / Xray JSON routing rule
        val happJson = """
            {
              "routing": {
                "rules": [
                  {
                    "outboundTag": "direct",
                    "package_name": ["ru.ozon.app.android", "com.vkontakte.android"]
                  }
                ]
              }
            }
        """.trimIndent()
        val parsedHapp = com.example.data.subscription.SplitTunnelListCodec.parseAppList(happJson)
        assertEquals(listOf("ru.ozon.app.android", "com.vkontakte.android"), parsedHapp.packages)
        assertEquals(com.example.data.model.SplitTunnelMode.BYPASS, parsedHapp.detectedMode)

        // 3. Hiddify / sing-box JSON include_package
        val singBoxJson = """
            {
              "inbounds": [
                {
                  "type": "tun",
                  "include_package": ["com.google.android.youtube", "com.discord"]
                }
              ]
            }
        """.trimIndent()
        val parsedSingBox = com.example.data.subscription.SplitTunnelListCodec.parseAppList(singBoxJson)
        assertEquals(listOf("com.google.android.youtube", "com.discord"), parsedSingBox.packages)
        assertEquals(com.example.data.model.SplitTunnelMode.INCLUDE, parsedSingBox.detectedMode)

        // 4. Round-trip TXT and JSON export
        val exportedTxt = com.example.data.subscription.SplitTunnelListCodec.exportAsPlainText(parsedSingBox.packages)
        assertEquals("com.discord\ncom.google.android.youtube", exportedTxt)

        val exportedJson = com.example.data.subscription.SplitTunnelListCodec.exportAsJson(
            com.example.data.model.SplitTunnelMode.INCLUDE,
            parsedSingBox.packages
        )
        val reparsedJson = com.example.data.subscription.SplitTunnelListCodec.parseAppList(exportedJson)
        assertEquals(listOf("com.discord", "com.google.android.youtube"), reparsedJson.packages)
        assertEquals(com.example.data.model.SplitTunnelMode.INCLUDE, reparsedJson.detectedMode)
    }

    @Test
    fun `detects outdated core and app releases via SemVerComparator and normalizes GitHub repo`() {
        assertTrue(com.example.updater.SemVerComparator.isNewer("v2.4.0", "v2.3.0"))
        assertTrue(com.example.updater.SemVerComparator.isNewer("v1.0.1", "1.0"))
        assertTrue(com.example.updater.SemVerComparator.isNewer("v2.3.0", "v2.3.0-beta1"))
        assertEquals(false, com.example.updater.SemVerComparator.isNewer("v2.3.0", "v2.3.0"))
        assertEquals(false, com.example.updater.SemVerComparator.isNewer("v2.2.9", "v2.3.0"))
        assertEquals(false, com.example.updater.SemVerComparator.isNewer("branch:main", "v2.3.0"))

        val updater = com.example.updater.GitHubAppUpdater()
        assertEquals("Next1971/masque-vpn", updater.normalizeRepo("https://github.com/Next1971/masque-vpn/"))
        assertEquals("owner/my-app", updater.normalizeRepo("owner/my-app.git"))
    }

    @Test
    fun `parses base64 3x-ui sub bundle with all open-source protocols and builds runtime configs`() {
        val vmessJson = """
            {"v":"2","ps":"NL VMess","add":"vmess.example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","scy":"auto","net":"ws","type":"none","host":"cdn.example.com","path":"/ws","tls":"tls","sni":"cdn.example.com"}
        """.trimIndent()
        val vmessUri = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.toByteArray(Charsets.UTF_8))
        val ssCreds = Base64.getEncoder().encodeToString("chacha20-ietf-poly1305:secretpass".toByteArray(Charsets.UTF_8))

        val subText = listOf(
            "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@vless.example.com:443?type=tcp&security=reality&pbk=PUBKEY123&fp=chrome&sni=www.microsoft.com&sid=abcd12&flow=xtls-rprx-vision#DE%20Reality",
            vmessUri,
            "trojan://trojanPass99@tr.example.com:443?security=tls&sni=tr.example.com&type=grpc&serviceName=trsvc#FI%20Trojan",
            "ss://$ssCreds@ss.example.com:8388#SG%20Shadowsocks",
            "hy2://hy2pass@hy2.example.com:8443?sni=hy2.example.com&obfs=salamander&obfs-password=obfspw#US%20Hysteria2",
            "tuic://12345678-1234-1234-1234-1234567890ab:tuicpass@tuic.example.com:443?sni=tuic.example.com&alpn=h3&congestion_control=bbr#JP%20TUIC",
            "wireguard://privKeyBase64@wg.example.com:51820?publickey=pubKeyBase64&address=10.66.0.2/32&mtu=1280#SE%20WireGuard",
            "masque://u1:p1@mq.example.com:443?sni=mq.example.com#NL%20MASQUE"
        ).joinToString("\n")

        val b64Payload = Base64.getEncoder().encodeToString(subText.toByteArray(Charsets.UTF_8))
        val parsed = MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://panel.example.com:2096/sub/demoToken",
            headers = mapOf("profile-update-interval" to "6"),
            rawBody = b64Payload,
            subscriptionId = 10L
        )

        assertEquals(8, parsed.profiles.size)
        val byProto = parsed.profiles.associateBy { it.vpnProtocol }
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.VLESS))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.VMESS))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.TROJAN))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.SHADOWSOCKS))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.HYSTERIA2))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.TUIC))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.WIREGUARD))
        assertTrue(byProto.containsKey(com.example.data.model.VpnProtocol.MASQUE))

        // Verify Xray JSON generation for VLESS Reality
        val settings = com.example.data.model.CoreSettings()
        val xrayJson = com.example.core.CoreConfigGenerators.buildXrayJson(
            byProto.getValue(com.example.data.model.VpnProtocol.VLESS).toCoreProfile(),
            settings
        )
        assertTrue(xrayJson.contains("\"protocol\": \"vless\""))
        assertTrue(xrayJson.contains("\"publicKey\": \"PUBKEY123\""))
        assertTrue(xrayJson.contains("\"flow\": \"xtls-rprx-vision\""))

        // Verify sing-box JSON generation for Hysteria2 and TUIC
        val hy2Json = com.example.core.CoreConfigGenerators.buildSingBoxJson(
            byProto.getValue(com.example.data.model.VpnProtocol.HYSTERIA2).toCoreProfile(),
            settings
        )
        assertTrue(hy2Json.contains("\"type\": \"hysteria2\""))
        assertTrue(hy2Json.contains("\"salamander\""))

        val tuicJson = com.example.core.CoreConfigGenerators.buildSingBoxJson(
            byProto.getValue(com.example.data.model.VpnProtocol.TUIC).toCoreProfile(),
            settings
        )
        assertTrue(tuicJson.contains("\"type\": \"tuic\""))
        assertTrue(tuicJson.contains("\"congestion_control\": \"bbr\""))
    }

    @Test
    fun `parses AmneziaWG INI config and detects unified subscription vs config inputs`() {
        val awgIni = """
            # Home AmneziaWG
            [Interface]
            PrivateKey = cHJpdmF0ZWtleQ==
            Address = 10.8.1.2/32
            DNS = 1.1.1.1
            MTU = 1280
            Jc = 4
            Jmin = 40
            Jmax = 70
            S1 = 15
            S2 = 25
            H1 = 111111
            H2 = 222222
            H3 = 333333
            H4 = 444444

            [Peer]
            PublicKey = cHVibGlja2V5
            Endpoint = awg.example.com:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()

        val profiles = MasqueConfigParser.parseProfiles(awgIni, subscriptionId = null)
        assertEquals(1, profiles.size)
        val awg = profiles.first()
        assertEquals(com.example.data.model.VpnProtocol.AMNEZIA_WG, awg.vpnProtocol)
        assertEquals("Home AmneziaWG", awg.name)
        assertEquals("awg.example.com", awg.serverHost)
        assertEquals(51820, awg.serverPort)

        val generatedIni = com.example.core.CoreConfigGenerators.buildWireGuardIni(
            awg.toCoreProfile(),
            com.example.data.model.CoreSettings()
        )
        assertTrue(generatedIni.contains("Jc = 4"))
        assertTrue(generatedIni.contains("H4 = 444444"))

        // UnifiedImportDetector: /sub/ URL vs direct config
        val subDetected = com.example.data.subscription.UnifiedImportDetector.detect(
            "https://panel.example.com:2096/sub/token123"
        )
        assertTrue(subDetected is com.example.data.subscription.DetectedInput.SubscriptionUrl)
        assertTrue((subDetected as com.example.data.subscription.DetectedInput.SubscriptionUrl).is3xuiSubEndpoint)

        val cfgDetected = com.example.data.subscription.UnifiedImportDetector.detect(awgIni)
        assertTrue(cfgDetected is com.example.data.subscription.DetectedInput.DirectConfig)
        assertEquals(1, (cfgDetected as com.example.data.subscription.DetectedInput.DirectConfig).nodeCount)

        // 3x-ui sibling /sub/ -> /json/ URL derivation
        val fetcher = com.example.data.subscription.SubscriptionFetcher()
        assertEquals(
            "https://panel.example.com:2096/json/token123",
            fetcher.buildSibling3xuiJsonUrl("https://panel.example.com:2096/sub/token123")
        )
    }

    @Test
    fun `exposes all 4 modular cores with source metadata from isolated cores module`() {
        val engine = com.example.core.HybridMasqueCoreEngine()
        val byId = engine.supportedCores.associateBy { it.id }
        assertEquals(4, byId.size)
        org.junit.Assert.assertNull(byId["masque_go_aar"])
        assertEquals(com.example.data.model.CoreSourceType.BUILT_IN, byId.getValue("masque_builtin_h2").source)
        assertEquals(com.example.data.model.CoreSourceType.LOCAL_AAR, byId.getValue("amneziawg_go").source)
        assertEquals(com.example.data.model.CoreSourceType.GITHUB_RELEASE, byId.getValue("xray_libv2ray").source)
        assertEquals(com.example.data.model.CoreSourceType.LOCAL_AAR, byId.getValue("singbox_libbox").source)
        assertTrue(byId.getValue("masque_builtin_h2").isBundled)
    }

    @Test
    fun `extracts vpn base64 AmneziaWG 2_0 profile alongside VLESS WS and gRPC from subscription and builds sing-box 1_14 JSON`() {
        val awg2Ini = """
            [Interface]
            Address = 10.8.1.13/32
            DNS = 1.1.1.1, 1.0.0.1
            MTU = 1360
            PrivateKey = cHJpdmF0ZUF3ZzJLZXk=
            Jc = 3
            Jmin = 59
            Jmax = 209
            S1 = 128
            S2 = 85
            S3 = 49
            S4 = 13
            H1 = 1001
            H2 = 2002
            H3 = 3003
            H4 = 4004
            I1 = <r 231>
            HeaderProtectionKey = someExtraKey

            # amnezia
            [Peer]
            PublicKey = cHVibGljQXdnMktleQ==
            PresharedKey = cHNrQXdnMktleQ==
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = hs.rdsserver.ru:33819
            PersistentKeepalive = 25
        """.trimIndent()
        val vpnUri = "vpn://" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(awg2Ini.toByteArray(Charsets.UTF_8))

        val subLines = listOf(
            "vless://11111111-2222-3333-4444-555555555555@hs.rdsserver.ru:8443?type=ws&encryption=none&path=%2Fhttpupath&host=fn.rdsserver.ru&security=tls&sni=fn.rdsserver.ru#websocket-test",
            vpnUri,
            "vless://11111111-2222-3333-4444-555555555555@hs.rdsserver.ru:443?type=grpc&encryption=none&serviceName=gcore-service&security=tls&sni=fn.rdsserver.ru#grpc"
        ).joinToString("\n")
        val subPayload = Base64.getEncoder().encodeToString(subLines.toByteArray(Charsets.UTF_8))

        val parsed = MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://hs.rdsserver.ru:2096/sub/demo",
            headers = emptyMap(),
            rawBody = subPayload,
            subscriptionId = 42L
        )

        assertEquals(3, parsed.profiles.size)

        val awg = parsed.profiles.first { it.vpnProtocol == com.example.data.model.VpnProtocol.AMNEZIA_WG }
        assertEquals("amnezia", awg.name)
        assertEquals("hs.rdsserver.ru", awg.serverHost)
        assertEquals(33819, awg.serverPort)
        assertEquals(1360, awg.mtu)
        val builtIni = com.example.core.CoreConfigGenerators.buildWireGuardIni(
            awg.toCoreProfile(),
            com.example.data.model.CoreSettings()
        )
        assertTrue(builtIni.contains("S3 = 49"))
        assertTrue(builtIni.contains("S4 = 13"))
        assertTrue(builtIni.contains("I1 = <r 231>"))

        val settings = com.example.data.model.CoreSettings()
        val wsNode = parsed.profiles.first { it.name == "websocket-test" }
        val wsSingBoxJson = com.example.core.CoreConfigGenerators.buildSingBoxJson(
            wsNode.toCoreProfile(),
            settings,
            useModernSchema = true
        )
        assertTrue(wsSingBoxJson.contains("\"address\": ["))
        assertTrue(!wsSingBoxJson.contains("tun_fd"))
        assertTrue(wsSingBoxJson.contains("\"action\": \"hijack-dns\""))
        val wsObj = org.json.JSONObject(wsSingBoxJson)
        val wsOutbound = wsObj.getJSONArray("outbounds").getJSONObject(0)
        val wsTransport = wsOutbound.getJSONObject("transport")
        assertEquals("ws", wsTransport.getString("type"))
        assertEquals("/httpupath", wsTransport.getString("path"))
        assertEquals("fn.rdsserver.ru", wsTransport.getJSONObject("headers").getString("Host"))

        val grpcNode = parsed.profiles.first { it.name == "grpc" }
        val grpcSingBoxJson = com.example.core.CoreConfigGenerators.buildSingBoxJson(
            grpcNode.toCoreProfile(),
            settings,
            useModernSchema = true
        )
        val grpcObj = org.json.JSONObject(grpcSingBoxJson)
        val grpcTransport = grpcObj.getJSONArray("outbounds").getJSONObject(0).getJSONObject("transport")
        assertEquals("grpc", grpcTransport.getString("type"))
        assertEquals("gcore-service", grpcTransport.getString("service_name"))

        // Verify DISCONNECTING state can always be unstuck cleanly
        com.example.vpn.VpnRuntimeState.setState(com.example.data.model.VpnConnectionState.DISCONNECTING)
        com.example.vpn.VpnRuntimeState.forceResetToDisconnected()
        assertEquals(
            com.example.data.model.VpnConnectionState.DISCONNECTED,
            com.example.vpn.VpnRuntimeState.connectionState.value
        )
    }

    @Test
    fun `crash loop guard detects unclean native crash across app and service and Go runtime guard prevents dual runtime collision`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.example.vpn.VpnCrashLoopGuard.resetProcessTrip()
        com.example.vpn.VpnCrashLoopGuard.clearInFlight(ctx)

        assertEquals(false, com.example.vpn.VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))

        // Simulate process dying right after markNativeStartAttempt (no clearInFlight called)
        com.example.vpn.VpnCrashLoopGuard.markNativeStartAttempt(ctx, "AmneziaWG", "amnezia")
        assertTrue(com.example.vpn.VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))

        val firstConsume = com.example.vpn.VpnCrashLoopGuard.consumeUncleanNativeCrash(ctx)
        assertEquals("AmneziaWG (amnezia)", firstConsume)
        // Must stay tripped for the rest of this cold start (e.g. MasqueVpnService after Application.onCreate)
        assertTrue(com.example.vpn.VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))
        assertEquals("AmneziaWG (amnezia)", com.example.vpn.VpnCrashLoopGuard.consumeUncleanNativeCrash(ctx))

        // Explicit user tap resets the trip
        com.example.vpn.VpnCrashLoopGuard.resetProcessTrip()
        assertEquals(false, com.example.vpn.VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))

        // GoNativeRuntimeGuard allows same family and blocks conflicting Go runtime family
        val firstAcquire = com.example.core.GoNativeRuntimeGuard.tryAcquire(
            com.example.core.GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO
        )
        assertEquals(null, firstAcquire)
        val sameAcquire = com.example.core.GoNativeRuntimeGuard.tryAcquire(
            com.example.core.GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO
        )
        assertEquals(null, sameAcquire)
        val conflict = com.example.core.GoNativeRuntimeGuard.tryAcquire(
            com.example.core.GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI
        )
        assertNotNull(conflict)
        assertTrue(conflict!!.contains("AmneziaWG"))
    }

    @Test
    fun `parses Xray v25 flat settings VLESS id and mlkem768 encryption and backfills legacy saved profiles`() {
        val testUuid = "11111111-2222-3333-4444-555555555555"
        val testEnc = "mlkem768x25519plus.native.0rtt.TEST_PUBLIC_KEY_MATERIAL"
        val xrayJsonSub = """
            [
              {
                "remarks": "ws-pq",
                "outbounds": [
                  {
                    "protocol": "vless",
                    "tag": "proxy",
                    "settings": {
                      "address": "hs.rdsserver.ru",
                      "port": 8443,
                      "id": "$testUuid",
                      "encryption": "$testEnc",
                      "level": 8
                    },
                    "streamSettings": {
                      "network": "ws",
                      "security": "tls",
                      "tlsSettings": {
                        "alpn": ["http/1.1", "h2"],
                        "fingerprint": "random",
                        "serverName": "fn.rdsserver.ru"
                      },
                      "wsSettings": {
                        "headers": {},
                        "host": "fn.rdsserver.ru",
                        "path": "/httpupath"
                      }
                    }
                  }
                ]
              },
              {
                "remarks": "grpc-pq",
                "outbounds": [
                  {
                    "protocol": "vless",
                    "tag": "proxy",
                    "settings": {
                      "address": "hs.rdsserver.ru",
                      "port": 443,
                      "id": "$testUuid",
                      "encryption": "$testEnc"
                    },
                    "streamSettings": {
                      "network": "grpc",
                      "security": "tls",
                      "tlsSettings": {
                        "alpn": ["h2"],
                        "serverName": "fn.rdsserver.ru"
                      },
                      "grpcSettings": {
                        "serviceName": "gcore-service"
                      }
                    }
                  }
                ]
              }
            ]
        """.trimIndent()

        val parsed = MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://hs.rdsserver.ru:2096/json/demo",
            headers = emptyMap(),
            rawBody = xrayJsonSub,
            subscriptionId = 99L
        )

        assertEquals(2, parsed.profiles.size)
        val settings = com.example.data.model.CoreSettings()

        val wsProfile = parsed.profiles.first { it.name == "ws-pq" }
        assertEquals(testUuid, wsProfile.authToken)
        assertEquals(testEnc, com.example.core.HybridMasqueCoreEngine.extractVlessEncryption(wsProfile.toCoreProfile()))

        val wsSingBox = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                wsProfile.toCoreProfile(),
                settings,
                useModernSchema = true
            )
        )
        val wsOut = wsSingBox.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("vless", wsOut.getString("type"))
        assertEquals(testUuid, wsOut.getString("uuid"))
        assertEquals(testEnc, wsOut.getString("encryption"))
        val wsTransport = wsOut.getJSONObject("transport")
        assertEquals("ws", wsTransport.getString("type"))
        assertEquals("/httpupath", wsTransport.getString("path"))
        assertEquals("fn.rdsserver.ru", wsTransport.getJSONObject("headers").getString("Host"))

        // Simulate a legacy already-saved Room profile imported before flat-settings support:
        // authToken is empty and meta contains only sourceFormat + rawOutbound (no uuid/encryption keys).
        val parsedMeta = org.json.JSONObject(wsProfile.protocolMetaJson)
        val legacyMeta = org.json.JSONObject().apply {
            put("sourceFormat", "xray-outbound")
            put("rawOutbound", parsedMeta.getJSONObject("rawOutbound"))
        }
        val legacySpec = wsProfile.toCoreProfile().copy(
            authToken = "",
            protocolMetaJson = legacyMeta.toString()
        )
        assertEquals(testEnc, com.example.core.HybridMasqueCoreEngine.extractVlessEncryption(legacySpec))

        val legacySingBox = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                legacySpec,
                settings,
                useModernSchema = true
            )
        )
        val legacyOut = legacySingBox.getJSONArray("outbounds").getJSONObject(0)
        assertEquals(testUuid, legacyOut.getString("uuid"))
        assertEquals(testEnc, legacyOut.getString("encryption"))

        // Verify gRPC outbound also gets uuid + encryption + service_name
        val grpcProfile = parsed.profiles.first { it.name == "grpc-pq" }
        val grpcSingBox = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                grpcProfile.toCoreProfile(),
                settings,
                useModernSchema = true
            )
        )
        val grpcOut = grpcSingBox.getJSONArray("outbounds").getJSONObject(0)
        assertEquals(testUuid, grpcOut.getString("uuid"))
        assertEquals(testEnc, grpcOut.getString("encryption"))
        assertEquals("gcore-service", grpcOut.getJSONObject("transport").getString("service_name"))
    }

    @Test
    fun `vpn process ipc round trips shared and per core settings`() {
        val original = com.example.data.model.CoreSettings(
            mtu = 1360,
            dnsServers = "9.9.9.9",
            enableIpv6 = true,
            autoReconnect = true,
            backgroundWatchdog = false,
            autoStartOnBoot = true,
            masqueEngineMode = com.example.data.model.MasqueEngineMode.SINGBOX,
            transportMode = com.example.data.model.TransportMode.TCP_H2,
            congestionControl = com.example.data.model.CongestionControl.CUBIC,
            enableEch = false,
            masqueKeepaliveSec = 10,
            singBoxTunStack = com.example.data.model.SingBoxTunStack.MIXED,
            singBoxStrictRoute = false,
            singBoxSniffing = false,
            singBoxLogLevel = com.example.data.model.SingBoxLogLevel.DEBUG,
            singBoxMuxEnabled = true,
            awgKeepaliveSec = 45,
            awgOverrideProfileMtu = true,
            awgOverrideProfileDns = true
        )

        val json = com.example.vpn.VpnProcessIpc.settingsToJson(original)
        val restored = com.example.vpn.VpnProcessIpc.jsonToSettings(json)

        assertEquals(original, restored)
    }

    @Test
    fun `sing box generator applies per core stack log level strict route sniffing and mux`() {
        val profile = com.example.core.VpnProfileSpec(
            stableKey = "test-vless-ws",
            name = "vless-ws",
            protocol = "vless",
            serverHost = "edge.example.com",
            serverPort = 443,
            sni = "edge.example.com",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"network":"ws","security":"tls","path":"/ws","host":"edge.example.com"}"""
        )
        val settings = com.example.data.model.CoreSettings(
            mtu = 1380,
            singBoxTunStack = com.example.data.model.SingBoxTunStack.MIXED,
            singBoxStrictRoute = false,
            singBoxSniffing = false,
            singBoxLogLevel = com.example.data.model.SingBoxLogLevel.WARN,
            singBoxMuxEnabled = true
        )

        val root = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                profile = profile,
                settings = settings,
                useModernSchema = true
            )
        )
        assertEquals("warn", root.getJSONObject("log").getString("level"))

        val tun = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("mixed", tun.getString("stack"))
        assertEquals(1380, tun.getInt("mtu"))
        assertEquals(false, tun.getBoolean("strict_route"))

        val rules = root.getJSONObject("route").getJSONArray("rules")
        val hasSniffRule = (0 until rules.length()).any { rules.getJSONObject(it).optString("action") == "sniff" }
        assertFalse(hasSniffRule)

        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        val mux = outbound.getJSONObject("multiplex")
        assertTrue(mux.getBoolean("enabled"))
        assertEquals("h2mux", mux.getString("protocol"))
    }

    @Test
    fun `amnezia wireguard generator applies keepalive mtu and dns overrides to raw ini`() {
        val rawIni = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.8.1.2/32
            DNS = 8.8.8.8
            MTU = 1420
            Jc = 4
            Jmin = 40
            Jmax = 70

            [Peer]
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            Endpoint = 198.51.100.10:51820
            AllowedIPs = 0.0.0.0/0
            PersistentKeepalive = 25
        """.trimIndent()
        val meta = org.json.JSONObject().put("rawIni", rawIni).toString()
        val profile = com.example.core.VpnProfileSpec(
            stableKey = "test-awg-raw",
            name = "awg-raw",
            protocol = "amneziawg",
            serverHost = "198.51.100.10",
            serverPort = 51820,
            protocolMetaJson = meta
        )
        val settings = com.example.data.model.CoreSettings(
            mtu = 1280,
            dnsServers = "1.1.1.1",
            awgKeepaliveSec = 15,
            awgOverrideProfileMtu = true,
            awgOverrideProfileDns = true
        )

        val rendered = com.example.core.CoreConfigGenerators.buildWireGuardIni(profile, settings)
        assertTrue(rendered.contains("MTU = 1280"))
        assertTrue(rendered.contains("DNS = 1.1.1.1"))
        assertTrue(rendered.contains("PersistentKeepalive = 15"))
        assertFalse(rendered.contains("MTU = 1420"))
        assertFalse(rendered.contains("DNS = 8.8.8.8"))
    }

    @Test
    fun `security poc sanitizeHttpHeaderToken strips crlf and control characters`() {
        val injected = "/.well-known/masque/ip/*/*/\r\nX-Injected: evil\nProxy-Authorization: Basic secret\u0000"
        val sanitized = com.example.core.NativeMasqueCoreEngine.sanitizeHttpHeaderToken(injected)
        assertFalse(sanitized.contains('\r'))
        assertFalse(sanitized.contains('\n'))
        assertFalse(sanitized.contains('\u0000'))
        assertEquals("/.well-known/masque/ip/*/*/X-Injected: evilProxy-Authorization: Basic secret", sanitized)
    }

    @Test
    fun `security poc sanitizeLogMessage redacts mlkem private keys bearer tokens and query secrets`() {
        val raw = "Auth Bearer eyJhbGciOiJIUzI1NiJ9 VLESS (mlkem768x25519plus.native.0rtt.SECRETKEYPAYLOAD) " +
            "private_key=abc123XYZ url=https://sub.example/path?token=supersecret&pbk=mypbk&ok=1"
        val sanitized = com.example.vpn.VpnRuntimeState.sanitizeLogMessage(raw)

        assertFalse(sanitized.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(sanitized.contains("SECRETKEYPAYLOAD"))
        assertFalse(sanitized.contains("abc123XYZ"))
        assertFalse(sanitized.contains("supersecret"))
        assertFalse(sanitized.contains("mypbk"))
        assertTrue(sanitized.contains("Bearer ***"))
        assertTrue(sanitized.contains("mlkem768x25519plus.[REDACTED]"))
        assertTrue(sanitized.contains("private_key=[REDACTED]"))
        assertTrue(sanitized.contains("token=[REDACTED]"))
        assertTrue(sanitized.contains("pbk=[REDACTED]"))
        assertTrue(sanitized.contains("ok=1"))
    }

    @Test
    fun `shouldDisplayInUiLog hides verbose core diagnostics while keeping lifecycle and errors`() {
        assertFalse(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.INFO,
                "[sing-box] autoDetectInterfaceControl(fd=116) → protect=true"
            )
        )
        assertFalse(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.INFO,
                "[sing-box] LocalDNS rawQuery #1 → rcode=0, bytes=85"
            )
        )
        assertFalse(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.ERROR,
                "[sing-box] ERROR[0003] dns: exchange failed for mtalk.google.com"
            )
        )
        assertFalse(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.INFO,
                "sing-box профиль: vless://hs.rdsserver.ru:443 · uuid=ok"
            )
        )
        assertFalse(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.INFO,
                "TUN-интерфейс создан (IP: 172.19.0.1/30, MTU: 1500)"
            )
        )
        assertFalse(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.WARN,
                "[sing-box] Диагностика (6с): rx=0 Б, tx=512 Б"
            )
        )
        assertTrue(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.INFO,
                "Запуск sing-box (1.14.11-lx.62) (CommandServer · VLESS → hs.rdsserver.ru:443)…"
            )
        )
        assertTrue(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.SUCCESS,
                "Туннель активен (sing-box · VLESS · IP: 172.19.0.1/30)"
            )
        )
        assertTrue(
            com.example.vpn.VpnRuntimeState.shouldDisplayInUiLog(
                com.example.data.model.LogLevel.ERROR,
                "Ошибка ядра sing-box: handshake failed"
            )
        )
    }

    @Test
    fun `core update checker omits unbundled reserve cores`() = kotlinx.coroutines.runBlocking {
        val checker = com.example.data.repository.CoreUpdateChecker(appContext = null)
        val unbundledOnly = listOf(
            com.example.data.model.SupportedCoreEntry(
                id = "xray_libv2ray",
                name = "Xray-core (резерв)",
                repoUrl = "https://github.com/2dust/AndroidLibXrayLite",
                aarFileName = null,
                isBundled = false,
                protocols = listOf(com.example.data.model.VpnProtocol.VLESS),
                versionLabel = "не подключено"
            ),
            com.example.data.model.SupportedCoreEntry(
                id = "singbox_libbox",
                name = "sing-box-lx",
                repoUrl = "https://github.com/Leadaxe/sing-box-lx",
                aarFileName = null,
                isBundled = false,
                protocols = listOf(com.example.data.model.VpnProtocol.VLESS),
                versionLabel = "не подключено"
            )
        )

        val result = checker.checkAllCoreVersions(unbundledOnly)
        assertEquals(1, result.size)
        assertEquals("masque_builtin_h2", result.first().coreId)
        assertTrue(result.none { it.coreId == "xray_libv2ray" || it.coreId == "singbox_libbox" })
    }

    @Test
    fun `sing box binary scanner prefers ldflags constant Version and highest lx over early stale lx26`() {
        val withStaleRodataAndLdflags = (
            "ELF\u0000rodata-old-ref-1.14.10-lx.26\u0000" +
                "build\t-ldflags=\"-s -w -X github.com/sagernet/sing-box/constant.Version=1.14.10-lx.59\"\n"
            ).toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "1.14.10-lx.59",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(withStaleRodataAndLdflags.inputStream())
        )

        val multipleLxWithoutLdflags = (
            "ELF\u00001.14.10-lx.26\u0000middle\u00001.14.10-lx.59\u00001.14.10-lx.31\u0000"
            ).toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "1.14.10-lx.59",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(multipleLxWithoutLdflags.inputStream())
        )

        val officialSingBox = (
            "ELF\u0000build\t-ldflags=\"-X github.com/sagernet/sing-box/constant.Version=1.12.12\"\n"
            ).toByteArray(Charsets.ISO_8859_1)
        val officialDetected = com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(officialSingBox.inputStream())
        assertEquals("1.12.12", officialDetected)
        assertFalse(com.example.core.CoreBinaryVersionDetector.isSingBoxLxVersion(officialDetected, "libbox.aar"))
        assertTrue(com.example.core.CoreBinaryVersionDetector.isSingBoxLxVersion("1.14.10-lx.59", "libbox.aar"))
        assertFalse(com.example.core.CoreBinaryVersionDetector.isSingBoxLxVersion("1.15.0-beta.4", "libbox.aar"))
    }

    @Test
    fun `core update checker selects highest semver tag and handles prerelease channel properly`() {
        val releasesJson = """
            [
              {"tag_name": "v1.14.10-lx.26", "prerelease": false, "draft": false},
              {"tag_name": "v1.15.0-lx.1-rc.5", "prerelease": true, "draft": false},
              {"tag_name": "v1.14.10-lx.59", "prerelease": false, "draft": false},
              {"tag_name": "v1.16.0-lx.1", "prerelease": false, "draft": true}
            ]
        """.trimIndent()

        assertEquals(
            "v1.14.10-lx.59",
            com.example.data.repository.CoreUpdateChecker.parseBestTagFromReleasesJson(
                releasesJson,
                includePrereleases = false
            )
        )
        assertEquals(
            "v1.15.0-lx.1-rc.5",
            com.example.data.repository.CoreUpdateChecker.parseBestTagFromReleasesJson(
                releasesJson,
                includePrereleases = true
            )
        )
        assertTrue(com.example.updater.SemVerComparator.isNewer("v1.14.10-lx.59", "1.14.10-lx.26"))
        assertFalse(com.example.updater.SemVerComparator.isNewer("v1.14.10-lx.59", "1.14.10-lx.59"))
        assertTrue(com.example.updater.SemVerComparator.isNewer("v1.14.10-lx59", "1.14.10-lx26"))
    }

    @Test
    fun `masque engine defaults to standalone builtin core and switches cleanly to sing-box masque-client`() {
        val defaultSettings = com.example.data.model.CoreSettings()
        assertEquals(com.example.data.model.MasqueEngineMode.BUILTIN, defaultSettings.masqueEngineMode)

        val masqueProfile = com.example.core.VpnProfileSpec(
            stableKey = "masque-test",
            name = "EU MASQUE",
            protocol = "masque",
            serverHost = "masque.example.com",
            serverPort = 443,
            sni = "edge.example.com",
            connectIpPath = "/.well-known/masque/ip/*/*/",
            authUsername = "alice",
            authToken = "secret123",
            clientIpv4 = "10.88.0.2/32",
            clientIpv6 = "fd00::2/128",
            alpn = "h3, h2"
        )

        // Go runtime family isolation check
        assertEquals(
            com.example.core.GoNativeRuntimeGuard.GoRuntimeFamily.NONE,
            com.example.vpn.VpnProcessIpc.requiredGoFamilyForProfile(
                profile = masqueProfile,
                settings = defaultSettings,
                singBoxBundled = true
            )
        )
        assertEquals(
            com.example.core.GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI,
            com.example.vpn.VpnProcessIpc.requiredGoFamilyForProfile(
                profile = masqueProfile,
                settings = defaultSettings.copy(masqueEngineMode = com.example.data.model.MasqueEngineMode.SINGBOX),
                singBoxBundled = true
            )
        )
        assertEquals(
            com.example.core.GoNativeRuntimeGuard.GoRuntimeFamily.NONE,
            com.example.vpn.VpnProcessIpc.requiredGoFamilyForProfile(
                profile = masqueProfile,
                settings = defaultSettings.copy(masqueEngineMode = com.example.data.model.MasqueEngineMode.SINGBOX),
                singBoxBundled = false
            )
        )

        // sing-box 1.15+ masque-client endpoint JSON generation (AUTO -> HTTP/3 with fallback)
        val autoJson = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                profile = masqueProfile,
                settings = defaultSettings.copy(
                    masqueEngineMode = com.example.data.model.MasqueEngineMode.SINGBOX,
                    enableIpv6 = true
                ),
                useModernSchema = true
            )
        )
        val ep = autoJson.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("masque-client", ep.getString("type"))
        assertEquals("proxy", ep.getString("tag"))
        assertEquals("masque.example.com", ep.getString("server"))
        assertEquals(443, ep.getInt("server_port"))
        assertEquals("alice", ep.getString("username"))
        assertEquals("secret123", ep.getString("password"))
        assertEquals("connect-ip", ep.getString("protocol"))
        assertEquals(3, ep.getInt("version"))
        assertEquals(false, ep.getBoolean("disable_version_fallback"))
        assertEquals("edge.example.com", ep.getJSONObject("tls").getString("server_name"))
        assertEquals("proxy", autoJson.getJSONObject("route").getString("final"))
        assertEquals("172.19.0.1/30", com.example.core.CoreConfigGenerators.effectiveSingBoxTunIpv4(masqueProfile))

        // HTTP/2-only mode + Bearer auth (no username)
        val bearerProfile = masqueProfile.copy(authUsername = "", authToken = "bearer-tok")
        val h2Json = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                profile = bearerProfile,
                settings = defaultSettings.copy(
                    masqueEngineMode = com.example.data.model.MasqueEngineMode.SINGBOX,
                    transportMode = com.example.data.model.TransportMode.TCP_H2
                ),
                useModernSchema = true
            )
        )
        val h2Ep = h2Json.getJSONArray("endpoints").getJSONObject(0)
        assertEquals(2, h2Ep.getInt("version"))
        assertEquals(true, h2Ep.getBoolean("disable_version_fallback"))
        assertEquals("Bearer bearer-tok", h2Ep.getJSONObject("headers").getString("Authorization"))
    }

    @Test
    fun `upgraded masque 2_2 transport handles END_STREAM with payload, PING ACK RTT, and IPv6 capsules`() {
        val engine = com.example.core.NativeMasqueCoreEngine()
        assertEquals("2.2.0-h2", engine.engineInfo.version)

        // Verify IPv6 datagram length validation (40-byte valid IPv6 vs 24-byte truncated IPv6)
        val validIpv6 = ByteArray(40).apply { this[0] = 0x60.toByte() }
        val encodedV6 = Rfc9484Codec.encodeIpDatagramCapsule(validIpv6, validIpv6.size)
        val parsedV6 = Rfc9484Codec.readCapsule(ByteArrayInputStream(encodedV6))!!
        assertArrayEquals(validIpv6, Rfc9484Codec.extractIpPacketFromDatagramCapsule(parsedV6))

        val truncatedIpv6 = ByteArray(24).apply { this[0] = 0x60.toByte() }
        val encodedBadV6 = Rfc9484Codec.encodeIpDatagramCapsule(truncatedIpv6, truncatedIpv6.size)
        val parsedBadV6 = Rfc9484Codec.readCapsule(ByteArrayInputStream(encodedBadV6))!!
        org.junit.Assert.assertNull(Rfc9484Codec.extractIpPacketFromDatagramCapsule(parsedBadV6))

        // Verify HTTP/2 PING ACK RTT tracking + non-empty DATA frame carrying FLAG_END_STREAM
        val c2sIn = PipedInputStream(65536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)

        val serverThread = thread(start = true) {
            val sIn = DataInputStream(c2sIn)
            val pingFrame = readRawH2Frame(sIn)
            assertEquals(Http2MasqueTransport.FRAME_PING, pingFrame.type)
            // Echo PING ACK with exact opaque payload
            writeRawH2Frame(s2cOut, Http2MasqueTransport.FRAME_PING, Http2MasqueTransport.FLAG_ACK, 0, pingFrame.payload)
            // Send final DATA frame with both payload and FLAG_END_STREAM
            writeRawH2Frame(s2cOut, Http2MasqueTransport.FRAME_DATA, Http2MasqueTransport.FLAG_END_STREAM, 1, byteArrayOf(1, 2, 3, 4))
            s2cOut.flush()
        }

        val h2 = Http2MasqueTransport(s2cIn, c2sOut)
        val beforePing = System.currentTimeMillis()
        h2.sendPing()
        val firstChunk = h2.readNextTunnelData()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), firstChunk)
        assertTrue(h2.lastPingAckTimestampMs >= beforePing)
        assertTrue(h2.lastPingRttMsValue >= 1L)
        // Next read MUST immediately return null because END_STREAM was received
        org.junit.Assert.assertNull(h2.readNextTunnelData())

        serverThread.join(3000)
    }

    @Test
    fun `persists desired VPN connection state across process restarts`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.example.vpn.VpnProcessIpc.writeUserWantsConnected(context, true)
        assertTrue(com.example.vpn.VpnProcessIpc.readUserWantsConnected(context))

        com.example.vpn.VpnProcessIpc.writeUserWantsConnected(context, false)
        assertFalse(com.example.vpn.VpnProcessIpc.readUserWantsConnected(context))
    }

    @Test
    fun `ranks primary physical networks deterministically and ignores link-local IPv6 churn`() {
        val wifiValidated = com.example.vpn.VpnProcessIpc.rankPhysicalNetwork(
            validated = true, isEthernet = false, isWifi = true, isCellular = false
        )
        val cellValidated = com.example.vpn.VpnProcessIpc.rankPhysicalNetwork(
            validated = true, isEthernet = false, isWifi = false, isCellular = true
        )
        val wifiUnvalidated = com.example.vpn.VpnProcessIpc.rankPhysicalNetwork(
            validated = false, isEthernet = false, isWifi = true, isCellular = false
        )
        assertTrue(wifiValidated > cellValidated)
        assertTrue(cellValidated > wifiUnvalidated)

        val sigA = com.example.vpn.VpnProcessIpc.computeStableLinkSignature(
            interfaceName = "wlan0",
            ipAddresses = listOf("192.168.1.50", "fe80::1234%wlan0"),
            dnsAddresses = listOf("8.8.8.8", "1.1.1.1")
        )
        val sigB = com.example.vpn.VpnProcessIpc.computeStableLinkSignature(
            interfaceName = "wlan0",
            ipAddresses = listOf("fe80::9999%wlan0", "192.168.1.50"),
            dnsAddresses = listOf("1.1.1.1", "8.8.8.8")
        )
        val sigChanged = com.example.vpn.VpnProcessIpc.computeStableLinkSignature(
            interfaceName = "wlan0",
            ipAddresses = listOf("192.168.1.99"),
            dnsAddresses = listOf("1.1.1.1", "8.8.8.8")
        )
        assertEquals(sigA, sigB)
        assertFalse(sigA == sigChanged)
    }

    @Test
    fun `emits battery-friendly sing-box TCP and gRPC keepalive without idle ClientConn closes`() {
        val vlessGrpcProfile = com.example.core.VpnProfileSpec(
            stableKey = "vless-grpc-bg",
            name = "VLESS gRPC BG",
            protocol = com.example.data.model.VpnProtocol.VLESS.code,
            serverHost = "edge.example.com",
            serverPort = 443,
            sni = "edge.example.com",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"uuid":"11111111-2222-3333-4444-555555555555","network":"grpc","serviceName":"gcore","security":"tls"}"""
        )
        val jsonStr = com.example.core.CoreConfigGenerators.buildSingBoxJson(
            profile = vlessGrpcProfile,
            settings = com.example.data.model.CoreSettings(),
            useModernSchema = true
        )
        val root = org.json.JSONObject(jsonStr)
        val proxy = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("10s", proxy.getString("connect_timeout"))
        assertEquals("5m", proxy.getString("tcp_keep_alive"))
        assertEquals("75s", proxy.getString("tcp_keep_alive_interval"))
        val transport = proxy.getJSONObject("transport")
        assertEquals("grpc", transport.getString("type"))
        assertEquals("30s", transport.getString("idle_timeout"))
        assertEquals("10s", transport.getString("ping_timeout"))
        assertFalse(transport.getBoolean("permit_without_stream"))
    }

    @Test
    fun `masque 2_2 async writer coalesces DATA capsules and prioritizes PING control frames`() {
        val c2sIn = PipedInputStream(65536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65536)
        val s2cOut = PipedOutputStream(s2cIn)

        val receivedFrames = java.util.Collections.synchronizedList(mutableListOf<RawH2Frame>())
        val serverThread = thread(start = true) {
            val sIn = DataInputStream(c2sIn)
            var totalDataBytes = 0
            var sawPing = false
            val deadline = System.currentTimeMillis() + 3000L
            while ((!sawPing || totalDataBytes < 12) && System.currentTimeMillis() < deadline) {
                val frame = readRawH2Frame(sIn)
                receivedFrames.add(frame)
                when (frame.type) {
                    Http2MasqueTransport.FRAME_PING -> {
                        sawPing = true
                        writeRawH2Frame(s2cOut, Http2MasqueTransport.FRAME_PING, Http2MasqueTransport.FLAG_ACK, 0, frame.payload)
                        s2cOut.flush()
                    }
                    Http2MasqueTransport.FRAME_DATA -> totalDataBytes += frame.payload.size
                }
            }
            writeRawH2Frame(s2cOut, Http2MasqueTransport.FRAME_DATA, Http2MasqueTransport.FLAG_END_STREAM, 1, byteArrayOf(9, 8))
            s2cOut.flush()
        }

        val h2 = Http2MasqueTransport(s2cIn, c2sOut)
        h2.startAsyncWriter()
        try {
            h2.sendTunnelData(byteArrayOf(1, 2, 3, 4))
            h2.sendTunnelData(byteArrayOf(5, 6, 7, 8))
            h2.sendTunnelData(byteArrayOf(9, 10, 11, 12))
            h2.sendPing()

            val chunk = h2.readNextTunnelData()
            assertArrayEquals(byteArrayOf(9, 8), chunk)
            assertTrue(h2.lastPingAckElapsedMsValue > 0L)
            assertFalse(h2.hasWriterError())
            assertEquals(0L, h2.currentWriteStallDurationMs())
        } finally {
            h2.stopAsyncWriter()
            serverThread.join(3000)
        }
        assertTrue(receivedFrames.any { it.type == Http2MasqueTransport.FRAME_PING })
        val dataBytes = receivedFrames.filter { it.type == Http2MasqueTransport.FRAME_DATA }.sumOf { it.payload.size }
        assertEquals(12, dataBytes)
    }

    @Test
    fun `sing-box masque-client omits h3 ALPN in AUTO mode, builds minimal fallback JSON, and parses endpoints`() {
        val masqueProfile = com.example.core.VpnProfileSpec(
            stableKey = "masque-auto-alpn",
            name = "MASQUE Auto",
            protocol = com.example.data.model.VpnProtocol.MASQUE.code,
            serverHost = "masque.example.org",
            serverPort = 443,
            sni = "masque.example.org",
            alpn = "h3",
            authToken = "tok123",
            connectIpPath = "/.well-known/masque/ip/{target_host}/{target_port}/"
        )
        val fullJson = com.example.core.CoreConfigGenerators.buildSingBoxJson(
            profile = masqueProfile,
            settings = com.example.data.model.CoreSettings(
                masqueEngineMode = com.example.data.model.MasqueEngineMode.SINGBOX,
                transportMode = com.example.data.model.TransportMode.AUTO
            ),
            useModernSchema = true
        )
        val fullEp = org.json.JSONObject(fullJson).getJSONArray("endpoints").getJSONObject(0)
        assertFalse(fullEp.getJSONObject("tls").has("alpn"))
        assertFalse(fullEp.has("http2_connect_mode"))
        assertFalse(fullEp.has("capsule_include_context_id"))

        val minimalJson = com.example.core.CoreConfigGenerators.buildMinimalSingBoxMasqueJson(fullJson)
        val minimalEp = org.json.JSONObject(minimalJson).getJSONArray("endpoints").getJSONObject(0)
        assertEquals("masque-client", minimalEp.getString("type"))
        assertFalse(minimalEp.has("disable_version_fallback"))
        assertFalse(minimalEp.has("protocol"))

        val parsed = MasqueConfigParser.parseProfiles(fullJson, subscriptionId = null)
        assertEquals(1, parsed.size)
        assertEquals(com.example.data.model.VpnProtocol.MASQUE.code, parsed.first().protocol)
        assertEquals("masque.example.org", parsed.first().serverHost)
    }

    @Test
    fun `network hysteresis keeps active Wi-Fi during transient VALIDATED flicker`() {
        // Wi-Fi (tier 30) still alive with INTERNET, Cellular (tier 20) is validated -> MUST NOT switch!
        assertFalse(
            com.example.vpn.VpnProcessIpc.shouldSwitchPrimaryNetwork(
                currentAlive = true,
                currentTransportTier = 30,
                candidateTransportTier = 20,
                candidateValidated = true
            )
        )
        // Cellular (tier 20) alive, Wi-Fi (tier 30) just validated -> SHOULD upgrade to Wi-Fi!
        assertTrue(
            com.example.vpn.VpnProcessIpc.shouldSwitchPrimaryNetwork(
                currentAlive = true,
                currentTransportTier = 20,
                candidateTransportTier = 30,
                candidateValidated = true
            )
        )
        // Current Wi-Fi lost INTERNET -> MUST switch immediately to Cellular!
        assertTrue(
            com.example.vpn.VpnProcessIpc.shouldSwitchPrimaryNetwork(
                currentAlive = false,
                currentTransportTier = 30,
                candidateTransportTier = 20,
                candidateValidated = true
            )
        )
    }

    private data class RawH2Frame(val type: Int, val flags: Int, val streamId: Int, val payload: ByteArray)

    private fun readRawH2Frame(input: DataInputStream): RawH2Frame {
        val hdr = ByteArray(9)
        input.readFully(hdr)
        val len = ((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
        val type = hdr[3].toInt() and 0xFF
        val flags = hdr[4].toInt() and 0xFF
        val streamId = ((hdr[5].toInt() and 0x7F) shl 24) or ((hdr[6].toInt() and 0xFF) shl 16) or
            ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
        val payload = ByteArray(len)
        if (len > 0) input.readFully(payload)
        return RawH2Frame(type, flags, streamId, payload)
    }

    private fun writeRawH2Frame(out: PipedOutputStream, type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        val len = payload.size
        out.write(
            byteArrayOf(
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte(),
                (type and 0xFF).toByte(),
                (flags and 0xFF).toByte(),
                ((streamId ushr 24) and 0x7F).toByte(),
                ((streamId ushr 16) and 0xFF).toByte(),
                ((streamId ushr 8) and 0xFF).toByte(),
                (streamId and 0xFF).toByte()
            )
        )
        if (len > 0) out.write(payload)
    }
}
