package com.example.core

import com.example.data.model.CoreSettings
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
     * Generates a sing-box JSON config compatible with sing-box 1.12–1.14+ (`singbox-android/libbox`)
     * as well as optional legacy mode (`useModernSchema = false` for sing-box 1.10/1.11).
     */
    fun buildSingBoxJson(
        profile: VpnProfileSpec,
        settings: CoreSettings,
        tunFd: Int? = null,
        useModernSchema: Boolean = true
    ): String {
        val meta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())

        val dnsServers = parseDnsList(profile.dnsServers.ifBlank { settings.dnsServers })
        val outbound = buildSingBoxOutbound(profile, meta)

        val tunAddresses = JSONArray().apply {
            put(profile.clientIpv4.ifBlank { "172.19.0.1/30" })
            if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) {
                put(profile.clientIpv6)
            }
        }

        val root = JSONObject().apply {
            put("log", JSONObject().put("level", "info").put("timestamp", true))
            put("dns", JSONObject().apply {
                put("servers", JSONArray().apply {
                    dnsServers.forEachIndexed { idx, server ->
                        if (useModernSchema) {
                            put(JSONObject().apply {
                                put("tag", "dns-$idx")
                                put("type", "udp")
                                put("server", server)
                                put("server_port", 53)
                                put("detour", "proxy")
                            })
                        } else {
                            put(JSONObject().apply {
                                put("tag", "dns-$idx")
                                put("address", server)
                                put("detour", "proxy")
                            })
                        }
                    }
                    if (useModernSchema) {
                        put(JSONObject().apply {
                            put("tag", "dns-direct")
                            put("type", "udp")
                            put("server", dnsServers.firstOrNull() ?: "1.1.1.1")
                            put("server_port", 53)
                        })
                    }
                })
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
                        put("inet4_address", profile.clientIpv4.ifBlank { "172.19.0.1/30" })
                        if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) {
                            put("inet6_address", profile.clientIpv6)
                        }
                        if (tunFd != null) put("tun_fd", tunFd)
                    }
                    put("mtu", profile.mtu.coerceIn(1200, 1500))
                    put("auto_route", true)
                    put("strict_route", true)
                    put("stack", "gvisor")
                    if (!useModernSchema) {
                        put("sniff", true)
                    }
                })
            })
            put("outbounds", JSONArray().apply {
                put(outbound)
                put(JSONObject().put("type", "direct").put("tag", "direct"))
                if (!useModernSchema) {
                    put(JSONObject().put("type", "dns").put("tag", "dns-out"))
                }
            })
            put("route", JSONObject().apply {
                put("rules", JSONArray().apply {
                    if (useModernSchema) {
                        put(JSONObject().put("action", "sniff"))
                        put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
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

    fun buildWireGuardIni(profile: VpnProfileSpec, settings: CoreSettings): String {
        val meta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())

        val existingIni = meta.optString("rawIni").trim()
        if (existingIni.contains("[Interface]", ignoreCase = true) &&
            existingIni.contains("[Peer]", ignoreCase = true)
        ) {
            return existingIni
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
        val dns = profile.dnsServers.ifBlank { settings.dnsServers }.ifBlank { "1.1.1.1, 8.8.8.8" }
        val allowedIps = meta.optString("allowedIps").ifBlank { "0.0.0.0/0, ::/0" }
        val keepalive = meta.optInt("persistentKeepalive", 25)

        return buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $privateKey")
            appendLine("Address = $addresses")
            appendLine("DNS = $dns")
            appendLine("MTU = ${profile.mtu.coerceIn(1200, 1500)}")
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

    private fun buildSingBoxOutbound(profile: VpnProfileSpec, meta: JSONObject): JSONObject {
        if (meta.optString("sourceFormat") == "singbox-outbound") {
            meta.optJSONObject("rawOutbound")?.let { raw ->
                return JSONObject(raw.toString()).put("tag", "proxy")
            }
        }

        val sni = profile.sni.ifBlank { profile.serverHost }
        val fp = meta.optString("fp").trim()
        val baseTls = JSONObject().apply {
            put("enabled", true)
            put("server_name", sni)
            put("insecure", profile.insecureSkipVerify)
            val alpn = meta.optString("alpn").ifBlank { profile.alpn }
            if (alpn.isNotBlank()) {
                put("alpn", JSONArray(alpn.split(",").map { it.trim() }.filter { it.isNotBlank() }))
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
                meta.optString("flow").takeIf { it.isNotBlank() }?.let { put("flow", it) }
                // Supported natively by Leadaxe/sing-box-lx (VLESS encryption / mlkem768x25519plus)
                val enc = HybridMasqueCoreEngine.extractVlessEncryption(profile)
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
            }
            VpnProtocol.AMNEZIA_WG, VpnProtocol.WIREGUARD -> buildSingBoxWireGuardOutbound(profile, meta)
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
            }
            VpnProtocol.TROJAN -> JSONObject().apply {
                put("type", "trojan")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("password", meta.optString("password").ifBlank { profile.authToken })
                put("tls", baseTls)
                if (transportObj != null) put("transport", transportObj)
            }
            VpnProtocol.SHADOWSOCKS -> JSONObject().apply {
                put("type", "shadowsocks")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("method", meta.optString("method").ifBlank { profile.authUsername.ifBlank { "chacha20-ietf-poly1305" } })
                put("password", meta.optString("password").ifBlank { profile.authToken })
            }
            VpnProtocol.SOCKS -> JSONObject().apply {
                put("type", "socks")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                if (profile.authUsername.isNotBlank()) put("username", profile.authUsername)
                if (profile.authToken.isNotBlank()) put("password", profile.authToken)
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
     * Generates a `sing-box-lx` WireGuard/AmneziaWG outbound (`type: "wireguard"`)
     * supporting AWG 1.0 / 2.0 / 3.x parameters (`jc`, `jmin`, `jmax`, `s1..s4`, `h1..h4`, `i1..i5`, `j1..j3`, `itime`).
     */
    private fun buildSingBoxWireGuardOutbound(profile: VpnProfileSpec, meta: JSONObject): JSONObject {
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
            put("mtu", profile.mtu.coerceIn(1200, 1500))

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
        val path = meta.optString("path").ifBlank { profile.connectIpPath.ifBlank { "/" } }
        return when (network) {
            "ws", "websocket" -> JSONObject().apply {
                put("type", "ws")
                put("path", path)
                if (hostHeader.isNotBlank()) {
                    put("headers", JSONObject().put("Host", hostHeader))
                }
            }
            "grpc" -> JSONObject().apply {
                put("type", "grpc")
                val svcName = meta.optString("serviceName").ifBlank { path.trimStart('/') }
                if (svcName.isNotBlank()) put("service_name", svcName)
            }
            "xhttp", "splithttp" -> JSONObject().apply {
                put("type", "xhttp")
                put("path", path)
                if (hostHeader.isNotBlank()) put("host", hostHeader)
                val mode = meta.optString("mode").trim()
                if (mode.isNotBlank()) put("mode", mode) else put("mode", "auto")
            }
            "httpupgrade" -> JSONObject().apply {
                put("type", "httpupgrade")
                put("path", path)
                if (hostHeader.isNotBlank()) put("host", hostHeader)
            }
            "h2", "http" -> JSONObject().apply {
                put("type", "http")
                put("path", path)
                if (hostHeader.isNotBlank()) put("host", JSONArray(listOf(hostHeader)))
            }
            else -> null
        }
    }

    private fun parseDnsList(raw: String): List<String> {
        return raw.split(",", ";", " ")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
    }
}
