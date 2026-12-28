package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.AmneziaWgCoreEngine
import com.example.core.GoNativeRuntimeGuard
import com.example.core.HybridMasqueCoreEngine
import com.example.core.TunParams
import com.example.core.VpnProfileSpec
import com.example.data.repository.CoreUpdateChecker
import com.example.data.local.MasqueDatabase
import com.example.data.local.MasqueProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreSettings
import com.example.data.model.SplitTunnelMode
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import com.example.data.model.VpnProtocol
import com.example.util.CrashReportStore
import com.example.vpn.VpnCrashLoopGuard
import com.example.vpn.VpnProcessIpc
import com.example.vpn.VpnRuntimeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AmneziaWgAndLaunchDiagnosticsTest {

    @Test
    fun `CoreConfigGenerators buildWireGuardIni preserves AWG 2_0 fields without Maven fork`() {
        val profile = VpnProfileSpec(
            stableKey = "awg-ini-1",
            name = "AWG 2.0",
            protocol = VpnProtocol.AMNEZIA_WG.code,
            serverHost = "185.100.100.100",
            serverPort = 33819,
            clientIpv4 = "10.8.1.13/32",
            mtu = 1360,
            dnsServers = "1.1.1.1, 1.0.0.1",
            authToken = "PRIV_KEY_BASE64=",
            serverPublicKey = "PUB_KEY_BASE64=",
            protocolMetaJson = """{"psk":"PSK_BASE64=","jc":"3","jmin":"59","jmax":"209","s1":"128","s2":"85","s3":"49","s4":"13","h1":"1001-2000","h2":"2002-3000","h3":"3003-4000","h4":"4004-5000","i1":"<r 231>","keepalive":"25"}"""
        )
        val ini = com.example.core.CoreConfigGenerators.buildWireGuardIni(
            profile,
            CoreSettings(coreBackendMode = CoreBackendMode.AUTO, mtu = 1360)
        )
        val (filtered, dropped) = AmneziaWgCoreEngine.filterAwgIniKeys(ini, preserveExtendedKeys = true)
        assertTrue(dropped.isEmpty())
        assertTrue(filtered.contains("[Interface]"))
        assertTrue(filtered.contains("[Peer]"))
        assertTrue(filtered.contains("I1 = <r 231>"))
        assertTrue(filtered.contains("S3 = 49"))
        assertTrue(filtered.contains("S4 = 13"))
        assertTrue(filtered.contains("PreSharedKey = PSK_BASE64="))
        assertTrue(filtered.contains("Endpoint = 185.100.100.100:33819"))
        val summary = AmneziaWgCoreEngine.summarizeAwgIni(filtered)
        assertTrue(summary.contains("priv=ok, pub=ok, psk=ok"))
        assertEquals(listOf("wg-go", "awg-go", "am-go"), AmneziaWgCoreEngine.NATIVE_LIB_CANDIDATES)
    }

    @Test
    fun `convertAwgIniToUapi converts base64 keys to hex and strips Quick-only keys`() {
        val privBytes = ByteArray(32) { (it + 1).toByte() }
        val pubBytes = ByteArray(32) { (it + 40).toByte() }
        val pskBytes = ByteArray(32) { (it + 80).toByte() }
        val privB64 = java.util.Base64.getEncoder().encodeToString(privBytes)
        val pubB64 = java.util.Base64.getEncoder().encodeToString(pubBytes)
        val pskB64 = java.util.Base64.getEncoder().encodeToString(pskBytes)
        val expectedPrivHex = privBytes.joinToString("") { "%02x".format(it) }
        val expectedPubHex = pubBytes.joinToString("") { "%02x".format(it) }
        val expectedPskHex = pskBytes.joinToString("") { "%02x".format(it) }

        val ini = """
            [Interface]
            Address = 10.8.1.2/32
            DNS = 1.1.1.1, 8.8.8.8
            MTU = 1360
            PrivateKey = $privB64
            Jc = 3
            Jmin = 59
            Jmax = 209
            S1 = 128
            S2 = 85
            S3 = 49
            S4 = 13
            H1 = 10308412
            H2 = 735754078
            H3 = 1197959864
            H4 = 1775864312
            I1 = <r 231>

            [Peer]
            PublicKey = $pubB64
            PreSharedKey = $pskB64
            Endpoint = 150.241.86.211:33819
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()

        val uapi = AmneziaWgCoreEngine.convertAwgIniToUapi(ini)
        assertFalse(uapi.contains("[Interface]"))
        assertFalse(uapi.contains("[Peer]"))
        assertFalse(uapi.contains("address="))
        assertFalse(uapi.contains("dns="))
        assertFalse(uapi.contains("mtu="))
        assertTrue(uapi.contains("private_key=$expectedPrivHex"))
        assertTrue(uapi.contains("jc=3"))
        assertTrue(uapi.contains("s3=49"))
        assertTrue(uapi.contains("s4=13"))
        assertTrue(uapi.contains("h1=10308412"))
        assertTrue(uapi.contains("i1=<r 231>"))
        assertTrue(uapi.contains("replace_peers=true"))
        assertTrue(uapi.contains("public_key=$expectedPubHex"))
        assertTrue(uapi.contains("preshared_key=$expectedPskHex"))
        assertTrue(uapi.contains("endpoint=150.241.86.211:33819"))
        assertTrue(uapi.contains("allowed_ip=0.0.0.0/0"))
        assertTrue(uapi.contains("allowed_ip=::/0"))
        assertTrue(uapi.contains("persistent_keepalive_interval=25"))
    }

    @Test
    fun `VpnProcessIpc StartPayload and RuntimeSnapshot round-trip with 250 split apps`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val pkgs = (1..250).map { "com.example.splitapp$it" }
        val profile = VpnProfileSpec(
            stableKey = "awg-test-1",
            name = "AmneziaWG Test",
            protocol = VpnProtocol.AMNEZIA_WG.code,
            serverHost = "185.100.100.100",
            serverPort = 33819,
            clientIpv4 = "10.8.1.2/32",
            mtu = 1360,
            dnsServers = "1.1.1.1, 1.0.0.1",
            protocolMetaJson = """{"jc":"3","s1":"128","s3":"49","s4":"13","i1":"<r 231>"}"""
        )
        val settings = CoreSettings(
            coreBackendMode = CoreBackendMode.AUTO,
            mtu = 1360,
            enableIpv6 = false,
            autoReconnect = true
        )
        val payload = VpnProcessIpc.StartPayload(
            profileId = 42L,
            profile = profile,
            settings = settings,
            splitMode = SplitTunnelMode.INCLUDE,
            splitPackages = pkgs
        )

        VpnProcessIpc.writeStartPayload(ctx, payload)
        val restored = VpnProcessIpc.readStartPayload(ctx)
        assertNotNull(restored)
        assertEquals(42L, restored!!.profileId)
        assertEquals("AmneziaWG Test", restored.profile.name)
        assertEquals(VpnProtocol.AMNEZIA_WG, restored.profile.vpnProtocol)
        assertEquals(SplitTunnelMode.INCLUDE, restored.splitMode)
        assertEquals(250, restored.splitPackages.size)
        assertEquals("com.example.splitapp250", restored.splitPackages.last())

        val snapshot = VpnProcessIpc.RuntimeSnapshot(
            state = VpnConnectionState.CONNECTED,
            profileName = "AmneziaWG Test",
            error = null,
            serviceAlive = true,
            vpnPid = 12345,
            goRuntimeFamily = GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO,
            stats = TunnelTrafficStats(rxBytes = 4096L, txBytes = 1024L, activeTransport = "AWG"),
            updatedAtMs = System.currentTimeMillis()
        )
        VpnProcessIpc.writeSnapshot(ctx, snapshot)
        val restoredSnap = VpnProcessIpc.readSnapshot(ctx)
        assertNotNull(restoredSnap)
        assertEquals(VpnConnectionState.CONNECTED, restoredSnap!!.state)
        assertEquals(GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO, restoredSnap.goRuntimeFamily)
        assertEquals(4096L, restoredSnap.stats.rxBytes)
    }

    @Test
    fun `VpnProcessIpc maps Go runtime families accurately for seamless switching`() {
        val autoSettings = CoreSettings(coreBackendMode = CoreBackendMode.AUTO)
        val awg = VpnProfileSpec(
            stableKey = "1",
            name = "AWG",
            protocol = VpnProtocol.AMNEZIA_WG.code,
            serverHost = "1.2.3.4",
            serverPort = 51820
        )
        val vlessGrpc = VpnProfileSpec(
            stableKey = "2",
            name = "VLESS gRPC",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "example.com",
            serverPort = 443
        )
        val masqueH2 = VpnProfileSpec(
            stableKey = "3",
            name = "MASQUE H2",
            protocol = VpnProtocol.MASQUE.code,
            serverHost = "example.com",
            serverPort = 443,
            authUsername = "u",
            authToken = "p"
        )
        val masqueMtls = VpnProfileSpec(
            stableKey = "4",
            name = "MASQUE mTLS",
            protocol = VpnProtocol.MASQUE.code,
            serverHost = "example.com",
            serverPort = 443,
            clientCertPem = "-----BEGIN CERTIFICATE-----\nAAA\n-----END CERTIFICATE-----",
            clientKeyPem = "-----BEGIN PRIVATE KEY-----\nBBB\n-----END PRIVATE KEY-----"
        )

        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO,
            VpnProcessIpc.requiredGoFamilyForProfile(awg, autoSettings, singBoxBundled = false, localAmneziaBundled = false)
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI,
            VpnProcessIpc.requiredGoFamilyForProfile(awg, autoSettings, singBoxBundled = true, localAmneziaBundled = false)
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO,
            VpnProcessIpc.requiredGoFamilyForProfile(awg, autoSettings, singBoxBundled = true, localAmneziaBundled = true)
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.AMNEZIA_LIBAMGO,
            VpnProcessIpc.requiredGoFamilyForProfile(awg, CoreSettings(coreBackendMode = CoreBackendMode.XRAY), singBoxBundled = true, localAmneziaBundled = false)
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI,
            VpnProcessIpc.requiredGoFamilyForProfile(vlessGrpc, autoSettings, singBoxBundled = true, localAmneziaBundled = false)
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.NONE,
            VpnProcessIpc.requiredGoFamilyForProfile(masqueH2, autoSettings, singBoxBundled = true, localAmneziaBundled = false)
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.NONE,
            VpnProcessIpc.requiredGoFamilyForProfile(masqueMtls, autoSettings, singBoxBundled = true, localAmneziaBundled = false)
        )
    }

    @Test
    fun `CoreBackendMode migration and VLESS mlkem768x25519plus detection work accurately`() {
        assertEquals(CoreBackendMode.AUTO, CoreBackendMode.fromCode("aar"))
        assertEquals(CoreBackendMode.AUTO, CoreBackendMode.fromCode("builtin"))
        assertEquals(CoreBackendMode.AUTO, CoreBackendMode.fromCode("auto"))
        assertEquals(CoreBackendMode.XRAY, CoreBackendMode.fromCode("xray"))
        assertEquals(CoreBackendMode.XRAY, CoreBackendMode.fromCode("libv2ray"))
        assertEquals(CoreBackendMode.SINGBOX, CoreBackendMode.fromCode("singbox"))
        assertEquals(CoreBackendMode.SINGBOX, CoreBackendMode.fromCode("libbox"))

        val vlessNone = VpnProfileSpec(
            stableKey = "v1",
            name = "VLESS plain",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "example.com",
            serverPort = 443,
            protocolMetaJson = """{"encryption":"none"}"""
        )
        val vlessMlkem = VpnProfileSpec(
            stableKey = "v2",
            name = "VLESS mlkem",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "example.com",
            serverPort = 443,
            protocolMetaJson = """{"encryption":"mlkem768x25519plus.native.0rtt.abcdef"}"""
        )
        val vlessMlkemJson = VpnProfileSpec(
            stableKey = "v3",
            name = "VLESS json mlkem",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "example.com",
            serverPort = 443,
            protocolMetaJson = """{"rawOutbound":{"settings":{"vnext":[{"users":[{"encryption":"mlkem768x25519plus.xorpub.600s.xyz"}]}]}}}"""
        )
        assertFalse(HybridMasqueCoreEngine.isMlkemVless(vlessNone))
        assertTrue(HybridMasqueCoreEngine.isMlkemVless(vlessMlkem))
        assertTrue(HybridMasqueCoreEngine.extractVlessEncryption(vlessMlkem).startsWith("mlkem768x25519plus"))
        assertTrue(HybridMasqueCoreEngine.isMlkemVless(vlessMlkemJson))
    }

    @Test
    fun `AmneziaWgCoreEngine normalizes PSK aliases and reports dropped AWG 3_0 key names`() {
        val rawIni = """
            [Interface]
            PrivateKey = PRIV_VAL
            Jc = 3
            HeaderProtectionKey = SECRET_HP_KEY
            J1 = <r 64>
            [Peer]
            PublicKey = PUB_VAL
            preshared_key = PSK_VAL
            Endpoint = 150.241.86.211:33819
        """.trimIndent()
        val (filtered, dropped) = AmneziaWgCoreEngine.filterAwgIniKeys(rawIni)
        assertTrue(filtered.contains("PreSharedKey = PSK_VAL"))
        assertEquals(listOf("HeaderProtectionKey", "J1"), dropped)
        assertFalse(dropped.contains("SECRET_HP_KEY"))

        val (preserved, preservedDropped) = AmneziaWgCoreEngine.filterAwgIniKeys(rawIni, preserveExtendedKeys = true)
        assertTrue(preserved.contains("PreSharedKey = PSK_VAL"))
        assertTrue(preserved.contains("HeaderProtectionKey = SECRET_HP_KEY"))
        assertTrue(preserved.contains("J1 = <r 64>"))
        assertTrue(preservedDropped.isEmpty())
    }

    @Test
    fun `CoreUpdateChecker parses GitHub release object and prerelease list tags`() {
        assertEquals(
            "v1.14.2-lx.3",
            CoreUpdateChecker.parseLatestTagFromReleasesJson("""{"tag_name":"v1.14.2-lx.3"}""")
        )
        assertEquals(
            "v1.15.0-lx.1-rc.5",
            CoreUpdateChecker.parseLatestTagFromReleasesJson("""[{"tag_name":"v1.15.0-lx.1-rc.5","prerelease":true}]""")
        )
        assertNull(CoreUpdateChecker.parseLatestTagFromReleasesJson("[]"))
    }

    @Test
    fun `CoreConfigGenerators emits VLESS mlkem XHTTP and AmneziaWG 2_0 fields for sing-box-lx`() {
        val settings = CoreSettings(coreBackendMode = CoreBackendMode.AUTO)

        val vlessProfile = VpnProfileSpec(
            stableKey = "vless-lx",
            name = "VLESS LX",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "edge.example.com",
            serverPort = 443,
            sni = "edge.example.com",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"network":"xhttp","security":"tls","path":"/split","host":"cdn.example.com","mode":"stream-up","encryption":"mlkem768x25519plus.native.0rtt.test","packetEncoding":"none"}"""
        )
        val vlessJson = org.json.JSONObject(com.example.core.CoreConfigGenerators.buildSingBoxJson(vlessProfile, settings))
        val vlessOut = vlessJson.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("vless", vlessOut.getString("type"))
        assertEquals("mlkem768x25519plus.native.0rtt.test", vlessOut.getString("encryption"))
        assertEquals("xudp", vlessOut.getString("packet_encoding"))
        val transport = vlessOut.getJSONObject("transport")
        assertEquals("xhttp", transport.getString("type"))
        assertEquals("/split", transport.getString("path"))
        assertEquals("cdn.example.com", transport.getString("host"))
        assertEquals("stream-up", transport.getString("mode"))

        val awgProfile = VpnProfileSpec(
            stableKey = "awg-lx",
            name = "AWG LX",
            protocol = VpnProtocol.AMNEZIA_WG.code,
            serverHost = "150.241.86.211",
            serverPort = 33819,
            clientIpv4 = "10.8.1.2/32",
            mtu = 1360,
            authToken = "PRIV_KEY_B64=",
            serverPublicKey = "PUB_KEY_B64=",
            protocolMetaJson = """{"psk":"PSK_B64=","jc":"3","jmin":"59","jmax":"209","s1":"128","s2":"85","s3":"49","s4":"13","h1":"1001-2000","h2":"2002","h3":"3003","h4":"4004","i1":"<r 231>"}"""
        )
        val awgJson = org.json.JSONObject(com.example.core.CoreConfigGenerators.buildSingBoxJson(awgProfile, settings))
        val awgOut = awgJson.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("wireguard", awgOut.getString("type"))
        assertEquals("PRIV_KEY_B64=", awgOut.getString("private_key"))
        assertEquals("PUB_KEY_B64=", awgOut.getString("peer_public_key"))
        assertEquals("PSK_B64=", awgOut.getString("pre_shared_key"))
        assertEquals(3, awgOut.getInt("jc"))
        assertEquals(13, awgOut.getInt("s4"))
        assertEquals("1001-2000", awgOut.getString("h1"))
        assertEquals(2002, awgOut.getInt("h2"))
        assertEquals("<r 231>", awgOut.getString("i1"))
    }

    @Test
    fun `VpnCrashLoopGuard and CrashReportStore persist and recover cleanly`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        VpnCrashLoopGuard.clearInFlight(ctx)
        VpnCrashLoopGuard.resetProcessTrip()
        assertFalse(VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))

        VpnCrashLoopGuard.markNativeStartAttempt(ctx, "AmneziaWG", "Server RU")
        assertTrue(VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))

        // Reconciling VpnRuntimeState when :vpn is dead and crash marker is present must surface ERROR cleanly
        VpnRuntimeState.setState(VpnConnectionState.CONNECTING, "Server RU")
        VpnRuntimeState.reconcileIfServiceDead()
        assertEquals(VpnConnectionState.ERROR, VpnRuntimeState.connectionState.value)
        assertTrue(VpnRuntimeState.lastError.value.orEmpty().contains("AmneziaWG (Server RU)"))

        VpnCrashLoopGuard.resetProcessTrip()
        assertFalse(VpnCrashLoopGuard.hasUncleanNativeCrash(ctx))

        // Stuck DISCONNECTING without crash marker resets cleanly to DISCONNECTED
        VpnRuntimeState.setState(VpnConnectionState.DISCONNECTING, "Server RU")
        VpnRuntimeState.reconcileIfServiceDead()
        assertEquals(VpnConnectionState.DISCONNECTED, VpnRuntimeState.connectionState.value)

        // CrashReportStore read/clear
        CrashReportStore.clearCrashReport(ctx)
        assertNull(CrashReportStore.readCrashReport(ctx))
        File(ctx.filesDir, "vbpn_last_crash.txt").writeText("Time: test\nError: Boom", Charsets.UTF_8)
        assertTrue(CrashReportStore.readCrashReport(ctx).orEmpty().contains("Error: Boom"))
        CrashReportStore.clearCrashReport(ctx)
        assertNull(CrashReportStore.readCrashReport(ctx))
    }

    @Test
    fun `SubscriptionDao and MasqueProfileDao preserve exact insertion and subscription order`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, MasqueDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val subDao = db.subscriptionDao()
            val profDao = db.masqueProfileDao()

            val sub1Id = subDao.insert(SubscriptionEntity(name = "First Sub", url = "https://example.com/1"))
            val sub2Id = subDao.insert(SubscriptionEntity(name = "Second Sub", url = "https://example.com/2"))

            // Subscriptions remain in exact addition order (id ASC)
            assertEquals(listOf("First Sub", "Second Sub"), subDao.getAll().map { it.name })
            assertEquals(listOf("First Sub", "Second Sub"), subDao.observeAll().first().map { it.name })

            // Profiles inserted in non-alphabetical order must keep their exact subscription order
            profDao.insert(MasqueProfileEntity(subscriptionId = sub1Id, stableKey = "k1", name = "Z-Node", serverHost = "1.1.1.1"))
            profDao.insert(MasqueProfileEntity(subscriptionId = sub1Id, stableKey = "k2", name = "A-Node", serverHost = "1.1.1.2"))
            profDao.insert(MasqueProfileEntity(subscriptionId = sub2Id, stableKey = "k3", name = "M-Node", serverHost = "2.2.2.1"))
            profDao.insert(MasqueProfileEntity(subscriptionId = null, stableKey = "k4", name = "Manual-Node", serverHost = "3.3.3.1"))

            assertEquals(
                listOf("Z-Node", "A-Node"),
                profDao.getBySubscription(sub1Id).map { it.name }
            )
            assertEquals(
                listOf("Z-Node", "A-Node", "M-Node", "Manual-Node"),
                profDao.observeAll().first().map { it.name }
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `AmneziaWgCoreEngine diagnostic summaries expose AWG 2_0 fields without leaking secrets`() {
        val secretPriv = "SUPER_SECRET_PRIVATE_KEY_BASE64="
        val secretPub = "SERVER_PUBLIC_KEY_BASE64="
        val secretPsk = "PRESHARED_SECRET_KEY_BASE64="

        val ini = """
            [Interface]
            PrivateKey = $secretPriv
            MTU = 1360
            Jc = 3
            Jmin = 59
            Jmax = 209
            S1 = 128
            S2 = 85
            S3 = 49
            S4 = 13
            H1 = 1001-2000
            H2 = 2002-3000
            H3 = 3003-4000
            H4 = 4004-5000
            I1 = <r 231>
            [Peer]
            PublicKey = $secretPub
            PreSharedKey = $secretPsk
            Endpoint = 150.241.86.211:33819
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()

        val summary = AmneziaWgCoreEngine.summarizeAwgIni(ini)
        assertFalse(summary.contains(secretPriv))
        assertFalse(summary.contains(secretPub))
        assertFalse(summary.contains(secretPsk))
        assertTrue(summary.contains("priv=ok, pub=ok, psk=ok"))
        assertTrue(summary.contains("H1=1001-2000"))
        assertTrue(summary.contains("S3=49"))
        assertTrue(summary.contains("I1=<r 231>"))
        assertFalse(AmneziaWgCoreEngine.hasHashInCpsPacket(ini))

        val iniWithHash = ini.replace("I1 = <r 231>", "I1 = <t> #abc")
        assertTrue(AmneziaWgCoreEngine.hasHashInCpsPacket(iniWithHash))

        val uapi = """
            private_key=abcdef123456
            listen_port=45123
            jc=3
            s3=49
            s4=13
            h1=1001-2000
            i1=<r 231>
            public_key=987654fedcba
            preshared_key=112233445566
            endpoint=150.241.86.211:33819
            allowed_ip=0.0.0.0/0
            persistent_keepalive_interval=25
        """.trimIndent()

        val uapiSummary = AmneziaWgCoreEngine.summarizeAwgUapiState(uapi)
        assertFalse(uapiSummary.contains("abcdef123456"))
        assertFalse(uapiSummary.contains("987654fedcba"))
        assertFalse(uapiSummary.contains("112233445566"))
        assertTrue(uapiSummary.contains("lport=45123"))
        assertTrue(uapiSummary.contains("priv=ok"))
        assertTrue(uapiSummary.contains("pub=ok"))
        assertTrue(uapiSummary.contains("psk=ok"))
        assertTrue(uapiSummary.contains("h1=1001-2000"))
        assertTrue(uapiSummary.contains("i1=<r 231>"))
        assertTrue(uapiSummary.contains("ka=25"))

        assertTrue(TunParams(ipv4Cidr = "10.8.1.2/32").hasDefaultRoute)
    }

    @Test
    fun `CoreBinaryVersionDetector extracts Go BuildInfo and embedded versions without dlopen`() {
        val fakeSingBoxSo = ("\u0000\u0001binary header\u0000" +
            "mod\tgithub.com/sagernet/sing-box\t(devel)\n" +
            "constant\u00001.14.2-lx.3\u0000tail").toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "1.14.2-lx.3",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(fakeSingBoxSo.inputStream())
        )

        val fakeSingBoxRc = "\u0000v1.15.0-lx.1-rc.5\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "v1.15.0-lx.1-rc.5",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(fakeSingBoxRc.inputStream())
        )

        val fakeAwgSo = ("ELF\u0000dep\tgithub.com/amnezia-vpn/amneziawg-go\tv0.2.16\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "v0.2.16",
            com.example.core.CoreBinaryVersionDetector.scanStreamForAmneziaVersion(fakeAwgSo.inputStream())
        )

        val fakeAwgVcs = ("ELF\u0000build\tvcs.revision=abcdef1234567\nbuild\tvcs.time=2026-04-12T10:00:00Z\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "git-abcdef1 (2026-04-12)",
            com.example.core.CoreBinaryVersionDetector.scanStreamForAmneziaVersion(fakeAwgVcs.inputStream())
        )

        val fakeXraySo = ("ELF\u0000dep\tgithub.com/xtls/xray-core\tv26.12.11\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "v26.12.11",
            com.example.core.CoreBinaryVersionDetector.scanStreamForXrayVersion(fakeXraySo.inputStream())
        )

        val fakeSingBoxConcat = "rodataXYZ1.14.2-lx.3abc".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "1.14.2-lx.3",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(fakeSingBoxConcat.inputStream())
        )

        val fakeSingBoxLdflags = "ELF\u0000-X github.com/sagernet/sing-box/constant.Version=1.13.8-lx.2\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "1.13.8-lx.2",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(fakeSingBoxLdflags.inputStream())
        )

        val fakeSingBoxVcs = "ELF\u0000build\tvcs.revision=1234567abcdef\nbuild\tvcs.time=2026-05-01T12:00:00Z\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "git-1234567 (2026-05-01)",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(fakeSingBoxVcs.inputStream())
        )

        val fakeXrayLdflags = "ELF\u0000-X github.com/xtls/xray-core/core.build=26.2.6\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "26.2.6",
            com.example.core.CoreBinaryVersionDetector.scanStreamForXrayVersion(fakeXrayLdflags.inputStream())
        )

        val fakeXrayVcs = "ELF\u0000build\tvcs.revision=deadbeef01234\nbuild\tvcs.time=2026-06-15T00:00:00Z\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "git-deadbee (2026-06-15)",
            com.example.core.CoreBinaryVersionDetector.scanStreamForXrayVersion(fakeXrayVcs.inputStream())
        )

        assertEquals(
            "26.2.6",
            com.example.core.CoreBinaryVersionDetector.normalizeVersion("Xray 26.2.6 (Xray, Penetrates Everything.)")
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        com.example.core.CoreBinaryVersionDetector.saveRuntimeVersion(
            ctx,
            com.example.core.CoreBinaryVersionDetector.CORE_SINGBOX,
            "1.14.2-lx.3"
        )
        assertEquals(
            "1.14.2-lx.3",
            com.example.core.CoreBinaryVersionDetector.getCachedVersion(
                ctx,
                com.example.core.CoreBinaryVersionDetector.CORE_SINGBOX
            )
        )
        com.example.core.CoreBinaryVersionDetector.saveRuntimeVersion(
            ctx,
            com.example.core.CoreBinaryVersionDetector.CORE_XRAY,
            "Xray 26.2.6 (Xray, Penetrates Everything.)"
        )
        assertEquals(
            "26.2.6",
            com.example.core.CoreBinaryVersionDetector.getCachedVersion(
                ctx,
                com.example.core.CoreBinaryVersionDetector.CORE_XRAY
            )
        )
        val fakeSingBoxQuotedLd = "ELF\u0000-X 'github.com/sagernet/sing-box/constant.Version=1.14.3-lx.1'\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "1.14.3-lx.1",
            com.example.core.CoreBinaryVersionDetector.scanStreamForSingBoxVersion(fakeSingBoxQuotedLd.inputStream())
        )

        val fakeXrayQuotedLd = "ELF\u0000-X 'github.com/xtls/xray-core/core.version=26.3.1'\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            "26.3.1",
            com.example.core.CoreBinaryVersionDetector.scanStreamForXrayVersion(fakeXrayQuotedLd.inputStream())
        )

        val wgSpec = VpnProfileSpec(
            stableKey = "wg-xray",
            name = "WG Xray",
            protocol = VpnProtocol.WIREGUARD.code,
            serverHost = "1.2.3.4",
            serverPort = 51820
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI,
            VpnProcessIpc.requiredGoFamilyForProfile(
                wgSpec,
                CoreSettings(coreBackendMode = CoreBackendMode.AUTO),
                singBoxBundled = false,
                localAmneziaBundled = false,
                xrayBundled = true
            )
        )
    }

    @Test
    fun `HybridMasqueCoreEngine exposes skipped lbv2ray AAR without fake Xray version`() {
        val engine = HybridMasqueCoreEngine(
            singBoxAarName = "libbox.aar",
            singBoxBundledVersion = "",
            xraySkippedAarName = "lbv2ray.aar"
        )
        val xray = engine.supportedCores.first { it.id == "xray_libv2ray" }
        assertFalse(xray.isBundled)
        assertEquals("lbv2ray.aar", xray.aarFileName)
        assertEquals("lbv2ray.aar", xray.skippedAarName)
        assertEquals("", xray.versionLabel)
        assertTrue(xray.statusLabel.contains("go.Seq"))
        assertTrue(xray.statusLabel.contains("vpn.core.gomobileCore=xray"))
    }

    @Test
    fun `SemVerComparator compares -lx fork revisions and prereleases accurately`() {
        assertTrue(com.example.updater.SemVerComparator.isNewer("v1.14.2-lx.4", "1.14.2-lx.3"))
        assertFalse(com.example.updater.SemVerComparator.isNewer("v1.14.2-lx.3", "1.14.2-lx.3"))
        assertTrue(com.example.updater.SemVerComparator.isNewer("v1.15.0-lx.1-rc.5", "v1.15.0-lx.1-rc.4"))
        assertTrue(com.example.updater.SemVerComparator.isNewer("v1.15.0-lx.1", "v1.15.0-lx.1-rc.5"))
        assertFalse(com.example.updater.SemVerComparator.isNewer("v1.14.2-lx.3", "v1.15.0-lx.1-rc.5"))
        assertNull(com.example.updater.SemVerComparator.parseNumericParts("git-abcdef1 (2026-04-12)"))
        assertFalse(com.example.updater.SemVerComparator.isNewer("v0.2.16", "git-abcdef1 (2026-04-12)"))
    }

    @Test
    fun `VpnProcessIpc manual SINGBOX mode routes AmneziaWG to GOMOBILE_LIBGOJNI even when local AAR exists`() {
        val awg = VpnProfileSpec(
            stableKey = "awg-manual-sb",
            name = "AWG",
            protocol = VpnProtocol.AMNEZIA_WG.code,
            serverHost = "1.2.3.4",
            serverPort = 51820
        )
        assertEquals(
            GoNativeRuntimeGuard.GoRuntimeFamily.GOMOBILE_LIBGOJNI,
            VpnProcessIpc.requiredGoFamilyForProfile(
                awg,
                CoreSettings(coreBackendMode = CoreBackendMode.SINGBOX),
                singBoxBundled = true,
                localAmneziaBundled = true
            )
        )
    }

    @Test
    fun `MultiProtocolConfigParser and CoreConfigGenerators preserve Xray JSON WS and gRPC settings for sing-box`() {
        val settings = CoreSettings(coreBackendMode = CoreBackendMode.SINGBOX)

        val xrayWsJson = """
            {
              "remarks": "NL WebSocket",
              "outbounds": [{
                "tag": "proxy",
                "protocol": "vless",
                "settings": {
                  "vnext": [{
                    "address": "ws.example.org",
                    "port": 443,
                    "users": [{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none", "flow": "xtls-rprx-vision"}]
                  }]
                },
                "streamSettings": {
                  "network": "ws",
                  "security": "tls",
                  "tlsSettings": {"serverName": "ws.example.org", "alpn": ["h2", "http/1.1"], "fingerprint": "chrome"},
                  "wsSettings": {"path": "/vless-ws?ed=2048", "headers": {"Host": "cdn.example.org"}}
                }
              }]
            }
        """.trimIndent()

        val wsProfiles = com.example.data.subscription.MasqueConfigParser.parseProfiles(xrayWsJson, null, "WS")
        assertEquals(1, wsProfiles.size)
        val wsSb = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                wsProfiles[0].toCoreProfile(),
                settings,
                useLocalDirectDns = true
            )
        )
        val wsOut = wsSb.getJSONArray("outbounds").getJSONObject(0)
        assertFalse(wsOut.has("flow"))
        val wsTransport = wsOut.getJSONObject("transport")
        assertEquals("ws", wsTransport.getString("type"))
        assertEquals("/vless-ws", wsTransport.getString("path"))
        assertEquals(2048, wsTransport.getInt("max_early_data"))
        assertEquals("Sec-WebSocket-Protocol", wsTransport.getString("early_data_header_name"))
        assertEquals("cdn.example.org", wsTransport.getJSONObject("headers").getString("Host"))
        val wsAlpn = wsOut.getJSONObject("tls").getJSONArray("alpn")
        assertEquals(1, wsAlpn.length())
        assertEquals("http/1.1", wsAlpn.getString(0))
        val dnsObj = wsSb.getJSONObject("dns")
        assertEquals("dns-0", dnsObj.getString("final"))
        val primaryDns = dnsObj.getJSONArray("servers").getJSONObject(0)
        assertEquals("https", primaryDns.getString("type"))
        assertEquals(443, primaryDns.getInt("server_port"))
        assertEquals("proxy", primaryDns.getString("detour"))
        assertEquals("local", dnsObj.getJSONArray("servers").getJSONObject(dnsObj.getJSONArray("servers").length() - 1).getString("type"))
        val dnsRules = dnsObj.getJSONArray("rules")
        assertEquals("ws.example.org", dnsRules.getJSONObject(0).getJSONArray("domain").getString(0))
        val aaaaRule = dnsRules.getJSONObject(1)
        assertEquals("AAAA", aaaaRule.getJSONArray("query_type").getString(0))
        assertEquals("predefined", aaaaRule.getString("action"))
        assertEquals("NOERROR", aaaaRule.getString("rcode"))

        // Simulate an already-saved legacy Room profile where streamSettings only lives inside rawOutbound
        val legacyGrpcProfile = VpnProfileSpec(
            stableKey = "legacy-grpc",
            name = "Legacy gRPC",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "grpc.example.org",
            serverPort = 443,
            sni = "grpc.example.org",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """
                {
                  "sourceFormat": "xray-outbound",
                  "network": "grpc",
                  "security": "tls",
                  "rawOutbound": {
                    "streamSettings": {
                      "network": "grpc",
                      "security": "tls",
                      "grpcSettings": {"serviceName": "my-grpc-svc"},
                      "tlsSettings": {"fingerprint": "chrome"}
                    }
                  }
                }
            """.trimIndent()
        )
        val grpcSb = org.json.JSONObject(com.example.core.CoreConfigGenerators.buildSingBoxJson(legacyGrpcProfile, settings))
        val grpcOut = grpcSb.getJSONArray("outbounds").getJSONObject(0)
        val grpcTransport = grpcOut.getJSONObject("transport")
        assertEquals("grpc", grpcTransport.getString("type"))
        assertEquals("my-grpc-svc", grpcTransport.getString("service_name"))
        assertEquals("30s", grpcTransport.getString("idle_timeout"))
        assertEquals("10s", grpcTransport.getString("ping_timeout"))
        assertFalse(grpcTransport.getBoolean("permit_without_stream"))
        val grpcAlpn = grpcOut.getJSONObject("tls").getJSONArray("alpn")
        assertEquals("h2", grpcAlpn.getString(0))

        // gRPC + Reality must NOT emit alpn (sing-box Reality rejects explicit alpn)
        val realityGrpcProfile = legacyGrpcProfile.copy(
            protocolMetaJson = """{"network":"grpc","security":"reality","serviceName":"real-svc","pbk":"PUB","sid":"01"}"""
        )
        val realitySb = org.json.JSONObject(com.example.core.CoreConfigGenerators.buildSingBoxJson(realityGrpcProfile, settings))
        val realityTls = realitySb.getJSONArray("outbounds").getJSONObject(0).getJSONObject("tls")
        assertFalse(realityTls.has("alpn"))
        assertTrue(realityTls.getJSONObject("reality").getBoolean("enabled"))
    }

    class FakeConnectionOwner {
        var userId: Int = 999
        var userName: String? = null
        var androidPackageName: String? = null
        var processPath: String? = null
    }

    @Test
    fun `SingBoxLibboxCoreEngine builds non-null ConnectionOwner and supports legacy int UID`() {
        val parsed = com.example.core.SingBoxLibboxCoreEngine.extractConnectionOwnerArgs(
            arrayOf<Any?>(6, "172.19.0.1", 51608, "1.1.1.1", 443)
        )
        assertEquals(6, parsed.ipProto)
        assertEquals("172.19.0.1", parsed.srcAddr)
        assertEquals(51608, parsed.srcPort)
        assertEquals("1.1.1.1", parsed.dstAddr)
        assertEquals(443, parsed.dstPort)

        val cache = java.util.concurrent.atomic.AtomicReference<com.example.core.SingBoxLibboxCoreEngine.ConnectionOwnerReflection?>(null)
        val owner = com.example.core.SingBoxLibboxCoreEngine.buildConnectionOwnerReturnValue(
            loader = FakeConnectionOwner::class.java.classLoader!!,
            returnType = FakeConnectionOwner::class.java,
            uid = 10245,
            packageName = "org.telegram.messenger",
            cache = cache
        ) as FakeConnectionOwner
        assertEquals(10245, owner.userId)
        assertEquals("org.telegram.messenger", owner.androidPackageName)
        assertEquals("", owner.userName)
        assertEquals("", owner.processPath)
        assertNotNull(cache.get())

        val unknownOwner = com.example.core.SingBoxLibboxCoreEngine.buildConnectionOwnerReturnValue(
            loader = FakeConnectionOwner::class.java.classLoader!!,
            returnType = FakeConnectionOwner::class.java,
            uid = -1,
            packageName = "",
            cache = cache
        ) as FakeConnectionOwner
        assertEquals(-1, unknownOwner.userId)
        assertEquals("", unknownOwner.androidPackageName)

        val legacyInt = com.example.core.SingBoxLibboxCoreEngine.buildConnectionOwnerReturnValue(
            loader = FakeConnectionOwner::class.java.classLoader!!,
            returnType = Int::class.javaPrimitiveType!!,
            uid = 10245,
            packageName = "org.telegram.messenger"
        )
        assertEquals(10245, legacyInt)
    }

    @Test
    fun `CoreConfigGenerators disables strict_route on modern Android schema and sanitizes DNS entries`() {
        val cleaned = com.example.core.CoreConfigGenerators.parseDnsList(
            "https://1.1.1.1/dns-query, 8.8.8.8:53, tls://dns.google, 2606:4700:4700::1111, [2001:4860:4860::8888]:853",
            allowIpv6 = false
        )
        assertEquals(listOf("1.1.1.1", "8.8.8.8", "dns.google"), cleaned)

        val cleanedWithIpv6 = com.example.core.CoreConfigGenerators.parseDnsList(
            "1.1.1.1:53, 2606:4700:4700::1111, [2001:4860:4860::8888]:853",
            allowIpv6 = true
        )
        assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111", "2001:4860:4860::8888"), cleanedWithIpv6)

        val profile = VpnProfileSpec(
            stableKey = "sb-strict-test",
            name = "SB Test",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "edge.example.com",
            serverPort = 443,
            dnsServers = "https://1.1.1.1/dns-query, 8.8.8.8:53, 2606:4700:4700::1111",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"network":"ws","security":"tls"}"""
        )
        val json = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                profile = profile,
                settings = CoreSettings(coreBackendMode = CoreBackendMode.SINGBOX, enableIpv6 = false),
                useModernSchema = true
            )
        )
        val tun = json.getJSONArray("inbounds").getJSONObject(0)
        assertFalse(tun.getBoolean("strict_route"))
        assertEquals("gvisor", tun.getString("stack"))
        val dnsServers = json.getJSONObject("dns").getJSONArray("servers")
        assertEquals("1.1.1.1", dnsServers.getJSONObject(0).getString("server"))
        assertEquals("8.8.8.8", dnsServers.getJSONObject(1).getString("server"))
        val routeRules = json.getJSONObject("route").getJSONArray("rules")
        val hasProtocolDnsHijack = (0 until routeRules.length()).any { idx ->
            val r = routeRules.getJSONObject(idx)
            r.optString("protocol") == "dns" && r.optString("action") == "hijack-dns"
        }
        val hasPort53Hijack = (0 until routeRules.length()).any { idx ->
            val r = routeRules.getJSONObject(idx)
            r.optInt("port", -1) == 53 && r.optString("action") == "hijack-dns"
        }
        assertTrue(hasProtocolDnsHijack)
        assertTrue(hasPort53Hijack)
    }

    @Test
    fun `SingBoxLibboxCoreEngine filters LocalDNS addresses by family without confusing NODATA`() {
        val v4 = java.net.InetAddress.getByName("1.2.3.4")
        val v6 = java.net.InetAddress.getByName("2606:4700:4700::1111")
        val v6Str = v6.hostAddress!!
        assertEquals(
            listOf("1.2.3.4"),
            com.example.core.SingBoxLibboxCoreEngine.filterLocalDnsAddresses(listOf(v4, v6), "ip4")
        )
        assertEquals(
            listOf(v6Str),
            com.example.core.SingBoxLibboxCoreEngine.filterLocalDnsAddresses(listOf(v4, v6), "ip6")
        )
        assertTrue(
            com.example.core.SingBoxLibboxCoreEngine.filterLocalDnsAddresses(listOf(v4), "ip6").isEmpty()
        )
        assertEquals(
            listOf("1.2.3.4", v6Str),
            com.example.core.SingBoxLibboxCoreEngine.filterLocalDnsAddresses(listOf(v4, v6), "ip")
        )
    }

    class FakeStringBox(private val valueStr: String) {
        fun getValue(): String = valueStr
    }

    class FakeRoutePrefix(private val addr: String, private val pfx: Int) {
        fun address(): String = addr
        fun prefix(): Int = pfx
        fun string(): String = "$addr/$pfx"
    }

    class FakeRoutePrefixIterator(items: List<FakeRoutePrefix>) {
        private val iter = items.iterator()
        fun hasNext(): Boolean = iter.hasNext()
        fun next(): FakeRoutePrefix = iter.next()
    }

    class FakeTunOptions {
        fun getDNSServerAddress(): FakeStringBox = FakeStringBox("172.19.0.2")
        fun getInet4Address(): FakeRoutePrefixIterator =
            FakeRoutePrefixIterator(listOf(FakeRoutePrefix("172.19.0.1", 30)))
        fun getInet4RouteAddress(): FakeRoutePrefixIterator =
            FakeRoutePrefixIterator(listOf(FakeRoutePrefix("0.0.0.0", 0)))
        fun getInet4RouteExcludeAddress(): FakeRoutePrefixIterator =
            FakeRoutePrefixIterator(listOf(FakeRoutePrefix("192.168.0.0", 16), FakeRoutePrefix("10.0.0.0", 8)))
    }

    @Test
    fun `SingBoxLibboxCoreEngine extracts TunOptions DNS server routes and peer IPv4 accurately`() {
        assertEquals("172.19.0.2", com.example.core.SingBoxLibboxCoreEngine.deriveTunPeerIpv4("172.19.0.1/30"))
        assertEquals("10.8.0.3", com.example.core.SingBoxLibboxCoreEngine.deriveTunPeerIpv4("10.8.0.2/24"))
        assertNull(com.example.core.SingBoxLibboxCoreEngine.deriveTunPeerIpv4("invalid"))

        val fakeOpts = FakeTunOptions()
        assertEquals(
            listOf("172.19.0.2"),
            com.example.core.SingBoxLibboxCoreEngine.extractDnsServersFromTunOptions(fakeOpts)
        )
        assertEquals(
            listOf("172.19.0.1/30"),
            com.example.core.SingBoxLibboxCoreEngine.extractCidrsFromTunOptions(fakeOpts, "getInet4Address")
        )
        assertEquals(
            listOf("0.0.0.0/0"),
            com.example.core.SingBoxLibboxCoreEngine.extractCidrsFromTunOptions(fakeOpts, "getInet4RouteAddress")
        )
        assertEquals(
            listOf("192.168.0.0/16", "10.0.0.0/8"),
            com.example.core.SingBoxLibboxCoreEngine.extractCidrsFromTunOptions(fakeOpts, "getInet4RouteExcludeAddress")
        )
    }

    @Test
    fun `CoreConfigGenerators emits upstream sing-box 1_15 masque-client fields and preserves raw endpoint`() {
        val settings = CoreSettings(
            coreBackendMode = CoreBackendMode.SINGBOX,
            singBoxSniffing = false
        )
        val masqueProfile = VpnProfileSpec(
            stableKey = "masque-sb-1",
            name = "MASQUE Auth + mTLS",
            protocol = VpnProtocol.MASQUE.code,
            serverHost = "masque.example.org",
            serverPort = 443,
            sni = "masque.example.org",
            authUsername = "alice",
            authToken = "secret123",
            clientCertPem = "-----BEGIN CERTIFICATE-----\nCERT\n-----END CERTIFICATE-----",
            clientKeyPem = "-----BEGIN PRIVATE KEY-----\nKEY\n-----END PRIVATE KEY-----"
        )
        val fullJsonStr = com.example.core.CoreConfigGenerators.buildSingBoxJson(masqueProfile, settings)
        val fullJson = org.json.JSONObject(fullJsonStr)
        val ep = fullJson.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("masque-client", ep.getString("type"))
        assertFalse(ep.getBoolean("system"))
        assertEquals("alice", ep.getString("username"))
        assertEquals("secret123", ep.getString("password"))
        val expectedBasic = "Basic " + java.util.Base64.getEncoder().encodeToString("alice:secret123".toByteArray())
        assertEquals(expectedBasic, ep.getJSONObject("headers").getString("Proxy-Authorization"))
        val tls = ep.getJSONObject("tls")
        assertTrue(tls.getString("client_certificate").contains("BEGIN CERTIFICATE"))
        assertTrue(tls.getString("client_key").contains("BEGIN PRIVATE KEY"))

        // Minimal fallback strips optional sing-box 1.15 fields including disable_capsule_context_id & system
        val withExtraField = org.json.JSONObject(fullJsonStr).apply {
            getJSONArray("endpoints").getJSONObject(0).put("disable_capsule_context_id", true)
        }.toString()
        val minimalJson = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildMinimalSingBoxMasqueJson(withExtraField)
        )
        val minEp = minimalJson.getJSONArray("endpoints").getJSONObject(0)
        assertFalse(minEp.has("disable_capsule_context_id"))
        assertFalse(minEp.has("system"))
        assertFalse(minEp.has("protocol"))

        // Native sing-box masque-client JSON imported by MasqueConfigParser preserves rawEndpoint & address[]
        val rawSingBoxEndpointJson = """
            {
              "endpoints": [
                {
                  "type": "masque-client",
                  "tag": "warp-masque",
                  "server": "engage.cloudflareclient.com",
                  "server_port": 2408,
                  "address": ["172.16.0.2/32", "2606:4700:110::2/128"],
                  "http2_connect_mode": "extended",
                  "tls": { "enabled": true, "server_name": "consumer-masque.cloudflareclient.com" }
                }
              ]
            }
        """.trimIndent()
        val parsed = com.example.data.subscription.MasqueConfigParser.parseSubscriptionResponse(
            sourceUrl = "https://example.com/sub.json",
            headers = emptyMap(),
            rawBody = rawSingBoxEndpointJson,
            subscriptionId = 1L
        )
        assertEquals(1, parsed.profiles.size)
        val imported = parsed.profiles[0]
        assertEquals("172.16.0.2/32", imported.clientIpv4)
        assertEquals("2606:4700:110::2/128", imported.clientIpv6)
        val rendered = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(imported.toCoreProfile(), settings)
        )
        val preservedEp = rendered.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("extended", preservedEp.getString("http2_connect_mode"))
        assertFalse(preservedEp.getBoolean("system"))

        // Leading slash in gRPC serviceName is trimmed cleanly
        val grpcSlashProfile = VpnProfileSpec(
            stableKey = "grpc-slash",
            name = "gRPC Slash",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "edge.example.com",
            serverPort = 443,
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"network":"grpc","security":"tls","serviceName":"/tun-service"}"""
        )
        val grpcJson = org.json.JSONObject(com.example.core.CoreConfigGenerators.buildSingBoxJson(grpcSlashProfile, settings))
        assertEquals(
            "tun-service",
            grpcJson.getJSONArray("outbounds").getJSONObject(0).getJSONObject("transport").getString("service_name")
        )
    }

    class FakeModernCommandClientOptions {
        val addedCommands = mutableListOf<Int>()
        var recordedStatusInterval: Long = 0L
        fun addCommand(cmd: Int) {
            addedCommands.add(cmd)
        }
        fun setStatusInterval(interval: Long) {
            recordedStatusInterval = interval
        }
    }

    class FakeLegacyCommandClientOptions {
        var recordedCommand: Int = -1
        var recordedStatusInterval: Long = 0L
        fun setCommand(cmd: Int) {
            recordedCommand = cmd
        }
        fun setStatusInterval(interval: Long) {
            recordedStatusInterval = interval
        }
    }

    class FakeLogEntry(private val lvl: Int, private val msg: String) {
        fun getLevel(): Int = lvl
        fun getMessage(): String = msg
        override fun toString(): String = "io.nekohasekai.libbox.LogEntry@deadbeef"
    }

    @Test
    fun `SingBoxLibboxCoreEngine configures CommandClientOptions addCommand and extracts LogEntry messages`() {
        val modern = FakeModernCommandClientOptions()
        assertTrue(
            com.example.core.SingBoxLibboxCoreEngine.configureCommandClientOptions(
                options = modern,
                command = 0,
                statusIntervalNs = 5_000_000_000L
            )
        )
        assertEquals(listOf(0), modern.addedCommands)
        assertEquals(5_000_000_000L, modern.recordedStatusInterval)

        val legacy = FakeLegacyCommandClientOptions()
        assertTrue(
            com.example.core.SingBoxLibboxCoreEngine.configureCommandClientOptions(
                options = legacy,
                command = 0,
                statusIntervalNs = 5_000_000_000L
            )
        )
        assertEquals(0, legacy.recordedCommand)
        assertEquals(5_000_000_000L, legacy.recordedStatusInterval)

        assertEquals(
            "plain log line",
            com.example.core.SingBoxLibboxCoreEngine.extractLibboxLogLine("  plain log line  ")
        )
        assertEquals(
            "ERROR outbound/vless: dial tcp timeout",
            com.example.core.SingBoxLibboxCoreEngine.extractLibboxLogLine(
                FakeLogEntry(lvl = 2, msg = "outbound/vless: dial tcp timeout")
            )
        )
        assertEquals(
            "+0300 2026-12-28 09:06:22 ERROR tls handshake failed",
            com.example.core.SingBoxLibboxCoreEngine.extractLibboxLogLine(
                FakeLogEntry(lvl = 2, msg = "+0300 2026-12-28 09:06:22 ERROR tls handshake failed")
            )
        )
        assertEquals("", com.example.core.SingBoxLibboxCoreEngine.extractLibboxLogLine(null))
    }

    class FakeLongCommandClientOptions {
        val addedCommands = mutableListOf<Long>()
        var recordedStatusInterval: Long = 0L
        fun addCommand(cmd: Long) {
            addedCommands.add(cmd)
        }
        fun setStatusInterval(interval: Long) {
            recordedStatusInterval = interval
        }
    }

    @Test
    fun `sing-box gRPC config enforces h2 ALPN preserves multi-segment paths supports authority and IPv6 fallback`() {
        val longOpts = FakeLongCommandClientOptions()
        assertTrue(
            com.example.core.SingBoxLibboxCoreEngine.configureCommandClientOptions(
                options = longOpts,
                command = 0,
                statusIntervalNs = 5_000_000_000L
            )
        )
        assertEquals(listOf(0L), longOpts.addedCommands)

        val multiSegProfile = VpnProfileSpec(
            stableKey = "grpc-multi",
            name = "gRPC Multi",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "hs.example.com",
            serverPort = 443,
            sni = "",
            alpn = "http/1.1,h2,h3",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"network":"grpc","security":"tls","serviceName":"/custom/grpc-path","authority":"fn.example.com"}"""
        )
        val ipv6Settings = CoreSettings(enableIpv6 = true)
        val rendered = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(multiSegProfile, ipv6Settings)
        )
        val out = rendered.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("/custom/grpc-path", out.getJSONObject("transport").getString("service_name"))
        assertEquals("fn.example.com", out.getJSONObject("tls").getString("server_name"))
        val alpn = out.getJSONObject("tls").getJSONArray("alpn")
        assertEquals(1, alpn.length())
        assertEquals("h2", alpn.getString(0))

        val tunAddrs = rendered.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address")
        assertEquals(2, tunAddrs.length())
        assertEquals("fdfe:dcba:9876::1/126", tunAddrs.getString(1))

        // When IPv6 is enabled, AAAA must NOT be short-circuited to predefined NOERROR
        val ipv6DnsRules = rendered.getJSONObject("dns").getJSONArray("rules")
        assertEquals(1, ipv6DnsRules.length())
        assertEquals("hs.example.com", ipv6DnsRules.getJSONObject(0).getJSONArray("domain").getString(0))
    }

    @Test
    fun `sing-box normalizes random uTLS fp on gRPC uses DoH or custom UDP DNS and preserves plus in VLESS URI`() {
        val grpcRandomFpProfile = VpnProfileSpec(
            stableKey = "grpc-random-fp",
            name = "gRPC Random FP",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "hs.rdsserver.ru",
            serverPort = 443,
            sni = "fn.rdsserver.ru",
            dnsServers = "8.8.8.8,77.88.8.8",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"network":"grpc","security":"tls","serviceName":"gcore-service","fp":"random"}"""
        )
        val rendered = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(
                grpcRandomFpProfile,
                CoreSettings(enableIpv6 = false)
            )
        )
        val out = rendered.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("chrome", out.getJSONObject("tls").getJSONObject("utls").getString("fingerprint"))

        val dnsServers = rendered.getJSONObject("dns").getJSONArray("servers")
        val dohDns = dnsServers.getJSONObject(0)
        assertEquals("https", dohDns.getString("type"))
        assertEquals("8.8.8.8", dohDns.getString("server"))
        assertEquals(443, dohDns.getInt("server_port"))
        val customUdpDns = dnsServers.getJSONObject(1)
        assertEquals("udp", customUdpDns.getString("type"))
        assertEquals("77.88.8.8", customUdpDns.getString("server"))
        assertEquals(53, customUdpDns.getInt("server_port"))

        // Literal '+' in VLESS URI query params (e.g. Base64 keys) must not turn into spaces
        val vlessUri = "vless://11111111-2222-3333-4444-555555555555@hs.example.com:443" +
            "?type=grpc&security=tls&serviceName=svc%2Fname&encryption=mlkem768x25519plus.native.0rtt.Ab+Cd/Ef==#Test%20Node"
        val parsed = com.example.data.subscription.MasqueConfigParser.parseProfiles(vlessUri, null, "VLESS")
        assertEquals(1, parsed.size)
        val meta = org.json.JSONObject(parsed[0].protocolMetaJson)
        assertEquals("mlkem768x25519plus.native.0rtt.Ab+Cd/Ef==", meta.getString("encryption"))
        assertEquals("svc/name", meta.getString("serviceName"))
        assertEquals("Test Node", parsed[0].name)

        // Even if singBoxMuxEnabled=true, sing-mux (sp.mux.sing-box.arpa:444) MUST NOT be emitted
        // for gRPC, Xray JSON outbounds, or VLESS PQ encryption profiles.
        val muxSettings = CoreSettings(singBoxMuxEnabled = true)
        val grpcMuxOut = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(grpcRandomFpProfile, muxSettings)
        ).getJSONArray("outbounds").getJSONObject(0)
        assertFalse(grpcMuxOut.has("multiplex"))

        val xrayWsProfile = VpnProfileSpec(
            stableKey = "xray-ws-pq",
            name = "Xray WS PQ",
            protocol = VpnProtocol.VLESS.code,
            serverHost = "hs.rdsserver.ru",
            serverPort = 8443,
            sni = "fn.rdsserver.ru",
            authToken = "11111111-2222-3333-4444-555555555555",
            protocolMetaJson = """{"sourceFormat":"xray-outbound","network":"ws","security":"tls","path":"/httpupath","encryption":"mlkem768x25519plus.native.0rtt.TESTKEY"}"""
        )
        val xrayWsOut = org.json.JSONObject(
            com.example.core.CoreConfigGenerators.buildSingBoxJson(xrayWsProfile, muxSettings)
        ).getJSONArray("outbounds").getJSONObject(0)
        assertFalse(xrayWsOut.has("multiplex"))
    }
}


