package com.example.core

import com.example.data.local.MasqueProfileEntity
import com.example.data.model.CoreSettings
import com.example.data.model.VpnProtocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates clean, specification-compliant runtime configs for open-source Android VPN cores:
 * - Xray-core (`libv2ray.aar` / 2dust/AndroidLibXrayLite)
 * - sing-box (`libbox.aar` / SagerNet/sing-box)
 * - AmneziaWG / WireGuard (`amneziawg.aar` / amnezia-vpn/amneziawg-android)
 */
object CoreConfigGenerators {

    fun buildXrayJson(profile: MasqueProfileEntity, settings: CoreSettings): String {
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

    fun buildSingBoxJson(profile: MasqueProfileEntity, settings: CoreSettings, tunFd: Int? = null): String {
        val meta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())

        val dnsServers = parseDnsList(profile.dnsServers.ifBlank { settings.dnsServers })
        val outbound = buildSingBoxOutbound(profile, meta)

        val root = JSONObject().apply {
            put("log", JSONObject().put("level", "info").put("timestamp", true))
            put("dns", JSONObject().apply {
                put("servers", JSONArray().apply {
                    dnsServers.forEachIndexed { idx, server ->
                        put(JSONObject().apply {
                            put("tag", "dns-$idx")
                            put("address", server)
                            put("detour", "proxy")
                        })
                    }
                })
            })
            put("inbounds", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "tun")
                    put("tag", "tun-in")
                    put("inet4_address", profile.clientIpv4.ifBlank { "172.19.0.1/30" })
                    if (settings.enableIpv6 && profile.clientIpv6.isNotBlank()) {
                        put("inet6_address", profile.clientIpv6)
                    }
                    put("mtu", profile.mtu.coerceIn(1200, 1500))
                    put("auto_route", true)
                    put("strict_route", true)
                    put("sniff", true)
                    if (tunFd != null) put("tun_fd", tunFd)
                })
            })
            put("outbounds", JSONArray().apply {
                put(outbound)
                put(JSONObject().put("type", "direct").put("tag", "direct"))
                put(JSONObject().put("type", "dns").put("tag", "dns-out"))
            })
            put("route", JSONObject().apply {
                put("rules", JSONArray().apply {
                    put(JSONObject().put("protocol", "dns").put("outbound", "dns-out"))
                })
                put("final", "proxy")
                put("auto_detect_interface", true)
            })
        }
        return root.toString(2)
    }

    fun buildWireGuardIni(profile: MasqueProfileEntity, settings: CoreSettings): String {
        val meta = runCatching {
            if (profile.protocolMetaJson.isNotBlank()) JSONObject(profile.protocolMetaJson) else JSONObject()
        }.getOrDefault(JSONObject())

        val existingIni = meta.optString("rawIni").trim()
        if (existingIni.contains("[Interface]", ignoreCase = true) &&
            existingIni.contains("[Peer]", ignoreCase = true)
        ) {
            return existingIni
        }

        val privateKey = meta.optString("privateKey").ifBlank { profile.clientKeyPem }
        val publicKey = meta.optString("publicKey").ifBlank { profile.serverPublicKey }
        val presharedKey = meta.optString("presharedKey")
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
            // AmneziaWG obfuscation parameters (if present)
            listOf(
                "jc" to "Jc",
                "jmin" to "Jmin",
                "jmax" to "Jmax",
                "s1" to "S1",
                "s2" to "S2",
                "h1" to "H1",
                "h2" to "H2",
                "h3" to "H3",
                "h4" to "H4"
            ).forEach { (key, label) ->
                val value = meta.optString(key).trim()
                if (value.isNotBlank()) appendLine("$label = $value")
            }
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = $publicKey")
            if (presharedKey.isNotBlank()) appendLine("PresharedKey = $presharedKey")
            appendLine("Endpoint = ${profile.serverHost}:${profile.serverPort}")
            appendLine("AllowedIPs = $allowedIps")
            if (keepalive > 0) appendLine("PersistentKeepalive = $keepalive")
        }.trim()
    }

    private fun buildXrayOutbound(profile: MasqueProfileEntity, meta: JSONObject): JSONObject {
        // Reuse original Xray outbound directly if it came from a 3x-ui / Xray JSON subscription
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

    private fun buildXrayStreamSettings(profile: MasqueProfileEntity, meta: JSONObject): JSONObject {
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

    private fun buildSingBoxOutbound(profile: MasqueProfileEntity, meta: JSONObject): JSONObject {
        if (meta.optString("sourceFormat") == "singbox-outbound") {
            meta.optJSONObject("rawOutbound")?.let { raw ->
                return JSONObject(raw.toString()).put("tag", "proxy")
            }
        }

        val sni = profile.sni.ifBlank { profile.serverHost }
        val baseTls = JSONObject().apply {
            put("enabled", true)
            put("server_name", sni)
            put("insecure", profile.insecureSkipVerify)
            val alpn = meta.optString("alpn").ifBlank { profile.alpn }
            if (alpn.isNotBlank()) {
                put("alpn", JSONArray(alpn.split(",").map { it.trim() }.filter { it.isNotBlank() }))
            }
        }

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
                val sec = meta.optString("security").lowercase()
                if (sec == "tls" || sec == "reality") {
                    val tlsObj = JSONObject(baseTls.toString())
                    if (sec == "reality") {
                        tlsObj.put("reality", JSONObject().apply {
                            put("enabled", true)
                            put("public_key", meta.optString("pbk").ifBlank { profile.serverPublicKey })
                            put("short_id", meta.optString("sid"))
                        })
                        tlsObj.put("utls", JSONObject().put("enabled", true).put("fingerprint", meta.optString("fp").ifBlank { "chrome" }))
                    }
                    put("tls", tlsObj)
                }
            }
            VpnProtocol.TROJAN -> JSONObject().apply {
                put("type", "trojan")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("password", meta.optString("password").ifBlank { profile.authToken })
                put("tls", baseTls)
            }
            VpnProtocol.SHADOWSOCKS -> JSONObject().apply {
                put("type", "shadowsocks")
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
                put("method", meta.optString("method").ifBlank { profile.authUsername.ifBlank { "chacha20-ietf-poly1305" } })
                put("password", meta.optString("password").ifBlank { profile.authToken })
            }
            else -> JSONObject().apply {
                put("type", profile.vpnProtocol.code)
                put("tag", "proxy")
                put("server", profile.serverHost)
                put("server_port", profile.serverPort)
            }
        }
    }

    private fun parseDnsList(raw: String): List<String> {
        return raw.split(",", ";", " ")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
    }
}
