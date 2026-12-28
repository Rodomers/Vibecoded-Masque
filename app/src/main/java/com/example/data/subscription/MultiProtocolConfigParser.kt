package com.example.data.subscription

import com.example.data.local.MasqueProfileEntity
import com.example.data.model.VpnProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Inflater

/**
 * Multi-protocol VPN profile parser covering all major 3x-ui / Xray / sing-box / WireGuard / AmneziaWG
 * share URI schemes, JSON outbounds, Clash YAML proxies, and WireGuard/AmneziaWG INI blocks.
 */
object MultiProtocolConfigParser {

    private val URI_SCHEMES = listOf(
        "vless://",
        "vmess://",
        "trojan://",
        "ss://",
        "hy2://",
        "hysteria2://",
        "tuic://",
        "wireguard://",
        "wg://",
        "awg://",
        "vpn://",
        "socks://",
        "socks5://"
    )

    fun isWireGuardIni(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("[interface]") && lower.contains("[peer]")
    }

    fun parseSingleUri(
        line: String,
        subscriptionId: Long?,
        fallbackName: String
    ): MasqueProfileEntity? {
        val lower = line.lowercase()
        val matched = URI_SCHEMES.firstOrNull { lower.startsWith(it) } ?: return null
        return when (matched) {
            "vless://" -> parseVlessUri(line, subscriptionId, fallbackName)
            "vmess://" -> parseVmessUri(line, subscriptionId, fallbackName)
            "trojan://" -> parseTrojanUri(line, subscriptionId, fallbackName)
            "ss://" -> parseShadowsocksUri(line, subscriptionId, fallbackName)
            "hy2://", "hysteria2://" -> parseHysteria2Uri(line, subscriptionId, fallbackName)
            "tuic://" -> parseTuicUri(line, subscriptionId, fallbackName)
            "wireguard://", "wg://", "awg://" -> parseWireGuardUri(line, subscriptionId, fallbackName, forceAwg = matched == "awg://")
            "vpn://" -> parseAmneziaVpnUri(line, subscriptionId, fallbackName)
            "socks://", "socks5://" -> parseSocksUri(line, subscriptionId, fallbackName)
            else -> null
        }
    }

    /**
     * Parses AmneziaVPN / AmneziaWG `vpn://` links from subscriptions or direct shares.
     * Supports:
     * 1. `vpn://<base64url-of-INI>` (used by 3x-ui / Remnawave / Marzban subscriptions)
     * 2. Official AmneziaVPN `vpn://<base64url-of-Qt-qCompress-JSON>` (4-byte BE length + zlib JSON)
     * 3. `vpn://<base64url-of-plain-JSON>` containing `last_config` or `containers[].awg.last_config`
     */
    private fun parseAmneziaVpnUri(
        line: String,
        subscriptionId: Long?,
        fallbackName: String
    ): MasqueProfileEntity? {
        return runCatching {
            val withoutScheme = line.substring("vpn://".length).trim()
            val fragmentName = withoutScheme.substringAfter("#", "").let(::decodeUrl).trim().ifBlank { null }
            val encodedPayload = withoutScheme.substringBefore("#").trim()
            val rawBytes = decodeBase64Bytes(encodedPayload) ?: return@runCatching null

            // Case 1: Plain UTF-8 WireGuard / AmneziaWG INI directly inside base64
            val directUtf8 = String(rawBytes, StandardCharsets.UTF_8)
            if (isWireGuardIni(directUtf8)) {
                return@runCatching parseWireGuardIni(directUtf8, subscriptionId, fragmentName ?: fallbackName)
            }

            // Case 2: Plain JSON or Qt qCompress (4-byte big-endian length header + zlib stream)
            val jsonCandidate = if (directUtf8.trimStart().startsWith("{")) {
                directUtf8
            } else {
                inflateAmneziaPayload(rawBytes)
            } ?: return@runCatching null

            if (isWireGuardIni(jsonCandidate)) {
                return@runCatching parseWireGuardIni(jsonCandidate, subscriptionId, fragmentName ?: fallbackName)
            }

            val root = JSONObject(jsonCandidate)
            val descName = fragmentName
                ?: root.optString("description").trim().ifBlank { null }
                ?: root.optString("name").trim().ifBlank { null }
                ?: fallbackName

            val extractedIni = extractIniFromAmneziaJson(root)
            if (!extractedIni.isNullOrBlank()) {
                return@runCatching parseWireGuardIni(extractedIni, subscriptionId, descName)
            }
            null
        }.getOrNull()
    }

