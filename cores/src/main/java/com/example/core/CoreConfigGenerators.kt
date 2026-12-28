package com.example.core

import com.example.data.model.CoreSettings
import com.example.data.model.TransportMode
import com.example.data.model.VpnProtocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates clean, specification-compliant runtime configs for open-source Android VPN cores:
 * - sing-box-lx (`libbox*.aar` / Leadaxe/sing-box-lx)
 * - Xray-core (`libv2ray.aar` / 2dust/AndroidLibXrayLite — optional fallback)
 * - AmneziaWG / WireGuard (local `amneziawg*.aar` from `amnezia-vpn/amneziawg-android`)
 */
object CoreConfigGenerators {

    fun buildXrayJson(profile: VpnProfileSpec, settings: CoreSettings): String {
        val meta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())

        val dnsServers = parseDnsList(profile.dnsServers.ifBlank { settings.dnsServers })
        val outbound = buildXrayOutbound(profile, meta)

        val root = JSONObject().apply {
            put("log", JSONObject().put("loglevel", "warning"))
            put("dns", JSONObject().put("servers", JSONArray(dnsServers)))
            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("tag", "tun-in")
                    put("protocol", "tun")
                    put("settings", JSONObject().apply {
                        put("name", "tun0")
                        put("MTU", profile.mtu.coerceIn(1200, 1500))
                        put("userLevel", 8)
                    })
                    put("sniffing", JSONObject().apply {
                        put("enabled", true)
                        put("destOverride", JSONArray(listOf("http", "tls", "quic")))
                        put("routeOnly", true)
                    })
                })
            })
            put("outbounds", JSONArray().apply {
                put(outbound)
                put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
            })
        }
        return root.toString(2)
    }

    /**
     * Generates a sing-box JSON config compatible with sing-box 1.12–1.15+ (`singbox-android/libbox`)
     * as well as optional legacy mode (`useModernSchema = false` for sing-box 1.10/1.11).
     */
    fun buildSingBoxJson(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        tunFd: Int? = null,
        useModernSchema: Boolean = true,
        useLocalDirectDns: Boolean = false,
        directDnsServer: String? = null,
        logFilePath: String? = null
    ): String {
        val rawMeta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())
        val meta = enrichMetaFromRawOutbound(rawMeta)

        val dnsServers = parseDnsList(profile.dnsServers.ifBlank { settings.dnsServers }, allowIpv6 = settings.enableIpv6)
        val useMasqueEndpoint = profile.vpnProtocol == VpnProtocol.MASQUE
        val masqueEndpoint = if (useMasqueEndpoint) buildSingBoxMasqueEndpoint(profile, meta, settings) else null
        val outbound = if (!useMasqueEndpoint) buildSingBoxOutbound(profile, meta, settings) else null
        val effectiveMtu = resolveEffectiveMtu(profile, settings)

        val tunIpv4 = effectiveSingBoxTunIpv4(profile)
        val tunIpv6 = profile.clientIpv6.trim().ifBlank { "fdfe:dcba:9876::1/126" }
        val tunAddresses = JSONArray().apply {
            put(tunIpv4)
            if (settings.enableIpv6) {
                put(tunIpv6)
            }
        }
        val cleanServerHost = profile.serverHost.trim().trim('[', ']')
        val serverHostIsDomain = cleanServerHost.isNotBlank() && !isIpLiteral(cleanServerHost)

        val root = JSONObject().apply {
            put("log", JSONObject().apply {
                put("disabled", false)
                put("level", settings.singBoxLogLevel.code)
                put("timestamp", true)
                if (!logFilePath.isNullOrBlank()) {
                    put("output", logFilePath)
                }
            })
            put("dns", JSONObject().apply {
                put("servers", JSONArray().apply {
                    dnsServers.forEachIndexed { idx, server ->
                        val supportsDohIp = server.lowercase() in KNOWN_DOH_IP_SERVERS
                        if (useModernSchema) {
                            put(JSONObject().apply {
                                put("tag", "dns-$idx")
                                if (supportsDohIp) {
                                    // Multiplex all proxy DNS over a single persistent HTTPS/H2 stream on port 443:
                                    // avoids TCP/53 blocks and eliminates per-query PQ/gRPC handshakes.
                                    put("type", "https")
                                    put("server", server)
                                    put("server_port", 443)
                                } else {
                                    put("type", "udp")
                                    put("server", server)
                                    put("server_port", 53)
                                }
                                put("detour", "proxy")
                            })
                        } else {
                            val formattedHost = if (server.contains(':')) "[$server]" else server
                            put(JSONObject().apply {
                                put("tag", "dns-$idx")
                                put("address", if (supportsDohIp) "https://$formattedHost/dns-query" else server)
                                put("detour", "proxy")
                            })
                        }
                    }
                    if (useModernSchema) {
                        put(JSONObject().apply {
                            put("tag", "dns-direct")
                            if (useLocalDirectDns) {
                                put("type", "local")
                            } else {
                                put("type", "udp")
                                put("server", directDnsServer?.takeIf { it.isNotBlank() } ?: dnsServers.firstOrNull() ?: "1.1.1.1")
                                put("server_port", 53)
                            }
                        })
                    } else {
                        put(JSONObject().apply {
                            put("tag", "dns-direct")
                            put("address", directDnsServer?.takeIf { it.isNotBlank() } ?: dnsServers.firstOrNull() ?: "1.1.1.1")
                            put("detour", "direct")
                        })
                    }
                })
                val dnsRules = JSONArray().apply {
                    if (serverHostIsDomain) {
                        put(JSONObject().apply {
                            put("domain", JSONArray(listOf(cleanServerHost)))
                            put("server", "dns-direct")
                        })
                    }
                    if (useModernSchema && !settings.enableIpv6) {
                        // Answer AAAA queries locally with empty NOERROR (NODATA) when IPv6 is off,
                        // preventing half of all DNS traffic from needlessly hitting the proxy.
                        put(JSONObject().apply {
                            put("query_type", JSONArray(listOf("AAAA")))
                            put("action", "predefined")
                            put("rcode", "NOERROR")
                        })
                    }
                }
                if (dnsRules.length() > 0) {
                    put("rules", dnsRules)
                }
                put("final", "dns-0")
                put("independent_cache", true)
                if (useModernSchema) {
                    put("strategy", if (settings.enableIpv6) "prefer_ipv4" else "ipv4_only")
                }
            })
            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "tun")
                    put("tag", "tun-in")
                    if (useModernSchema) {
                        put("address", tunAddresses)
                    } else {
                        put("inet4_address", tunIpv4)
                        if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) {
                            put("inet6_address", profile.clientIpv6)
                        }
                        if (tunFd != null) put("tun_fd", tunFd)
                    }
                    put("mtu", effectiveMtu)
                    put("auto_route", true)
                    put("strict_route", if (useModernSchema) settings.singBoxStrictRoute else true)
                    put("stack", settings.singBoxTunStack.code)
                    if (!useModernSchema) {
                        put("sniff", settings.singBoxSniffing)
                    }
                })
            })
            if (masqueEndpoint != null) {
                put("endpoints", JSONArray().apply {
                    put(masqueEndpoint)
                })
            }
            put("outbounds", JSONArray().apply {
                if (outbound != null) put(outbound)
                put(JSONObject().put("type", "direct").put("tag", "direct"))
                if (!useModernSchema) {
                    put(JSONObject().put("type", "dns").put("tag", "dns-out"))
                }
            })
            put("route", JSONObject().apply {
                put("rules", JSONArray().apply {
                    if (useModernSchema) {
                        if (settings.singBoxSniffing) {
                            put(JSONObject().put("action", "sniff"))
                        }
                        put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
                        put(JSONObject().put("port", 53).put("action", "hijack-dns"))
                    } else {
                        put(JSONObject().put("protocol", "dns").put("outbound", "dns-out"))
                    }
                })
                put("final", "proxy")
                put("auto_detect_interface", true)
                if (useModernSchema) {
                    put("default_domain_resolver", "dns-direct")
                }
            })
        }
        return root.toString(2)
    }

    /**
     * Dedicated TUN IPv4 CIDR used by sing-box `tun-in` and matched by `openTun`.
     * Uses `172.19.0.1/30` for proxy, WireGuard, and MASQUE profiles to avoid colliding
     * with LAN `10.x` or endpoint/outbound local address subnets.
     */
    fun effectiveSingBoxTunIpv4(profile: VpnProfileSpec): String {
        val raw = profile.clientIpv4.trim()
        if (profile.vpnProtocol == VpnProtocol.AMNEZIA_WG ||
            profile.vpnProtocol == VpnProtocol.WIREGUARD ||
            profile.vpnProtocol == VpnProtocol.MASQUE
        ) {
            return "172.19.0.1/30"
        }
        return if (raw.isBlank() || raw == "10.8.0.2/24") "172.19.0.1/30" else raw
    }

    /**
     * Backfills missing top-level auth, encryption, transport, and TLS metadata from `rawOutbound`
     * (supporting both classic Xray `settings.vnext`/`settings.servers` and Xray v25+ flat `settings`)
     * so already-saved `/json/` profiles work immediately without re-importing subscriptions.
     */
    private fun enrichMetaFromRawOutbound(source: JSONObject): JSONObject {
        val rawOut = source.optJSONObject("rawOutbound") ?: return source
        val settings = rawOut.optJSONObject("settings")
        val stream = rawOut.optJSONObject("streamSettings")
        if (settings == null && stream == null) return source

        val enriched = JSONObject(source.toString())

        if (settings != null) {
            val firstVnext = settings.optJSONArray("vnext")?.optJSONObject(0)
            val firstServer = settings.optJSONArray("servers")?.optJSONObject(0)
            val firstUser = firstVnext?.optJSONArray("users")?.optJSONObject(0)
                ?: firstServer?.optJSONArray("users")?.optJSONObject(0)

            if (enriched.optString("uuid").isBlank()) {
                listOf(
                    firstUser?.optString("id").orEmpty(),
                    settings.optString("id"),
                    settings.optString("uuid"),
                    rawOut.optString("uuid")
                ).map { it.trim() }.firstOrNull { it.isNotBlank() }?.let { enriched.put("uuid", it) }
            }
            if (enriched.optString("password").isBlank()) {
                listOf(
                    firstServer?.optString("password").orEmpty(),
                    firstUser?.optString("pass").orEmpty(),
                    settings.optString("password"),
                    settings.optString("pass"),
                    rawOut.optString("password")
                ).map { it.trim() }.firstOrNull { it.isNotBlank() }?.let { enriched.put("password", it) }
            }
            val currentEnc = enriched.optString("encryption").trim()
            if (currentEnc.isBlank() || currentEnc.equals("none", ignoreCase = true)) {
                listOf(
                    firstUser?.optString("encryption").orEmpty(),
                    settings.optString("encryption"),
                    rawOut.optString("encryption")
                ).map { it.trim() }
                    .firstOrNull { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
                    ?.let { enriched.put("encryption", it) }
            }
            if (enriched.optString("flow").isBlank()) {
                listOf(
                    firstUser?.optString("flow").orEmpty(),
                    settings.optString("flow"),
                    rawOut.optString("flow")
                ).map { it.trim() }.firstOrNull { it.isNotBlank() }?.let { enriched.put("flow", it) }
            }
            if (enriched.optString("method").isBlank()) {
                listOf(
                    firstServer?.optString("method").orEmpty(),
                    settings.optString("method"),
                    rawOut.optString("method")
                ).map { it.trim() }.firstOrNull { it.isNotBlank() }?.let { enriched.put("method", it) }
            }
            if (enriched.optString("scy").isBlank()) {
                listOf(
                    firstUser?.optString("security").orEmpty(),
                    settings.optString("security")
                ).map { it.trim() }.firstOrNull { it.isNotBlank() }?.let { enriched.put("scy", it) }
            }
        }

        if (stream == null) return enriched

        if (enriched.optString("network").isBlank()) {
            stream.optString("network").takeIf { it.isNotBlank() }?.let { enriched.put("network", it) }
        }
        if (enriched.optString("security").isBlank()) {
            stream.optString("security").takeIf { it.isNotBlank() }?.let { enriched.put("security", it) }
        }

        val ws = stream.optJSONObject("wsSettings")
        val grpc = stream.optJSONObject("grpcSettings")
        val xhttp = stream.optJSONObject("xhttpSettings") ?: stream.optJSONObject("splithttpSettings")
        val httpUpgrade = stream.optJSONObject("httpupgradeSettings")
        val http = stream.optJSONObject("httpSettings")
        val tls = stream.optJSONObject("tlsSettings")
        val reality = stream.optJSONObject("realitySettings")

        if (enriched.optString("path").isBlank()) {
            listOf(
                ws?.optString("path").orEmpty(),
                xhttp?.optString("path").orEmpty(),
                httpUpgrade?.optString("path").orEmpty(),
                http?.optString("path").orEmpty()
            ).firstOrNull { it.isNotBlank() }?.let { enriched.put("path", it) }
        }
        if (enriched.optString("serviceName").isBlank()) {
            listOf(
                grpc?.optString("serviceName").orEmpty(),
                grpc?.optString("service_name").orEmpty()
            ).firstOrNull { it.isNotBlank() }?.let { enriched.put("serviceName", it) }
        }
        if (enriched.optString("authority").isBlank()) {
            grpc?.optString("authority")?.trim()?.takeIf { it.isNotBlank() }?.let { enriched.put("authority", it) }
        }
        if (enriched.optString("host").isBlank()) {
            val wsHeaders = ws?.optJSONObject("headers")
            listOf(
                wsHeaders?.optString("Host").orEmpty(),
                wsHeaders?.optString("host").orEmpty(),
                ws?.optString("host").orEmpty(),
                grpc?.optString("authority").orEmpty(),
                xhttp?.optString("host").orEmpty(),
                httpUpgrade?.optString("host").orEmpty(),
                http?.optJSONArray("host")?.optString(0).orEmpty()
            ).firstOrNull { it.isNotBlank() }?.let { enriched.put("host", it) }
        }
        if (enriched.optString("mode").isBlank()) {
            val mode = xhttp?.optString("mode").orEmpty()
                .ifBlank { if (grpc?.optBoolean("multiMode", false) == true) "multi" else "" }
            if (mode.isNotBlank()) enriched.put("mode", mode)
        }
        if (enriched.optString("fp").isBlank()) {
            val fp = reality?.optString("fingerprint").orEmpty()
                .ifBlank { tls?.optString("fingerprint").orEmpty() }
            if (fp.isNotBlank()) enriched.put("fp", fp)
        }
        if (enriched.optString("alpn").isBlank()) {
            val alpnArr = tls?.optJSONArray("alpn")
            if (alpnArr != null && alpnArr.length() > 0) {
                val joined = (0 until alpnArr.length())
                    .mapNotNull { i -> alpnArr.optString(i).trim().takeIf { it.isNotBlank() } }
                    .joinToString(",")
                if (joined.isNotBlank()) enriched.put("alpn", joined)
            }
        }
        if (enriched.optString("pbk").isBlank()) {
            reality?.optString("publicKey")?.takeIf { it.isNotBlank() }?.let { enriched.put("pbk", it) }
        }
        if (enriched.optString("sid").isBlank()) {
            reality?.optString("shortId")?.takeIf { it.isNotBlank() }?.let { enriched.put("sid", it) }
        }
        return enriched
    }

    private fun isIpLiteral(host: String): Boolean {
        return host.matches(Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")) || host.contains(":")
    }

    fun buildWireGuardIni(profile: VpnProfileSpec, settings: CoreSettings): String {
        val meta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())

        val effectiveMtu = resolveEffectiveMtu(profile, settings)
        val effectiveDns = if (settings.awgOverrideProfileDns) {
            parseDnsList(settings.dnsServers, allowIpv6 = settings.enableIpv6).joinToString(", ")
        } else {
            profile.dnsServers.ifBlank { settings.dnsServers }.ifBlank { "1.1.1.1, 8.8.8.8" }
        }
        val effectiveKeepalive = settings.awgKeepaliveSec.coerceIn(0, 120)

        val existingIni = meta.optString("rawIni").trim()
        if (existingIni.contains("[Interface]", ignoreCase = true) &&
            existingIni.contains("[Peer]", ignoreCase = true)
        ) {
            return applyAmneziaSettingsToIni(
                rawIni = existingIni,
                overrideMtu = if (settings.awgOverrideProfileMtu) effectiveMtu else null,
                overrideDns = if (settings.awgOverrideProfileDns) effectiveDns else null,
                keepaliveSec = effectiveKeepalive
            )
        }

        val privateKey = meta.optString("privateKey")
            .ifBlank { profile.clientKeyPem }
            .ifBlank { profile.authToken }
        val publicKey = meta.optString("publicKey").ifBlank { profile.serverPublicKey }
        val presharedKey = meta.optString("presharedKey")
            .ifBlank { meta.optString("psk") }
            .ifBlank { meta.optString("preshared_key") }
            .ifBlank { meta.optString("pre_shared_key") }
        val addresses = buildList {
            add(profile.clientIpv4.ifBlank { "10.66.66.2/32" })
            if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) add(profile.clientIpv6)
        }.joinToString(", ")
        val allowedIps = meta.optString("allowedIps").ifBlank { "0.0.0.0/0, ::/0" }
        val keepalive = if (effectiveKeepalive > 0) effectiveKeepalive else meta.optInt("persistentKeepalive", 0)

        return buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $privateKey")
            appendLine("Address = $addresses")
            appendLine("DNS = $effectiveDns")
            appendLine("MTU = $effectiveMtu")
            listOf(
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
                "i5" to "I5",
                "j1" to "J1",
                "j2" to "J2",
                "j3" to "J3",
                "itime" to "Itime"
            ).forEach { (key, label) ->
                val value = meta.optString(key).trim()
                if (value.isNotBlank()) appendLine("$label = $value")
            }
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = $publicKey")
            if (presharedKey.isNotBlank()) appendLine("PreSharedKey = $presharedKey")
            appendLine("Endpoint = ${profile.serverHost}:${profile.serverPort}")
            appendLine("AllowedIPs = $allowedIps")
            if (keepalive > 0) appendLine("PersistentKeepalive = $keepalive")
        }.trim()
    }

    private fun resolveEffectiveMtu(profile: VpnProfileSpec, settings: CoreSettings): Int {
        val globalMtu = settings.mtu.coerceIn(1200, 1500)
        val profileMtu = profile.mtu.coerceIn(1200, 1500)
        return when (profile.vpnProtocol) {
            VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD ->
                if (settings.awgOverrideProfileMtu) globalMtu else profileMtu
            else ->
                if (profile.mtu == 1280 || profile.mtu !in 1200..1500) globalMtu else profileMtu
        }
    }

    private fun applyAmneziaSettingsToIni(
        rawIni: String,
        overrideMtu: Int?,
        overrideDns: String?,
        keepaliveSec: Int
    ): String {
        val output = mutableListOf<String>()
        var section = ""
        var replacedMtu = false
        var replacedDns = false
        var peerHasKeepalive = false

        fun flushInterfaceOverrides() {
            if (overrideMtu != null && !replacedMtu) {
                output.add("MTU = $overrideMtu")
                replacedMtu = true
            }
            if (overrideDns != null && !replacedDns) {
                output.add("DNS = $overrideDns")
                replacedDns = true
            }
        }

        fun flushPeerKeepalive() {
            if (keepaliveSec > 0 && !peerHasKeepalive) {
                output.add("PersistentKeepalive = $keepaliveSec")
                peerHasKeepalive = true
            }
        }

        rawIni.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (section == "interface") flushInterfaceOverrides()
                if (section == "peer") flushPeerKeepalive()
                section = trimmed.substring(1, trimmed.length - 1).trim().lowercase()
                if (section == "peer") peerHasKeepalive = false
                output.add(line)
                return@forEach
            }
            val eq = trimmed.indexOf('=')
            val key = if (eq > 0) trimmed.substring(0, eq).trim().lowercase() else ""
            when {
                section == "interface" && key == "mtu" && overrideMtu != null -> {
                    output.add("MTU = $overrideMtu")
                    replacedMtu = true
                }
                section == "interface" && key == "dns" && overrideDns != null -> {
                    output.add("DNS = $overrideDns")
                    replacedDns = true
                }
                section == "peer" && key == "persistentkeepalive" -> {
                    if (keepaliveSec > 0) {
                        output.add("PersistentKeepalive = $keepaliveSec")
                    }
                    peerHasKeepalive = true
                }
                else -> output.add(line)
            }
        }
        if (section == "interface") flushInterfaceOverrides()
        if (section == "peer") flushPeerKeepalive()
        return output.joinToString("\n").trim()
    }

    private fun buildXrayOutbound(profile: VpnProfileSpec, meta: JSONObject): JSONObject {
        if (meta.optString("sourceFormat") == "xray-outbound") {
            meta.optJSONObject("rawOutbound")?.let { raw ->
                return JSONObject(raw.toString()).put("tag", "proxy")
            }
        }

        val streamSettings = buildXrayStreamSettings(profile, meta)

        return when (profile.vpnProtocol) {
            VpnProtocol.VLESS -> JSONObject().apply {
                put("tag", "proxy")
                put("protocol", "vless")
                put("settings", JSONObject().apply {
                    put("vnext", JSONArray().apply {
                        put(JSONObject().apply {
                            put("address", profile.serverHost)
                            put("port", profile.serverPort)
                            put("users", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("id", meta.optString("uuid").ifBlank { profile.authToken })
                                    put("encryption", meta.optString("encryption").ifBlank { "none" })
                                    val flow = meta.optString("flow")
                                    if (flow.isNotBlank()) put("flow", flow)
                                })
                            })
                        })
                    })
                })
                put("streamSettings", streamSettings)
            }
            VpnProtocol.VMESS -> JSONObject().apply {
                put("tag", "proxy")
                put("protocol", "vmess")
                put("settings", JSONObject().apply {
                    put("vnext", JSONArray().apply {
                        put(JSONObject().apply {
                            put("address", profile.serverHost)
                            put("port", profile.serverPort)
                            put("users", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("id", meta.optString("uuid").ifBlank { profile.authToken })
                                    put("alterId", meta.optInt("aid", 0))
                                    put("security", meta.optString("scy").ifBlank { "auto" })
                                })
                            })
                        })
                    })
                })
                put("streamSettings", streamSettings)
            }
            VpnProtocol.TROJAN -> JSONObject().apply {
                put("tag", "proxy")
                put("protocol", "trojan")
                put("settings", JSONObject().apply {
                    put("servers", JSONArray().apply {
                        put(JSONObject().apply {
                            put("address", profile.serverHost)
                            put("port", profile.serverPort)
                            put("password", meta.optString("password").ifBlank { profile.authToken })
                        })
                    })
                })
                put("streamSettings", streamSettings)
            }
            VpnProtocol.SHADOWSOCKS -> JSONObject().apply {
                put("tag", "proxy")
                put("protocol", "shadowsocks")
                put("settings", JSONObject().apply {
                    put("servers", JSONArray().apply {
                        put(JSONObject().apply {
                            put("address", profile.serverHost)
                            put("port", profile.serverPort)
                            put("method", meta.optString("method").ifBlank { profile.authUsername.ifBlank { "chacha20-ietf-poly1305" } })
                            put("password", meta.optString("password").ifBlank { profile.authToken })
                        })
                    })
                })
            }
            VpnProtocol.SOCKS -> JSONObject().apply {
                put("tag", "proxy")
                put("protocol", "socks")
                put("settings", JSONObject().apply {
                    put("servers", JSONArray().apply {
                        put(JSONObject().apply {
                            put("address", profile.serverHost)
                            put("port", profile.serverPort)
                            if (profile.authUsername.isNotBlank()) {
                                put("users", JSONArray().apply {
                                    put(JSONObject().put("user", profile.authUsername).put("pass", profile.authToken))
                                })
                            }
                        })
                    })
                })
            }
            else -> JSONObject().apply {
                put("tag", "proxy")
                put("protocol", profile.vpnProtocol.code)
                put("settings", JSONObject().put("address", profile.serverHost).put("port", profile.serverPort))
            }
        }
    }

    private fun buildXrayStreamSettings(profile: VpnProfileSpec, meta: JSONObject): JSONObject {
        val network = meta.optString("network").ifBlank { "tcp" }.lowercase()
        val security = meta.optString("security").ifBlank {
            if (profile.vpnProtocol == VpnProtocol.TROJAN) "tls" else "none"
        }.lowercase()
        val sni = profile.sni.ifBlank { profile.serverHost }
        val fp = meta.optString("fp").ifBlank { "chrome" }
        val hostHeader = meta.optString("host").ifBlank { sni }
        val path = meta.optString("path").ifBlank { profile.connectIpPath.ifBlank { "/" } }

        return JSONObject().apply {
            put("network", network)
            put("security", security)
            when (security) {
                "tls" -> put("tlsSettings", JSONObject().apply {
                    put("serverName", sni)
                    put("allowInsecure", profile.insecureSkipVerify)
                    put("fingerprint", fp)
                    val alpn = meta.optString("alpn").ifBlank { profile.alpn }
                    if (alpn.isNotBlank()) {
                        put("alpn", JSONArray(alpn.split(",").map { it.trim() }.filter { it.isNotBlank() }))
                    }
                })
                "reality" -> put("realitySettings", JSONObject().apply {
                    put("serverName", sni)
                    put("fingerprint", fp)
                    put("publicKey", meta.optString("pbk").ifBlank { profile.serverPublicKey })
                    put("shortId", meta.optString("sid"))
                    meta.optString("spx").takeIf { it.isNotBlank() }?.let { put("spiderX", it) }
                })
            }
            when (network) {
                "ws" -> put("wsSettings", JSONObject().apply {
                    put("path", path)
                    put("headers", JSONObject().put("Host", hostHeader))
                })
                "grpc" -> put("grpcSettings", JSONObject().apply {
                    put("serviceName", meta.optString("serviceName").ifBlank { path.trimStart('/') })
                    put("multiMode", meta.optString("mode") == "multi")
                })
                "xhttp", "splithttp" -> put("xhttpSettings", JSONObject().apply {
                    put("path", path)
                    put("host", hostHeader)
                    meta.optString("mode").takeIf { it.isNotBlank() }?.let { put("mode", it) }
                })
                "httpupgrade" -> put("httpupgradeSettings", JSONObject().apply {
                    put("path", path)
                    put("host", hostHeader)
                })
            }
        }
    }

    private fun buildSingBoxOutbound(
        profile: VpnProfileSpec,
        meta: JSONObject,
        settings: CoreSettings
    ): JSONObject {
        if (meta.optString("sourceFormat") == "singbox-outbound") {
            meta.optJSONObject("rawOutbound")?.let { raw ->
                return JSONObject(raw.toString()).put("tag", "proxy")
            }
        }

        val network = meta.optString("network").ifBlank { "tcp" }.lowercase()
        val sni = profile.sni.ifBlank { meta.optString("authority") }.ifBlank { profile.serverHost }
        val rawFp = meta.optString("fp").trim()
        val fp = if (
            rawFp.equals("random", ignoreCase = true) &&
            network in setOf("grpc", "h2", "http", "xhttp", "splithttp")
        ) {
            // sing-box uTLS "random" can pick legacy browser presets (360/qq) that hurt HTTP/2 & gRPC CDNs
            "chrome"
        } else {
            rawFp
        }
        val baseTls = JSONObject().apply {
            put("enabled", true)
            put("server_name", sni)
            put("insecure", profile.insecureSkipVerify)
            val configuredAlpn = meta.optString("alpn").ifBlank { profile.alpn }
                .split(",")
                .map { it.trim() }
                .filter { it.isNotBlank() }
            val effectiveAlpn = when (network) {
                // WebSocket / HTTPUpgrade require HTTP/1.1 Upgrade; negotiating h2 via uTLS breaks WS immediately
                "ws", "websocket", "httpupgrade" -> listOf("http/1.1")
                // gRPC strictly requires HTTP/2 ALPN; never advertise http/1.1 or h3 alongside h2
                "grpc" -> listOf("h2")
                else -> configuredAlpn
            }
            if (effectiveAlpn.isNotEmpty()) {
                put("alpn", JSONArray(effectiveAlpn))
            }
            if (fp.isNotBlank()) {
                put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
            }
        }
        val transportObj = buildSingBoxTransport(profile, meta, sni)

        return when (profile.vpnProtocol) {
            VpnProtocol.HYSTERIA2 -> JSONObject().apply {
                put("type", "hysteria2")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("password", meta.optString("password").ifBlank { profile.authToken })
                val obfs = meta.optString("obfs")
                if (obfs.isNotBlank()) {
                    put("obfs", JSONObject().put("type", obfs).put("password", meta.optString("obfsPassword")))
                }
                put("tls", baseTls)
            }
            VpnProtocol.TUIC -> JSONObject().apply {
                put("type", "tuic")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("uuid", meta.optString("uuid").ifBlank { profile.authUsername })
                put("password", meta.optString("password").ifBlank { profile.authToken })
                put("congestion_control", meta.optString("congestionControl").ifBlank { "bbr" })
                put("udp_relay_mode", meta.optString("udpRelayMode").ifBlank { "native" })
                put("tls", baseTls)
            }
            VpnProtocol.VLESS -> JSONObject().apply {
                put("type", "vless")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("uuid", meta.optString("uuid").ifBlank { profile.authToken })
                // XTLS Vision flow is only valid on raw TCP; emitting it on WS/gRPC/XHTTP causes immediate drops
                if (transportObj == null) {
                    meta.optString("flow").takeIf { it.isNotBlank() }?.let { put("flow", it) }
                }
                // Supported natively by Leadaxe/sing-box-lx (VLESS encryption / mlkem768x25519plus)
                val enc = meta.optString("encryption").trim()
                    .takeUnless { it.isBlank() || it.equals("none", ignoreCase = true) }
                    ?: HybridMasqueCoreEngine.extractVlessEncryption(profile)
                if (enc.isNotBlank()) {
                    put("encryption", enc)
                }
                val pktEnc = meta.optString("packetEncoding").trim()
                if (pktEnc.isNotBlank() && !pktEnc.equals("none", ignoreCase = true)) {
                    put("packet_encoding", pktEnc)
                } else {
                    put("packet_encoding", "xudp")
                }
                val sec = meta.optString("security").lowercase()
                if (sec == "tls" || sec == "reality") {
                    val tlsObj = JSONObject(baseTls.toString())
                    if (sec == "reality") {
                        tlsObj.remove("alpn")
                        tlsObj.put("reality", JSONObject().apply {
                            put("enabled", true)
                            put("public_key", meta.optString("pbk").ifBlank { profile.serverPublicKey })
                            put("short_id", meta.optString("sid"))
                        })
                        if (!tlsObj.has("utls")) {
                            tlsObj.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp.ifBlank { "chrome" }))
                        }
                    }
                    put("tls", tlsObj)
                }
                if (transportObj != null) put("transport", transportObj)
                if (settings.singBoxMuxEnabled && isSingBoxMultiplexCompatible(profile, meta, network, has("flow"), enc.isNotBlank())) {
                    put("multiplex", buildSingBoxMultiplex())
                }
                applyTcpKeepaliveDialFields(this)
            }
            VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD -> buildSingBoxWireGuardOutbound(profile, meta, settings)
            VpnProtocol.VMESS -> JSONObject().apply {
                put("type", "vmess")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("uuid", meta.optString("uuid").ifBlank { profile.authToken })
                put("security", meta.optString("scy").ifBlank { "auto" })
                put("alter_id", meta.optInt("aid", 0))
                if (meta.optString("security").equals("tls", ignoreCase = true)) {
                    put("tls", baseTls)
                }
                if (transportObj != null) put("transport", transportObj)
                if (settings.singBoxMuxEnabled && isSingBoxMultiplexCompatible(profile, meta, network, hasFlow = false, hasVlessEncryption = false)) {
                    put("multiplex", buildSingBoxMultiplex())
                }
                applyTcpKeepaliveDialFields(this)
            }
            VpnProtocol.TROJAN -> JSONObject().apply {
                put("type", "trojan")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("password", meta.optString("password").ifBlank { profile.authToken })
                val sec = meta.optString("security").lowercase()
                if (sec != "none") {
                    val tlsObj = JSONObject(baseTls.toString())
                    if (sec == "reality") {
                        tlsObj.remove("alpn")
                        tlsObj.put("reality", JSONObject().apply {
                            put("enabled", true)
                            put("public_key", meta.optString("pbk").ifBlank { profile.serverPublicKey })
                            put("short_id", meta.optString("sid"))
                        })
                        if (!tlsObj.has("utls")) {
                            tlsObj.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp.ifBlank { "chrome" }))
                        }
                    }
                    put("tls", tlsObj)
                }
                if (transportObj != null) put("transport", transportObj)
                if (settings.singBoxMuxEnabled && isSingBoxMultiplexCompatible(profile, meta, network, hasFlow = false, hasVlessEncryption = false)) {
                    put("multiplex", buildSingBoxMultiplex())
                }
                applyTcpKeepaliveDialFields(this)
            }
            VpnProtocol.SHADOWSOCKS -> JSONObject().apply {
                put("type", "shadowsocks")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("method", meta.optString("method").ifBlank { profile.authUsername.ifBlank { "chacha20-ietf-poly1305" } })
                put("password", meta.optString("password").ifBlank { profile.authToken })
                if (settings.singBoxMuxEnabled && isSingBoxMultiplexCompatible(profile, meta, network, hasFlow = false, hasVlessEncryption = false)) {
                    put("multiplex", buildSingBoxMultiplex())
                }
                applyTcpKeepaliveDialFields(this)
            }
            VpnProtocol.SOCKS -> JSONObject().apply {
                put("type", "socks")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                if (profile.authUsername.isNotBlank()) put("username", profile.authUsername)
                if (profile.authToken.isNotBlank()) put("password", profile.authToken)
                applyTcpKeepaliveDialFields(this)
            }
            else -> JSONObject().apply {
                put("type", profile.vpnProtocol.code)
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
            }
        }
    }

    /**
     * Generates a sing-box 1.15+ RFC 9484 `masque-client` endpoint configuration
     * supporting HTTP/3 (QUIC), HTTP/2 Extended CONNECT-IP, Basic/Bearer auth, and ECH.
     */
    private fun buildSingBoxMasqueEndpoint(
        profile: VpnProfileSpec,
        meta: JSONObject,
        settings: CoreSettings
    ): JSONObject {
        if (meta.optString("sourceFormat") == "singbox-endpoint") {
            val raw = meta.optJSONObject("rawEndpoint") ?: meta.optJSONObject("rawOutbound")
            if (raw != null && raw.optString("type").equals("masque-client", ignoreCase = true)) {
                return JSONObject(raw.toString()).apply {
                    put("tag", "proxy")
                    if (!has("system")) put("system", false)
                }
            }
        }

        val effectiveTransport = when {
            settings.transportMode != TransportMode.AUTO -> settings.transportMode
            profile.transport.isNotBlank() -> TransportMode.fromCode(profile.transport)
            else -> TransportMode.AUTO
        }
        val httpVersion = when (effectiveTransport) {
            TransportMode.TCP_H2 -> 2
            TransportMode.QUIC_H3, TransportMode.AUTO -> 3
        }
        val disableFallback = effectiveTransport != TransportMode.AUTO
        val sni = profile.sni.ifBlank { profile.serverHost }
        val configuredAlpn = meta.optString("alpn").ifBlank { profile.alpn }
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }

        // IMPORTANT: In AUTO mode (HTTP/3 with fallback to HTTP/2), never force an h3-only ALPN list
        // into TLS — doing so breaks TLS over TCP when sing-box falls back from QUIC to HTTP/2!
        // sing-box masque-client negotiates h3/h2 ALPN automatically per transport when omitted.
        val effectiveAlpn = when (effectiveTransport) {
            TransportMode.QUIC_H3 -> listOf("h3")
            TransportMode.TCP_H2 -> listOf("h2")
            TransportMode.AUTO -> configuredAlpn.filterNot {
                it.equals("h3", ignoreCase = true) ||
                    it.equals("h2", ignoreCase = true) ||
                    it.equals("http/1.1", ignoreCase = true)
            }
        }

        return JSONObject().apply {
            put("type", "masque-client")
            put("tag", "proxy")
            put("system", false)
            put("server", profile.serverHost)
            put("server_port", profile.serverPort)

            when {
                profile.authUsername.isNotBlank() -> {
                    put("username", profile.authUsername)
                    if (profile.authToken.isNotBlank()) put("password", profile.authToken)
                    val encoded = java.util.Base64.getEncoder().encodeToString(
                        "${profile.authUsername}:${profile.authToken}".toByteArray(Charsets.UTF_8)
                    )
                    put("headers", JSONObject().apply {
                        put("Proxy-Authorization", "Basic $encoded")
                    })
                }
                profile.authToken.isNotBlank() -> {
                    put("headers", JSONObject().apply {
                        put("Authorization", "Bearer ${profile.authToken}")
                        put("Proxy-Authorization", "Bearer ${profile.authToken}")
                    })
                }
            }

            put("protocol", meta.optString("protocol").ifBlank { "connect-ip" })
            put("path", profile.connectIpPath.ifBlank { "/.well-known/masque/ip/*/*/" })
            put("version", httpVersion)
            put("disable_version_fallback", disableFallback)
            put("mtu", resolveEffectiveMtu(profile, settings))

            val addresses = JSONArray().apply {
                val ipv4 = profile.clientIpv4.trim()
                if (ipv4.isNotBlank() && ipv4 != "10.8.0.2/24") put(ipv4)
                if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) put(profile.clientIpv6.trim())
            }
            if (addresses.length() > 0) {
                put("address", addresses)
            }

            put("tls", JSONObject().apply {
                put("enabled", true)
                put("server_name", sni)
                put("insecure", profile.insecureSkipVerify)
                if (effectiveAlpn.isNotEmpty()) {
                    put("alpn", JSONArray(effectiveAlpn))
                }
                if (profile.caCertPem.isNotBlank()) {
                    put("certificate", profile.caCertPem)
                }
                if (profile.clientCertPem.isNotBlank()) {
                    put("client_certificate", profile.clientCertPem)
                }
                if (profile.clientKeyPem.isNotBlank()) {
                    put("client_key", profile.clientKeyPem)
                }
                if (settings.enableEch && profile.echConfig.isNotBlank()) {
                    put("ech", JSONObject().apply {
                        put("enabled", true)
                        put("config", JSONArray(listOf(profile.echConfig)))
                    })
                }
            })
        }
    }

    /**
     * Strips optional sing-box 1.15.0 `masque-client` fields (`http2_connect_mode`,
     * `disable_capsule_context_id`, `capsule_include_context_id`, `disable_version_fallback`,
     * `protocol`, `system`) if a pre-release `libbox.aar` rejects them with `unknown field`.
     */
    fun buildMinimalSingBoxMasqueJson(fullSingBoxJson: String): String {
        return runCatching {
            val root = JSONObject(fullSingBoxJson)
            val endpoints = root.optJSONArray("endpoints") ?: return@runCatching fullSingBoxJson
            for (i in 0 until endpoints.length()) {
                val ep = endpoints.optJSONObject(i) ?: continue
                if (ep.optString("type") == "masque-client") {
                    ep.remove("http2_connect_mode")
                    ep.remove("disable_capsule_context_id")
                    ep.remove("capsule_include_context_id")
                    ep.remove("disable_version_fallback")
                    ep.remove("protocol")
                    ep.remove("system")
                }
            }
            root.toString(2)
        }.getOrDefault(fullSingBoxJson)
    }

    private fun applyTcpKeepaliveDialFields(outbound: JSONObject) {
        if (!outbound.has("connect_timeout")) outbound.put("connect_timeout", "10s")
        // Match sing-box Android defaults (5m / 75s) so cellular/Wi-Fi radios can enter low-power sleep
        if (!outbound.has("tcp_keep_alive")) outbound.put("tcp_keep_alive", "5m")
        if (!outbound.has("tcp_keep_alive_interval")) outbound.put("tcp_keep_alive_interval", "75s")
    }

    /**
     * `sing-mux` (`h2mux` dialing `sp.mux.sing-box.arpa:444`) is a sing-box-only server protocol:
     * Xray-core servers reject `sp.mux.sing-box.arpa:444` and close the transport immediately, and
     * HTTP/2 transports (gRPC, H2, XHTTP) already multiplex streams natively.
     */
    private fun isSingBoxMultiplexCompatible(
        profile: VpnProfileSpec,
        meta: JSONObject,
        network: String,
        hasFlow: Boolean,
        hasVlessEncryption: Boolean
    ): Boolean {
        if (hasFlow || hasVlessEncryption) return false
        if (network in setOf("grpc", "h2", "http", "xhttp", "splithttp")) return false
        if (meta.optString("sourceFormat").equals("xray-outbound", ignoreCase = true)) return false
        if (profile.vpnProtocol == VpnProtocol.VLESS &&
            HybridMasqueCoreEngine.extractVlessEncryption(profile).isNotBlank()
        ) {
            return false
        }
        return true
    }

    private fun buildSingBoxMultiplex(): JSONObject = JSONObject().apply {
        put("enabled", true)
        put("protocol", "h2mux")
        put("max_connections", 4)
        put("min_streams", 4)
        put("padding", false)
    }

    /**
     * Generates a `sing-box-lx` WireGuard/AmneziaWG outbound (`type: "wireguard"`)
     * supporting AWG 1.0 / 2.0 / 3.x parameters (`jc`, `jmin`, `jmax`, `s1..s4`, `h1..h4`, `i1..i5`, `j1..j3`, `itime`).
     */
    private fun buildSingBoxWireGuardOutbound(
        profile: VpnProfileSpec,
        meta: JSONObject,
        settings: CoreSettings
    ): JSONObject {
        val iniFields = parseIniFields(meta.optString("rawIni"))
        val privateKey = listOf(
            meta.optString("privateKey"),
            meta.optString("private_key"),
            iniFields["privatekey"].orEmpty(),
            iniFields["private_key"].orEmpty(),
            profile.clientKeyPem,
            profile.authToken
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        val publicKey = listOf(
            meta.optString("publicKey"),
            meta.optString("public_key"),
            iniFields["publickey"].orEmpty(),
            iniFields["public_key"].orEmpty(),
            profile.serverPublicKey
        ).firstOrNull { it.isNotBlank() }.orEmpty()
        val psk = listOf(
            meta.optString("presharedKey"),
            meta.optString("preshared_key"),
            meta.optString("pre_shared_key"),
            meta.optString("psk"),
            iniFields["presharedkey"].orEmpty(),
            iniFields["preshared_key"].orEmpty(),
            iniFields["pre_shared_key"].orEmpty(),
            iniFields["psk"].orEmpty()
        ).firstOrNull { it.isNotBlank() }.orEmpty()

        val addresses = JSONArray().apply {
            val rawAddr = iniFields["address"].orEmpty()
            val list = if (rawAddr.isNotBlank()) {
                rawAddr.split(",").map { it.trim() }.filter { it.isNotBlank() }
            } else {
                buildList {
                    add(profile.clientIpv4.ifBlank { "10.8.0.2/32" })
                    if (profile.clientIpv6.isNotBlank()) add(profile.clientIpv6)
                }
            }
            list.forEach { put(it) }
        }

        return JSONObject().apply {
            put("type", "wireguard")
            put("tag", "proxy")
            put("server", profile.serverHost)
            put("server_port", profile.serverPort)
            put("local_address", addresses)
            put("private_key", privateKey)
            put("peer_public_key", publicKey)
            if (psk.isNotBlank()) put("pre_shared_key", psk)
            put("mtu", resolveEffectiveMtu(profile, settings))

            // Reserved bytes (e.g. Cloudflare WARP)
            val reservedRaw = meta.optString("reserved").ifBlank { iniFields["reserved"].orEmpty() }
            if (reservedRaw.isNotBlank()) {
                val nums = reservedRaw.split(",", " ").mapNotNull { it.trim().toIntOrNull() }
                if (nums.size == 3) put("reserved", JSONArray(nums))
            }

            // Integer AWG params
            listOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4").forEach { key ->
                val v = meta.optString(key).ifBlank { iniFields[key].orEmpty() }.trim()
                v.toIntOrNull()?.let { put(key, it) }
            }
            // Header magic params (int in AWG 1.0/2.0 or range string "min-max" in AWG 2.0/3.x)
            listOf("h1", "h2", "h3", "h4").forEach { key ->
                val v = meta.optString(key).ifBlank { iniFields[key].orEmpty() }.trim()
                if (v.isNotBlank()) {
                    val asLong = v.toLongOrNull()
                    if (asLong != null) put(key, asLong) else put(key, v)
                }
            }
            // CPS / signature / AWG 3.x string params
            listOf("i1", "i2", "i3", "i4", "i5", "j1", "j2", "j3", "itime").forEach { key ->
                val v = meta.optString(key).ifBlank { iniFields[key].orEmpty() }.trim()
                if (v.isNotBlank()) put(key, v)
            }
        }
    }

    private fun parseIniFields(rawIni: String): Map<String, String> {
        if (rawIni.isBlank()) return emptyMap()
        val map = linkedMapOf<String, String>()
        rawIni.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("[") || trimmed.startsWith("#") || trimmed.startsWith(";")) return@forEach
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val key = trimmed.substring(0, eq).trim().lowercase()
                val value = trimmed.substring(eq + 1).trim()
                if (value.isNotEmpty()) map[key] = value
            }
        }
        return map
    }

    private fun buildSingBoxTransport(
        profile: VpnProfileSpec,
        meta: JSONObject,
        sni: String
    ): JSONObject? {
        val network = meta.optString("network").ifBlank { "tcp" }.lowercase()
        val hostHeader = meta.optString("host").ifBlank { sni }
        val rawPath = safeDecodeIfEncoded(meta.optString("path").ifBlank { profile.connectIpPath.ifBlank { "/" } })
        return when (network) {
            "ws", "websocket" -> JSONObject().apply {
                put("type", "ws")
                val (cleanPath, maxEarlyData) = extractWsEarlyData(rawPath)
                put("path", cleanPath)
                if (hostHeader.isNotBlank()) {
                    put("headers", JSONObject().put("Host", hostHeader))
                }
                if (maxEarlyData > 0) {
                    put("max_early_data", maxEarlyData)
                    put("early_data_header_name", "Sec-WebSocket-Protocol")
                }
            }
            "grpc" -> JSONObject().apply {
                put("type", "grpc")
                val explicitSvc = safeDecodeIfEncoded(meta.optString("serviceName")).trim()
                val svcName = when {
                    explicitSvc.startsWith("/") && explicitSvc.indexOf('/', 1) > 0 -> {
                        // Preserve leading '/' for explicit multi-segment Xray gRPC paths (sing-box-lx SPEC 093)
                        explicitSvc
                    }
                    explicitSvc.isNotBlank() -> explicitSvc.trimStart('/')
                    else -> rawPath.trim().trimStart('/')
                }
                if (svcName.isNotBlank()) put("service_name", svcName)
                // Zero idle pings (permit_without_stream=false) to save battery in Doze,
                // while 30s idle + 10s ping recovers dead half-open HTTP/2 connections in ~40s instead of 150s.
                put("idle_timeout", "30s")
                put("ping_timeout", "10s")
                put("permit_without_stream", false)
            }
            "xhttp", "splithttp" -> JSONObject().apply {
                put("type", "xhttp")
                put("path", rawPath)
                if (hostHeader.isNotBlank()) put("host", hostHeader)
                val mode = meta.optString("mode").trim()
                if (mode.isNotBlank()) put("mode", mode) else put("mode", "auto")
            }
            "httpupgrade" -> JSONObject().apply {
                put("type", "httpupgrade")
                put("path", rawPath)
                if (hostHeader.isNotBlank()) put("host", hostHeader)
            }
            "h2", "http" -> JSONObject().apply {
                put("type", "http")
                put("path", rawPath)
                if (hostHeader.isNotBlank()) put("host", JSONArray(listOf(hostHeader)))
            }
            else -> null
        }
    }

    private fun extractWsEarlyData(rawPath: String): Pair<String, Int> {
        val normalized = if (rawPath.isBlank()) "/" else rawPath
        val qIdx = normalized.indexOf('?')
        if (qIdx < 0) return normalized to 0
        val basePath = normalized.substring(0, qIdx).ifBlank { "/" }
        val query = normalized.substring(qIdx + 1)
        var ed = 0
        val remaining = mutableListOf<String>()
        query.split("&").forEach { part ->
            if (part.isBlank()) return@forEach
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            val value = if (eq >= 0) part.substring(eq + 1) else ""
            if (key.equals("ed", ignoreCase = true)) {
                ed = value.toIntOrNull()?.coerceIn(0, 65536) ?: 0
            } else {
                remaining.add(part)
            }
        }
        val rebuilt = if (remaining.isEmpty()) basePath else "$basePath?${remaining.joinToString("&")}"
        return rebuilt to ed
    }

    private val KNOWN_DOH_IP_SERVERS = setOf(
        "1.1.1.1", "1.0.0.1",
        "8.8.8.8", "8.8.4.4",
        "9.9.9.9", "149.112.112.112",
        "2606:4700:4700::1111", "2606:4700:4700::1001",
        "2001:4860:4860::8888", "2001:4860:4860::8844",
        "2620:fe::fe", "2620:fe::9"
    )

    private fun safeDecodeIfEncoded(value: String): String {
        if (!value.contains('%')) return value
        return runCatching {
            java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(value)
    }

    fun parseDnsList(raw: String, allowIpv6: Boolean = true): List<String> {
        val cleaned = raw.split(",", ";", " ")
            .mapNotNull { sanitizeDnsHost(it) }
            .filter { host -> allowIpv6 || !host.contains(':') }
            .distinct()
        return cleaned.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
    }

    fun sanitizeDnsHost(entry: String): String? {
        var value = entry.trim()
        if (value.isEmpty()) return null
        val schemeIdx = value.indexOf("://")
        if (schemeIdx >= 0) {
            value = value.substring(schemeIdx + 3)
        }
        value = value.substringBefore('/').substringBefore('?').substringBefore('#').trim()
        if (value.isEmpty()) return null
        if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end > 1) return value.substring(1, end)
            return null
        }
        // Strip :port for IPv4 or domain entries (leave multi-colon bare IPv6 literals intact)
        if (value.count { it == ':' } == 1) {
            value = value.substringBefore(':').trim()
        }
        return value.takeIf { it.isNotBlank() }
    }
}
