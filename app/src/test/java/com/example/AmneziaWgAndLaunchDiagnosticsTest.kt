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
}