    private fun inflateAmneziaPayload(bytes: ByteArray): String? {
        if (bytes.size < 6) return null
        // Try Qt qCompress (skip 4-byte BE uncompressed size header) first, then raw zlib from offset 0
        for (offset in listOf(4, 0)) {
            if (bytes.size <= offset) continue
            val result = runCatching {
                val inflater = Inflater()
                try {
                    inflater.setInput(bytes, offset, bytes.size - offset)
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    var safety = 0
                    while (!inflater.finished() && safety < 256) {
                        val n = inflater.inflate(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        safety++
                    }
                    out.toString("UTF-8").takeIf { it.isNotBlank() }
                } finally {
                    inflater.end()
                }
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun extractIniFromAmneziaJson(root: JSONObject): String? {
        fun enrichIniFromJson(ini: String, metaObj: JSONObject?): String {
            if (metaObj == null) return ini
            val lowerIni = ini.lowercase()
            val extraPeerLines = mutableListOf<String>()
            val hasPsk = lowerIni.contains("presharedkey") ||
                lowerIni.contains("preshared_key") ||
                lowerIni.contains("pre_shared_key") ||
                Regex("""(?m)^\s*psk\s*=""").containsMatchIn(lowerIni)
            if (!hasPsk) {
                val psk = listOf("preshared_key", "pre_shared_key", "presharedKey", "psk")
                    .firstNotNullOfOrNull { k -> metaObj.optString(k).trim().takeIf { it.isNotBlank() } }
                if (psk != null) extraPeerLines.add("PreSharedKey = $psk")
            }
            val hasKeepalive = lowerIni.contains("persistentkeepalive") ||
                lowerIni.contains("persistent_keepalive")
            if (!hasKeepalive) {
                val ka = listOf("persistent_keepalive", "persistentKeepalive", "persistent_keepalive_interval")
                    .firstNotNullOfOrNull { k -> metaObj.optString(k).trim().takeIf { it.isNotBlank() && it != "0" } }
                if (ka != null) extraPeerLines.add("PersistentKeepalive = $ka")
            }
            val hasHp = lowerIni.contains("headerprotection") || lowerIni.contains("header_protection")
            if (!hasHp) {
                listOf("header_protection_key", "headerProtectionKey", "header_protection", "j1", "j2", "j3", "itime")
                    .forEach { k ->
                        val v = metaObj.optString(k).trim()
                        if (v.isNotBlank() && !lowerIni.contains(k.lowercase())) {
                            // Append under [Interface] so dropped-key diagnostics can report unsupported AWG 3.0 fields
                            extraPeerLines.add("#extra_iface:$k=$v")
                        }
                    }
            }
            if (extraPeerLines.isEmpty()) return ini
            val peerOnly = extraPeerLines.filterNot { it.startsWith("#extra_iface:") }
            val ifaceOnly = extraPeerLines.filter { it.startsWith("#extra_iface:") }
                .map { it.removePrefix("#extra_iface:") }
            var out = ini.trimEnd()
            if (ifaceOnly.isNotEmpty() && out.contains("[Peer]", ignoreCase = true)) {
                val idx = out.indexOf("[Peer]", ignoreCase = true)
                out = out.substring(0, idx).trimEnd() + "\n" + ifaceOnly.joinToString("\n") + "\n\n" + out.substring(idx)
            }
            if (peerOnly.isNotEmpty()) {
                out = out + "\n" + peerOnly.joinToString("\n")
            }
            return out
        }

        fun tryExtractFromLastConfig(rawLastConfig: String?): String? {
            if (rawLastConfig.isNullOrBlank()) return null
            if (isWireGuardIni(rawLastConfig)) return rawLastConfig
            return runCatching {
                val inner = JSONObject(rawLastConfig)
                val cfg = inner.optString("config")
                if (isWireGuardIni(cfg)) enrichIniFromJson(cfg, inner) else null
            }.getOrNull()
        }

        tryExtractFromLastConfig(root.optString("last_config"))?.let { return it }
        tryExtractFromLastConfig(root.optString("config"))?.let { return it }

        val containers = root.optJSONArray("containers") ?: return null
        for (i in 0 until containers.length()) {
            val container = containers.optJSONObject(i) ?: continue
            for (protoKey in listOf("awg", "wireguard", "wg")) {
                val protoObj = container.optJSONObject(protoKey) ?: continue
                tryExtractFromLastConfig(protoObj.optString("last_config"))?.let { return it }
                tryExtractFromLastConfig(protoObj.optString("config"))?.let { return it }
            }
        }
        return null
    }

    /**
     * Parses WireGuard or AmneziaWG INI configuration (`[Interface]` + `[Peer]`).
     * Automatically classifies as `AMNEZIA_WG` when any AmneziaWG obfuscation parameter
     * (`Jc`, `Jmin`, `Jmax`, `S1`, `S2`, `H1`..`H4`) is present.
     */
    fun parseWireGuardIni(
        rawIni: String,
        subscriptionId: Long?,
        fallbackName: String
    ): MasqueProfileEntity? {
        var section = ""
        val iface = mutableMapOf<String, String>()
        val peer = mutableMapOf<String, String>()
        var commentName: String? = null

        rawIni.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return@forEach
            if (trimmed.startsWith("#") || trimmed.startsWith(";")) {
                if (commentName == null) {
                    val candidate = trimmed.trimStart('#', ';').trim()
                    if (candidate.length in 2..60 && !candidate.contains("=")) {
                        commentName = candidate
                    }
                }
                return@forEach
            }
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                section = trimmed.substring(1, trimmed.length - 1).trim().lowercase()
                return@forEach
            }
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val key = trimmed.substring(0, eq).trim().lowercase()
                val value = trimmed.substring(eq + 1).trim()
                when (section) {
                    "interface" -> iface[key] = value
                    "peer" -> peer[key] = value
                }
            }
        }

        val privateKey = iface["privatekey"].orEmpty()
        val publicKey = peer["publickey"].orEmpty()
        val endpointRaw = peer["endpoint"].orEmpty()
        if (privateKey.isBlank() || publicKey.isBlank() || endpointRaw.isBlank()) return null

        val (host, port) = splitHostPort(endpointRaw)
        if (!isValidHost(host)) return null
        val effectivePort = port?.takeIf { it in 1..65535 } ?: 51820

        val awgKeys = listOf(
            "jc", "jmin", "jmax",
            "s1", "s2", "s3", "s4",
            "h1", "h2", "h3", "h4",
            "i1", "i2", "i3", "i4", "i5",
            "j1", "j2", "j3", "itime"
        )
        val hasAwgParams = awgKeys.any { !iface[it].isNullOrBlank() }
        val protocol = if (hasAwgParams) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD

        val addresses = iface["address"].orEmpty().split(",").map { it.trim() }.filter { it.isNotBlank() }
        val ipv4 = addresses.firstOrNull { !it.contains(":") } ?: "10.66.66.2/32"
        val ipv6 = addresses.firstOrNull { it.contains(":") }.orEmpty()
        val dns = iface["dns"]?.ifBlank { null } ?: "1.1.1.1, 8.8.8.8"
        val mtu = iface["mtu"]?.toIntOrNull()?.coerceIn(1200, 1500) ?: 1280
        val name = commentName ?: "${protocol.displayName} ($host)"

        val pskValue = listOf("presharedkey", "preshared_key", "pre_shared_key", "psk")
            .firstNotNullOfOrNull { peer[it]?.takeIf(String::isNotBlank) }
        val keepaliveValue = listOf("persistentkeepalive", "persistent_keepalive", "persistent_keepalive_interval")
            .firstNotNullOfOrNull { peer[it]?.toIntOrNull() }
        val meta = JSONObject().apply {
            put("privateKey", privateKey)
            put("publicKey", publicKey)
            pskValue?.let { put("presharedKey", it) }
            put("allowedIps", peer["allowedips"]?.ifBlank { null } ?: peer["allowed_ips"]?.ifBlank { null } ?: "0.0.0.0/0, ::/0")
            keepaliveValue?.let { put("persistentKeepalive", it) }
            iface["reserved"]?.takeIf { it.isNotBlank() }?.let { put("reserved", it) }
            awgKeys.forEach { k ->
                iface[k]?.takeIf { it.isNotBlank() }?.let { put(k, it) }
            }
            put("rawIni", rawIni.replace("\r\n", "\n").replace("\r", "\n").trim())
        }

        return MasqueProfileEntity(
            subscriptionId = subscriptionId,
            stableKey = buildStableKey(protocol.code, host, effectivePort, name),
            name = name.ifBlank { fallbackName },
            protocol = protocol.code,
            serverHost = host,
            serverPort = effectivePort,
            sni = host,
            connectIpPath = "",
            transport = "udp",
            clientIpv4 = ipv4,
            clientIpv6 = ipv6,
            mtu = mtu,
            dnsServers = dns,
            clientKeyPem = privateKey,
            serverPublicKey = publicKey,
            protocolMetaJson = meta.toString(),
            rawConfigSource = if (hasAwgParams) "awg-ini" else "wg-ini"
        )
    }

    /**
     * Parses non-MASQUE Xray / sing-box outbound JSON objects (`vless`, `vmess`, `trojan`,
     * `shadowsocks`, `hysteria2`, `tuic`, `wireguard`, `socks`, `http`).
     */
    fun parseJsonOutbound(
        outbound: JSONObject,
        subscriptionId: Long?,
        fallbackName: String,
        inheritedRemarks: String? = null,
        inheritedDns: String = ""
    ): MasqueProfileEntity? {
        val rawProto = outbound.optString("protocol")
            .ifBlank { outbound.optString("type") }
            .trim()
            .lowercase()

        val protocol = when (rawProto) {
            "vless" -> VpnProtocol.VLESS
            "vmess" -> VpnProtocol.VMESS
            "trojan" -> VpnProtocol.TROJAN
            "shadowsocks", "ss" -> VpnProtocol.SHADOWSOCKS
            "hysteria2", "hy2" -> VpnProtocol.HYSTERIA2
            "tuic" -> VpnProtocol.TUIC
            "wireguard", "wg" -> {
                val hasAwg = outbound.has("jc") || outbound.optJSONObject("settings")?.has("jc") == true
                if (hasAwg) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD
            }
            "amneziawg", "awg" -> VpnProtocol.AMNEZIA_WG
            "socks", "socks5" -> VpnProtocol.SOCKS
            "http" -> VpnProtocol.HTTP
            else -> return null
        }

        val settings = outbound.optJSONObject("settings")
        val stream = outbound.optJSONObject("streamSettings")
        val tls = stream?.optJSONObject("tlsSettings")
            ?: stream?.optJSONObject("realitySettings")
            ?: outbound.optJSONObject("tls")

        // Locate server host & port across Xray (`vnext`/`servers`/`peers`) and sing-box (`server`/`server_port`) schemas
        val firstVnext = settings?.optJSONArray("vnext")?.optJSONObject(0)
        val firstServer = settings?.optJSONArray("servers")?.optJSONObject(0)
        val firstPeer = settings?.optJSONArray("peers")?.optJSONObject(0)

        val rawEndpoint = outbound.optString("server")
            .ifBlank { firstVnext?.optString("address").orEmpty() }
            .ifBlank { firstServer?.optString("address").orEmpty() }
            .ifBlank { firstPeer?.optString("endpoint").orEmpty() }
            .ifBlank { settings?.optString("address").orEmpty() }
            .trim()

        if (rawEndpoint.isBlank()) return null
        val (host, parsedPort) = splitHostPort(rawEndpoint)
        if (!isValidHost(host)) return null

        val port = listOf(
            outbound.optInt("server_port", -1),
            outbound.optInt("port", -1),
            firstVnext?.optInt("port", -1) ?: -1,
            firstServer?.optInt("port", -1) ?: -1,
            settings?.optInt("port", -1) ?: -1,
            parsedPort ?: -1
        ).firstOrNull { it in 1..65535 } ?: 443

        val outboundTag = outbound.optString("tag").trim()
        val meaningfulTag = outboundTag.takeUnless {
            it.equals("proxy", ignoreCase = true) ||
                it.equals("direct", ignoreCase = true) ||
                it.equals("block", ignoreCase = true)
        }.orEmpty()
        val name = outbound.optString("name")
            .ifBlank { outbound.optString("remarks") }
            .ifBlank { inheritedRemarks.orEmpty() }
            .ifBlank { meaningfulTag }
            .ifBlank { fallbackName }
            .trim()

        val sni = tls?.optString("serverName").orEmpty()
            .ifBlank { tls?.optString("server_name").orEmpty() }
            .ifBlank { stream?.optJSONObject("grpcSettings")?.optString("authority").orEmpty() }
            .ifBlank { host }

        val network = stream?.optString("network").orEmpty()
            .ifBlank { outbound.optJSONObject("transport")?.optString("type").orEmpty() }
            .ifBlank { if (protocol in setOf(VpnProtocol.HYSTERIA2, VpnProtocol.TUIC, VpnProtocol.WIREGUARD, VpnProtocol.AMNEZIA_WG)) "udp" else "tcp" }

        val firstUser = firstVnext?.optJSONArray("users")?.optJSONObject(0)
            ?: firstServer?.optJSONArray("users")?.optJSONObject(0)

        val authToken = listOf(
            firstUser?.optString("id").orEmpty(),
            firstUser?.optString("pass").orEmpty(),
            firstServer?.optString("password").orEmpty(),
            settings?.optString("id").orEmpty(),
            settings?.optString("uuid").orEmpty(),
            settings?.optString("password").orEmpty(),
            settings?.optString("pass").orEmpty(),
            outbound.optString("uuid"),
            outbound.optString("password")
        ).map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()

        val authUser = listOf(
            firstUser?.optString("user").orEmpty(),
            settings?.optString("user").orEmpty(),
            settings?.optString("username").orEmpty(),
            outbound.optString("username")
        ).map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()

        val security = stream?.optString("security").orEmpty()
            .ifBlank { if (tls?.optBoolean("enabled", false) == true) "tls" else "" }

        val sbTransport = outbound.optJSONObject("transport")
        val wsSettings = stream?.optJSONObject("wsSettings")
        val grpcSettings = stream?.optJSONObject("grpcSettings")
        val xhttpSettings = stream?.optJSONObject("xhttpSettings") ?: stream?.optJSONObject("splithttpSettings")
        val httpUpgradeSettings = stream?.optJSONObject("httpupgradeSettings")
        val httpSettings = stream?.optJSONObject("httpSettings")
        val tlsSettings = stream?.optJSONObject("tlsSettings")
        val realitySettings = stream?.optJSONObject("realitySettings")

        val extractedPath = listOf(
            wsSettings?.optString("path").orEmpty(),
            xhttpSettings?.optString("path").orEmpty(),
            httpUpgradeSettings?.optString("path").orEmpty(),
            httpSettings?.optString("path").orEmpty(),
            sbTransport?.optString("path").orEmpty()
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val extractedServiceName = listOf(
            grpcSettings?.optString("serviceName").orEmpty(),
            grpcSettings?.optString("service_name").orEmpty(),
            sbTransport?.optString("service_name").orEmpty(),
            sbTransport?.optString("serviceName").orEmpty()
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val extractedAuthority = grpcSettings?.optString("authority").orEmpty().trim()
        val wsHeaders = wsSettings?.optJSONObject("headers")
        val sbHeaders = sbTransport?.optJSONObject("headers")
        val httpHostFromArray = httpSettings?.optJSONArray("host")?.optString(0).orEmpty()
        val sbHostFromArray = sbTransport?.optJSONArray("host")?.optString(0).orEmpty()
        val extractedHost = listOf(
            wsHeaders?.optString("Host").orEmpty(),
            wsHeaders?.optString("host").orEmpty(),
            wsSettings?.optString("host").orEmpty(),
            extractedAuthority,
            xhttpSettings?.optString("host").orEmpty(),
            httpUpgradeSettings?.optString("host").orEmpty(),
            httpHostFromArray,
            sbHeaders?.optString("Host").orEmpty(),
            sbHeaders?.optString("host").orEmpty(),
            sbTransport?.optString("host").takeUnless { it.isNullOrBlank() || it.startsWith("[") }.orEmpty(),
            sbHostFromArray
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val extractedMode = listOf(
            xhttpSettings?.optString("mode").orEmpty(),
            if (grpcSettings?.optBoolean("multiMode", false) == true) "multi" else "",
            sbTransport?.optString("mode").orEmpty()
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val extractedFp = listOf(
            realitySettings?.optString("fingerprint").orEmpty(),
            tlsSettings?.optString("fingerprint").orEmpty(),
            outbound.optJSONObject("tls")?.optJSONObject("utls")?.optString("fingerprint").orEmpty()
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val alpnArray = tlsSettings?.optJSONArray("alpn")
            ?: outbound.optJSONObject("tls")?.optJSONArray("alpn")
        val extractedAlpn = if (alpnArray != null && alpnArray.length() > 0) {
            (0 until alpnArray.length())
                .mapNotNull { i -> alpnArray.optString(i).trim().takeIf { it.isNotBlank() } }
                .joinToString(",")
        } else {
            tlsSettings?.optString("alpn").orEmpty()
                .ifBlank { outbound.optJSONObject("tls")?.optString("alpn").orEmpty() }
                .takeUnless { it.startsWith("[") }
                .orEmpty()
        }

        val extractedEncryption = listOf(
            firstUser?.optString("encryption").orEmpty(),
            settings?.optString("encryption").orEmpty(),
            outbound.optString("encryption")
        ).map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()

        val extractedFlow = listOf(
            firstUser?.optString("flow").orEmpty(),
            settings?.optString("flow").orEmpty(),
            outbound.optString("flow")
        ).map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()

        val extractedMethod = listOf(
            firstServer?.optString("method").orEmpty(),
            settings?.optString("method").orEmpty(),
            outbound.optString("method")
        ).map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()

        val meta = JSONObject().apply {
            put("sourceFormat", if (outbound.has("streamSettings") || outbound.has("settings")) "xray-outbound" else "singbox-outbound")
            put("rawOutbound", outbound)
            if (authToken.isNotBlank()) {
                when (protocol) {
                    VpnProtocol.VLESS, VpnProtocol.VMESS, VpnProtocol.TUIC -> put("uuid", authToken)
                    VpnProtocol.TROJAN, VpnProtocol.SHADOWSOCKS, VpnProtocol.HYSTERIA2 -> put("password", authToken)
                    else -> Unit
                }
            }
            if (security.isNotBlank()) put("security", security)
            if (network.isNotBlank()) put("network", network)
            if (extractedEncryption.isNotBlank()) put("encryption", extractedEncryption)
            if (extractedPath.isNotBlank()) put("path", extractedPath)
            if (extractedHost.isNotBlank()) put("host", extractedHost)
            if (extractedAuthority.isNotBlank()) put("authority", extractedAuthority)
            if (extractedServiceName.isNotBlank()) put("serviceName", extractedServiceName)
            if (extractedMode.isNotBlank()) put("mode", extractedMode)
            if (extractedFp.isNotBlank()) put("fp", extractedFp)
            if (extractedAlpn.isNotBlank()) put("alpn", extractedAlpn)
            if (extractedFlow.isNotBlank()) put("flow", extractedFlow)
            if (extractedMethod.isNotBlank()) put("method", extractedMethod)
            realitySettings?.let { reality ->
                reality.optString("publicKey").takeIf { it.isNotBlank() }?.let { put("pbk", it) }
                reality.optString("shortId").takeIf { it.isNotBlank() }?.let { put("sid", it) }
                reality.optString("spiderX").takeIf { it.isNotBlank() }?.let { put("spx", it) }
            }
        }

        val insecure = tls?.optBoolean("allowInsecure", tls.optBoolean("insecure", false)) ?: false
        val dns = inheritedDns.ifBlank { "1.1.1.1, 8.8.8.8" }

        return MasqueProfileEntity(
            subscriptionId = subscriptionId,
            stableKey = buildStableKey(protocol.code, host, port, name),
            name = name,
            protocol = protocol.code,
            serverHost = host,
            serverPort = port,
            sni = sni,
            connectIpPath = extractedPath,
            transport = network,
            alpn = extractedAlpn,
            mtu = 1280,
            dnsServers = dns,
            authUsername = authUser,
            authToken = authToken,
            insecureSkipVerify = insecure,
            protocolMetaJson = meta.toString(),
            rawConfigSource = "json-${protocol.code}"
        )
    }

    /**
     * Parses a Clash/Mihomo YAML proxy map block into a multi-protocol profile.
     */
    fun parseYamlProxyBlock(
        map: Map<String, String>,
        subscriptionId: Long?,
        fallbackName: String
    ): MasqueProfileEntity? {
        val rawType = map["type"]?.lowercase() ?: return null
        val protocol = when (rawType) {
            "vless" -> VpnProtocol.VLESS
            "vmess" -> VpnProtocol.VMESS
            "trojan" -> VpnProtocol.TROJAN
            "ss", "shadowsocks" -> VpnProtocol.SHADOWSOCKS
            "hysteria2", "hy2" -> VpnProtocol.HYSTERIA2
            "tuic" -> VpnProtocol.TUIC
            "wireguard", "wg" -> if (map.containsKey("jc") || map.containsKey("s1")) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD
            "amneziawg", "awg" -> VpnProtocol.AMNEZIA_WG
            "socks5", "socks" -> VpnProtocol.SOCKS
            "http" -> VpnProtocol.HTTP
            else -> return null
        }

        val server = map["server"] ?: map["host"] ?: return null
        if (!isValidHost(server)) return null
        val port = map["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
        val name = map["name"]?.ifBlank { null } ?: fallbackName
        val sni = map["sni"] ?: map["servername"] ?: server
        val authToken = map["uuid"] ?: map["password"] ?: map["token"].orEmpty()
        val network = map["network"] ?: if (protocol in setOf(VpnProtocol.HYSTERIA2, VpnProtocol.TUIC, VpnProtocol.WIREGUARD, VpnProtocol.AMNEZIA_WG)) "udp" else "tcp"

        val meta = JSONObject()
        map.forEach { (k, v) -> meta.put(k, v) }
        if (!meta.has("security") && (map["tls"] == "true" || protocol == VpnProtocol.TROJAN || protocol == VpnProtocol.HYSTERIA2 || protocol == VpnProtocol.TUIC)) {
            meta.put("security", "tls")
        }

        return MasqueProfileEntity(
            subscriptionId = subscriptionId,
            stableKey = buildStableKey(protocol.code, server, port, name),
            name = name,
            protocol = protocol.code,
            serverHost = server,
            serverPort = port,
            sni = sni,
            connectIpPath = map["path"].orEmpty(),
            transport = network,
            mtu = (map["mtu"]?.toIntOrNull() ?: 1280).coerceIn(1200, 1500),
            dnsServers = map["dns"] ?: "1.1.1.1, 8.8.8.8",
            authUsername = map["username"].orEmpty(),
            authToken = authToken,
            clientKeyPem = map["private-key"] ?: map["private_key"].orEmpty(),
            serverPublicKey = map["public-key"] ?: map["public_key"].orEmpty(),
            insecureSkipVerify = map["skip-cert-verify"]?.equals("true", ignoreCase = true) == true,
            protocolMetaJson = meta.toString(),
            rawConfigSource = "yaml-${protocol.code}"
        )
    }

    private fun parseVlessUri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val uri = URI("https://" + line.substring("vless://".length))
            val host = uri.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: 443
            val uuid = decodeUrl(uri.rawUserInfo.orEmpty())
            if (uuid.isBlank()) return@runCatching null

            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val name = decodeUrl(uri.rawFragment.orEmpty()).trim().ifBlank { fallbackName }
            val sni = params["sni"].orEmpty()
                .ifBlank { params["authority"].orEmpty() }
                .ifBlank { params["host"].orEmpty() }
                .ifBlank { host }
            val network = params["type"].orEmpty().ifBlank { "tcp" }
            val security = params["security"].orEmpty().ifBlank { "none" }

            val meta = JSONObject().apply {
                put("uuid", uuid)
                put("security", security)
                put("network", network)
                put("encryption", params["encryption"].orEmpty().ifBlank { "none" })
                params["flow"]?.takeIf { it.isNotBlank() }?.let { put("flow", it) }
                params["fp"]?.takeIf { it.isNotBlank() }?.let { put("fp", it) }
                params["pbk"]?.takeIf { it.isNotBlank() }?.let { put("pbk", it) }
                params["sid"]?.takeIf { it.isNotBlank() }?.let { put("sid", it) }
                params["spx"]?.takeIf { it.isNotBlank() }?.let { put("spx", it) }
                params["path"]?.takeIf { it.isNotBlank() }?.let { put("path", it) }
                params["host"]?.takeIf { it.isNotBlank() }?.let { put("host", it) }
                params["authority"]?.takeIf { it.isNotBlank() }?.let { put("authority", it) }
                params["servicename"]?.takeIf { it.isNotBlank() }?.let { put("serviceName", it) }
                params["mode"]?.takeIf { it.isNotBlank() }?.let { put("mode", it) }
                params["alpn"]?.takeIf { it.isNotBlank() }?.let { put("alpn", it) }
                params["headerType"]?.takeIf { it.isNotBlank() }?.let { put("headerType", it) }
                params["headertype"]?.takeIf { it.isNotBlank() }?.let { put("headerType", it) }
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.VLESS.code, host, port, name),
                name = name,
                protocol = VpnProtocol.VLESS.code,
                serverHost = host,
                serverPort = port,
                sni = sni,
                connectIpPath = params["path"].orEmpty(),
                transport = "$network/$security",
                alpn = params["alpn"].orEmpty(),
                authToken = uuid,
                serverPublicKey = params["pbk"].orEmpty(),
                insecureSkipVerify = params["allowinsecure"] == "1" || params["insecure"] == "1",
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-vless"
            )
        }.getOrNull()
    }

    private fun parseVmessUri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val encoded = line.substring("vmess://".length).substringBefore("#").trim()
            val decoded = decodeBase64(encoded) ?: return@runCatching null
            val obj = JSONObject(decoded)
            val host = obj.optString("add").trim()
            if (!isValidHost(host)) return@runCatching null
            val port = obj.optString("port").toIntOrNull()?.takeIf { it in 1..65535 } ?: obj.optInt("port", 443)
            val uuid = obj.optString("id").trim()
            if (uuid.isBlank()) return@runCatching null

            val name = obj.optString("ps").trim().ifBlank { fallbackName }
            val sni = obj.optString("sni").ifBlank { obj.optString("host") }.ifBlank { host }
            val net = obj.optString("net").ifBlank { "tcp" }
            val tls = obj.optString("tls").ifBlank { "none" }

            val meta = JSONObject().apply {
                put("uuid", uuid)
                put("aid", obj.optString("aid").toIntOrNull() ?: obj.optInt("aid", 0))
                put("scy", obj.optString("scy").ifBlank { "auto" })
                put("network", net)
                put("security", if (tls.equals("tls", ignoreCase = true)) "tls" else "none")
                put("headerType", obj.optString("type").ifBlank { "none" })
                put("host", obj.optString("host"))
                put("path", obj.optString("path"))
                put("alpn", obj.optString("alpn"))
                put("fp", obj.optString("fp"))
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.VMESS.code, host, port, name),
                name = name,
                protocol = VpnProtocol.VMESS.code,
                serverHost = host,
                serverPort = port,
                sni = sni,
                connectIpPath = obj.optString("path"),
                transport = "$net/$tls",
                alpn = obj.optString("alpn"),
                authToken = uuid,
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-vmess"
            )
        }.getOrNull()
    }

    private fun parseTrojanUri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val uri = URI("https://" + line.substring("trojan://".length))
            val host = uri.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: 443
            val password = decodeUrl(uri.rawUserInfo.orEmpty())
            if (password.isBlank()) return@runCatching null

            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val name = decodeUrl(uri.rawFragment.orEmpty()).trim().ifBlank { fallbackName }
            val sni = params["sni"].orEmpty().ifBlank { params["peer"].orEmpty() }.ifBlank { host }
            val network = params["type"].orEmpty().ifBlank { "tcp" }
            val security = params["security"].orEmpty().ifBlank { "tls" }

            val meta = JSONObject().apply {
                put("password", password)
                put("network", network)
                put("security", security)
                params["path"]?.takeIf { it.isNotBlank() }?.let { put("path", it) }
                params["host"]?.takeIf { it.isNotBlank() }?.let { put("host", it) }
                params["servicename"]?.takeIf { it.isNotBlank() }?.let { put("serviceName", it) }
                params["fp"]?.takeIf { it.isNotBlank() }?.let { put("fp", it) }
                params["alpn"]?.takeIf { it.isNotBlank() }?.let { put("alpn", it) }
                params["pbk"]?.takeIf { it.isNotBlank() }?.let { put("pbk", it) }
                params["sid"]?.takeIf { it.isNotBlank() }?.let { put("sid", it) }
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.TROJAN.code, host, port, name),
                name = name,
                protocol = VpnProtocol.TROJAN.code,
                serverHost = host,
                serverPort = port,
                sni = sni,
                connectIpPath = params["path"].orEmpty(),
                transport = "$network/$security",
                alpn = params["alpn"].orEmpty(),
                authToken = password,
                insecureSkipVerify = params["allowinsecure"] == "1" || params["insecure"] == "1",
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-trojan"
            )
        }.getOrNull()
    }

    private fun parseShadowsocksUri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val withoutScheme = line.substring("ss://".length)
            val fragment = withoutScheme.substringAfter("#", "")
            val name = decodeUrl(fragment).trim().ifBlank { fallbackName }
            val body = withoutScheme.substringBefore("#")
            val queryStr = body.substringAfter("?", "")
            val mainPart = body.substringBefore("?")
            val params = parseQueryParams(queryStr)

            val (method, password, host, port) = if (mainPart.contains("@")) {
                val userPart = mainPart.substringBefore("@")
                val serverPart = mainPart.substringAfter("@")
                val decodedUser = if (userPart.contains(":")) decodeUrl(userPart) else (decodeBase64(userPart) ?: decodeUrl(userPart))
                val m = decodedUser.substringBefore(":")
                val p = decodedUser.substringAfter(":", "")
                val (h, prt) = splitHostPort(serverPart)
                listOf(m, p, h, (prt ?: 8388).toString())
            } else {
                val decodedAll = decodeBase64(mainPart) ?: return@runCatching null
                val userPart = decodedAll.substringBeforeLast("@")
                val serverPart = decodedAll.substringAfterLast("@")
                val m = userPart.substringBefore(":")
                val p = userPart.substringAfter(":", "")
                val (h, prt) = splitHostPort(serverPart)
                listOf(m, p, h, (prt ?: 8388).toString())
            }

            val portInt = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching null
            if (!isValidHost(host) || method.isBlank()) return@runCatching null

            val meta = JSONObject().apply {
                put("method", method)
                put("password", password)
                params["plugin"]?.takeIf { it.isNotBlank() }?.let { put("plugin", it) }
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.SHADOWSOCKS.code, host, portInt, name),
                name = name,
                protocol = VpnProtocol.SHADOWSOCKS.code,
                serverHost = host,
                serverPort = portInt,
                sni = host,
                connectIpPath = "",
                transport = method,
                authUsername = method,
                authToken = password,
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-ss"
            )
        }.getOrNull()
    }

    private fun parseHysteria2Uri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val prefix = if (line.lowercase().startsWith("hysteria2://")) "hysteria2://" else "hy2://"
            val uri = URI("https://" + line.substring(prefix.length))
            val host = uri.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: 443
            val password = decodeUrl(uri.rawUserInfo.orEmpty())
            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val name = decodeUrl(uri.rawFragment.orEmpty()).trim().ifBlank { fallbackName }
            val sni = params["sni"].orEmpty().ifBlank { host }

            val meta = JSONObject().apply {
                put("password", password)
                params["obfs"]?.takeIf { it.isNotBlank() }?.let { put("obfs", it) }
                params["obfs-password"]?.takeIf { it.isNotBlank() }?.let { put("obfsPassword", it) }
                params["pinsha256"]?.takeIf { it.isNotBlank() }?.let { put("pinSHA256", it) }
                params["mport"]?.takeIf { it.isNotBlank() }?.let { put("mport", it) }
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.HYSTERIA2.code, host, port, name),
                name = name,
                protocol = VpnProtocol.HYSTERIA2.code,
                serverHost = host,
                serverPort = port,
                sni = sni,
                connectIpPath = "",
                transport = "quic",
                authToken = password,
                insecureSkipVerify = params["insecure"] == "1" || params["insecure"]?.equals("true", ignoreCase = true) == true,
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-hy2"
            )
        }.getOrNull()
    }

    private fun parseTuicUri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val uri = URI("https://" + line.substring("tuic://".length))
            val host = uri.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: 443
            val userInfo = decodeUrl(uri.rawUserInfo.orEmpty())
            val uuid = userInfo.substringBefore(":")
            val password = userInfo.substringAfter(":", "")
            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val name = decodeUrl(uri.rawFragment.orEmpty()).trim().ifBlank { fallbackName }
            val sni = params["sni"].orEmpty().ifBlank { host }

            val meta = JSONObject().apply {
                put("uuid", uuid)
                put("password", password)
                put("congestionControl", params["congestion_control"].orEmpty().ifBlank { "bbr" })
                put("udpRelayMode", params["udp_relay_mode"].orEmpty().ifBlank { "native" })
                params["alpn"]?.takeIf { it.isNotBlank() }?.let { put("alpn", it) }
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.TUIC.code, host, port, name),
                name = name,
                protocol = VpnProtocol.TUIC.code,
                serverHost = host,
                serverPort = port,
                sni = sni,
                connectIpPath = "",
                transport = "quic-v5",
                alpn = params["alpn"].orEmpty().ifBlank { "h3" },
                authUsername = uuid,
                authToken = password,
                insecureSkipVerify = params["allow_insecure"] == "1" || params["insecure"] == "1",
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-tuic"
            )
        }.getOrNull()
    }

    private fun parseWireGuardUri(
        line: String,
        subscriptionId: Long?,
        fallbackName: String,
        forceAwg: Boolean
    ): MasqueProfileEntity? {
        return runCatching {
            val schemeEnd = line.indexOf("://")
            val uri = URI("https://" + line.substring(schemeEnd + 3))
            val host = uri.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: 51820
            val privateKey = decodeUrl(uri.rawUserInfo.orEmpty())
            val params = parseQueryParams(uri.rawQuery.orEmpty())
            val name = decodeUrl(uri.rawFragment.orEmpty()).trim().ifBlank { fallbackName }

            val awgKeys = listOf("jc", "jmin", "jmax", "s1", "s2", "h1", "h2", "h3", "h4")
            val hasAwg = forceAwg || awgKeys.any { !params[it].isNullOrBlank() }
            val protocol = if (hasAwg) VpnProtocol.AMNEZIA_WG else VpnProtocol.WIREGUARD

            val addresses = params["address"].orEmpty().split(",").map { it.trim() }.filter { it.isNotBlank() }
            val ipv4 = addresses.firstOrNull { !it.contains(":") } ?: "10.66.66.2/32"
            val ipv6 = addresses.firstOrNull { it.contains(":") }.orEmpty()
            val mtu = params["mtu"]?.toIntOrNull()?.coerceIn(1200, 1500) ?: 1280

            val meta = JSONObject().apply {
                put("privateKey", privateKey)
                params["publickey"]?.let { put("publicKey", it) }
                params["presharedkey"]?.let { put("presharedKey", it) }
                params["reserved"]?.let { put("reserved", it) }
                awgKeys.forEach { k -> params[k]?.let { put(k, it) } }
                put("rawUri", line)
            }

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(protocol.code, host, port, name),
                name = name,
                protocol = protocol.code,
                serverHost = host,
                serverPort = port,
                sni = host,
                connectIpPath = "",
                transport = "udp",
                clientIpv4 = ipv4,
                clientIpv6 = ipv6,
                mtu = mtu,
                dnsServers = params["dns"] ?: "1.1.1.1, 8.8.8.8",
                clientKeyPem = privateKey,
                serverPublicKey = params["publickey"].orEmpty(),
                protocolMetaJson = meta.toString(),
                rawConfigSource = if (hasAwg) "uri-awg" else "uri-wg"
            )
        }.getOrNull()
    }

    private fun parseSocksUri(line: String, subscriptionId: Long?, fallbackName: String): MasqueProfileEntity? {
        return runCatching {
            val schemeEnd = line.indexOf("://")
            val uri = URI("https://" + line.substring(schemeEnd + 3))
            val host = uri.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: 1080
            val rawUser = decodeUrl(uri.rawUserInfo.orEmpty())
            val (user, pass) = if (rawUser.contains(":")) {
                rawUser.substringBefore(":") to rawUser.substringAfter(":")
            } else {
                val decoded = decodeBase64(rawUser)
                if (decoded != null && decoded.contains(":")) {
                    decoded.substringBefore(":") to decoded.substringAfter(":")
                } else {
                    rawUser to ""
                }
            }
            val name = decodeUrl(uri.rawFragment.orEmpty()).trim().ifBlank { fallbackName }
            val meta = JSONObject().apply {
                if (user.isNotBlank()) put("username", user)
                if (pass.isNotBlank()) put("password", pass)
                put("rawUri", line)
            }
            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(VpnProtocol.SOCKS.code, host, port, name),
                name = name,
                protocol = VpnProtocol.SOCKS.code,
                serverHost = host,
                serverPort = port,
                sni = host,
                connectIpPath = "",
                transport = "tcp",
                authUsername = user,
                authToken = pass,
                protocolMetaJson = meta.toString(),
                rawConfigSource = "uri-socks"
            )
        }.getOrNull()
    }

    private fun decodeUrl(value: String): String {
        if (value.isBlank()) return ""
        return runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
    }

    private fun decodeBase64(input: String): String? {
        val bytes = decodeBase64Bytes(input) ?: return null
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun decodeBase64Bytes(input: String): ByteArray? {
        return runCatching {
            val cleaned = input.trim().replace("\\s+".toRegex(), "").replace('-', '+').replace('_', '/')
            val padded = when (cleaned.length % 4) {
                2 -> "$cleaned=="
                3 -> "$cleaned="
                else -> cleaned
            }
            Base64.getDecoder().decode(padded)
        }.getOrNull()
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        rawQuery.split("&").forEach { pair ->
            val parts = pair.split("=", limit = 2)
            if (parts.isNotEmpty() && parts[0].isNotBlank()) {
                val key = decodeUrl(parts[0]).lowercase()
                val value = if (parts.size == 2) decodeUrl(parts[1]) else ""
                result[key] = value
            }
        }
        return result
    }

    private fun splitHostPort(raw: String): Pair<String, Int?> {
        val cleaned = raw.trim().substringBefore("/")
        if (cleaned.startsWith("[")) {
            val end = cleaned.indexOf(']')
            if (end > 0) {
                val h = cleaned.substring(1, end)
                val p = cleaned.substring(end + 1).removePrefix(":").toIntOrNull()
                return h to p
            }
        }
        val colons = cleaned.count { it == ':' }
        if (colons == 1) {
            return cleaned.substringBefore(':') to cleaned.substringAfter(':').toIntOrNull()
        }
        return cleaned to null
    }

    private fun isValidHost(host: String): Boolean {
        if (host.isBlank() || host.length > 253) return false
        return host.none { it.isWhitespace() || it == '/' || it == '\\' }
    }

    private fun buildStableKey(protocolCode: String, host: String, port: Int, name: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$protocolCode:${host.lowercase()}:$port:${name.lowercase()}".toByteArray(StandardCharsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
