package com.example.data.subscription

import android.net.Uri
import android.util.Base64
import com.example.data.local.MasqueProfileEntity
import com.example.data.model.IntervalSource
import com.example.data.model.SubscriptionUserInfo
import com.example.data.model.TransportMode
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class ParsedSubscriptionPayload(
    val title: String?,
    val intervalMinutes: Int?,
    val intervalSource: IntervalSource,
    val userInfo: SubscriptionUserInfo?,
    val supportUrl: String?,
    val webPageUrl: String?,
    val profiles: List<MasqueProfileEntity>
)

object MasqueConfigParser {

    private const val MIN_INTERVAL_MINUTES = 15
    private const val MAX_INTERVAL_MINUTES = 7 * 24 * 60 // 7 days

    /**
     * Parses an HTTP subscription response (URL + headers + body) into MASQUE profiles
     * and extracts the auto-update interval configured via the subscription itself.
     */
    fun parseSubscriptionResponse(
        sourceUrl: String,
        headers: Map<String, String>,
        rawBody: String,
        subscriptionId: Long
    ): ParsedSubscriptionPayload {
        val lowerHeaders = headers.entries.associate { it.key.lowercase() to it.value.trim() }

        // 1. Parse title from headers (profile-title or content-disposition)
        var title = parseHeaderTitle(lowerHeaders)

        // 2. Parse userinfo header (upload/download/total/expire)
        val userInfo = lowerHeaders["subscription-userinfo"]?.let(::parseSubscriptionUserInfo)

        // 3. Support / web page links
        val supportUrl = sanitizeExternalUrl(lowerHeaders["support-url"])
        val webPageUrl = sanitizeExternalUrl(lowerHeaders["profile-web-page-url"])

        // 4. Parse update interval from HTTP headers first
        var intervalMinutes: Int? = null
        var intervalSource = IntervalSource.MANUAL_FALLBACK

        val headerIntervalRaw = lowerHeaders["profile-update-interval"]
            ?: lowerHeaders["x-update-interval"]
            ?: lowerHeaders["update-interval"]
        if (!headerIntervalRaw.isNullOrBlank()) {
            parseDurationToMinutes(headerIntervalRaw, defaultUnitHours = true)?.let {
                intervalMinutes = it.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)
                intervalSource = IntervalSource.HTTP_HEADER
            }
        }

        // 5. Check subscription URL query/fragment parameters (e.g. ?interval=6h or ?update_interval=30m)
        if (intervalMinutes == null) {
            parseIntervalFromUrl(sourceUrl)?.let {
                intervalMinutes = it.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)
                intervalSource = IntervalSource.URL_PARAM
            }
        }

        // 6. Decode body (may be base64, JSON, YAML, or plain text URIs)
        val decodedBody = tryDecodeBase64IfNeeded(rawBody.trim())

        // 7. Extract metadata directives inside payload (#profile-update-interval:, JSON/YAML fields)
        val bodyMeta = extractBodyMetadata(decodedBody)
        if (title.isNullOrBlank() && !bodyMeta.title.isNullOrBlank()) {
            title = bodyMeta.title
        }
        if (intervalMinutes == null && bodyMeta.intervalMinutes != null) {
            intervalMinutes = bodyMeta.intervalMinutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)
            intervalSource = IntervalSource.PAYLOAD_META
        }

        // 8. Parse profiles from decoded payload
        val profiles = parseProfiles(
            rawInput = decodedBody,
            subscriptionId = subscriptionId,
            fallbackNamePrefix = title ?: runCatching { URI(sourceUrl).host }.getOrNull() ?: "MASQUE"
        )

        return ParsedSubscriptionPayload(
            title = title,
            intervalMinutes = intervalMinutes,
            intervalSource = intervalSource,
            userInfo = userInfo,
            supportUrl = supportUrl,
            webPageUrl = webPageUrl,
            profiles = profiles
        )
    }

    /**
     * Parses one or more MASQUE profiles from manual user input (masque:// URI, Base64, JSON, or YAML).
     */
    fun parseProfiles(
        rawInput: String,
        subscriptionId: Long?,
        fallbackNamePrefix: String = "MASQUE"
    ): List<MasqueProfileEntity> {
        val trimmed = tryDecodeBase64IfNeeded(rawInput.trim())
        if (trimmed.isBlank()) return emptyList()

        // Try WireGuard / AmneziaWG INI block
        if (MultiProtocolConfigParser.isWireGuardIni(trimmed)) {
            MultiProtocolConfigParser.parseWireGuardIni(trimmed, subscriptionId, fallbackNamePrefix)?.let {
                return listOf(it)
            }
        }

        // Try JSON object or array first (supports MASQUE + VLESS/VMess/Trojan/SS/Hy2/TUIC/WG/SOCKS)
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonProfiles = parseJsonProfiles(trimmed, subscriptionId, fallbackNamePrefix)
            if (jsonProfiles.isNotEmpty()) return deduplicateProfiles(jsonProfiles)
        }

        // Try YAML / Clash proxies block
        if (trimmed.contains("proxies:") || trimmed.contains("type: masque") || trimmed.contains("type: \"masque\"")) {
            val yamlProfiles = parseYamlMasqueProfiles(trimmed, subscriptionId, fallbackNamePrefix)
            if (yamlProfiles.isNotEmpty()) return deduplicateProfiles(yamlProfiles)
        }

        // Parse line-by-line URIs (MASQUE + VLESS, VMess, Trojan, SS, Hysteria2, TUIC, WireGuard, AmneziaWG, SOCKS)
        val uriProfiles = mutableListOf<MasqueProfileEntity>()
        val lines = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }

        var index = 1
        for (line in lines) {
            val parsed = parseSingleUri(line, subscriptionId, "$fallbackNamePrefix #$index")
                ?: MultiProtocolConfigParser.parseSingleUri(line, subscriptionId, "$fallbackNamePrefix #$index")
            if (parsed != null) {
                uriProfiles.add(parsed)
                index++
            }
        }

        return deduplicateProfiles(uriProfiles)
    }

    fun parseIntervalFromUrl(url: String): Int? {
        return runCatching {
            val uri = Uri.parse(url)
            val paramNames = listOf(
                "profile-update-interval",
                "profile_update_interval",
                "update-interval",
                "update_interval",
                "interval",
                "refresh",
                "refresh_interval"
            )
            for (name in paramNames) {
                val value = uri.getQueryParameter(name)
                if (!value.isNullOrBlank()) {
                    parseDurationToMinutes(value, defaultUnitHours = true)?.let { return@runCatching it }
                }
            }
            // Also check fragment (#interval=6h)
            val fragment = uri.fragment.orEmpty()
            if (fragment.contains("=")) {
                fragment.split("&", ";").forEach { pair ->
                    val parts = pair.split("=", limit = 2)
                    if (parts.size == 2 && paramNames.any { it.equals(parts[0].trim(), ignoreCase = true) }) {
                        parseDurationToMinutes(parts[1].trim(), defaultUnitHours = true)?.let { return@runCatching it }
                    }
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Parses duration strings such as "12" (hours by default per subscription spec),
     * "30m", "6h", "1d", "3600s", "1.5h" into minutes.
     */
    fun parseDurationToMinutes(raw: String, defaultUnitHours: Boolean = true): Int? {
        val cleaned = raw.trim().lowercase()
        if (cleaned.isEmpty()) return null

        val regex = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*(s|sec|m|min|h|hr|d|day)?$")
        val match = regex.matchEntire(cleaned) ?: return null
        val number = match.groupValues[1].toDoubleOrNull() ?: return null
        if (number <= 0.0) return null

        val unit = match.groupValues[2]
        val minutes = when (unit) {
            "s", "sec" -> number / 60.0
            "m", "min" -> number
            "h", "hr" -> number * 60.0
            "d", "day" -> number * 24.0 * 60.0
            else -> if (defaultUnitHours) number * 60.0 else number
        }
        return minutes.toInt().coerceAtLeast(1)
    }

    fun parseSubscriptionUserInfo(header: String): SubscriptionUserInfo? {
        val map = mutableMapOf<String, Long>()
        header.split(";").forEach { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2) {
                kv[1].trim().toLongOrNull()?.let { value ->
                    map[kv[0].trim().lowercase()] = value
                }
            }
        }
        if (map.isEmpty()) return null
        return SubscriptionUserInfo(
            uploadBytes = map["upload"],
            downloadBytes = map["download"],
            totalBytes = map["total"],
            expireEpochSeconds = map["expire"]
        )
    }

    fun exportProfileToJson(profile: MasqueProfileEntity): String {
        val obj = JSONObject().apply {
            put("name", profile.name)
            put("protocol", profile.protocol)
            put("server", profile.serverHost)
            put("port", profile.serverPort)
            put("sni", profile.sni.ifBlank { profile.serverHost })
            if (profile.connectIpPath.isNotBlank()) put("connect_ip_path", profile.connectIpPath)
            put("transport", profile.transport)
            if (profile.alpn.isNotBlank()) put("alpn", profile.alpn)
            put("client_ipv4", profile.clientIpv4)
            if (profile.clientIpv6.isNotBlank()) put("client_ipv6", profile.clientIpv6)
            put("mtu", profile.mtu)
            put("dns", profile.dnsServers)
            if (profile.authUsername.isNotBlank()) put("user", profile.authUsername)
            if (profile.authToken.isNotBlank()) {
                if (profile.authUsername.isNotBlank()) put("pass", profile.authToken)
                else put("token", profile.authToken)
            }
            if (profile.clientCertPem.isNotBlank()) put("client_cert", profile.clientCertPem)
            if (profile.clientKeyPem.isNotBlank()) put("client_key", profile.clientKeyPem)
            if (profile.caCertPem.isNotBlank()) put("ca_cert", profile.caCertPem)
            if (profile.serverPublicKey.isNotBlank()) put("public_key", profile.serverPublicKey)
            if (profile.echConfig.isNotBlank()) put("ech_config", profile.echConfig)
            if (profile.protocolMetaJson.isNotBlank()) {
                runCatching { put("protocol_meta", JSONObject(profile.protocolMetaJson)) }
            }
            put("insecure", profile.insecureSkipVerify)
        }
        return obj.toString(2)
    }

    private fun parseHeaderTitle(lowerHeaders: Map<String, String>): String? {
        val rawProfileTitle = lowerHeaders["profile-title"]
        if (!rawProfileTitle.isNullOrBlank()) {
            return decodePossiblyBase64Title(rawProfileTitle)
        }
        val disposition = lowerHeaders["content-disposition"] ?: return null
        val utf8Match = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(disposition)
        if (utf8Match != null) {
            return runCatching { URLDecoder.decode(utf8Match.groupValues[1], "UTF-8") }.getOrNull()
                ?.trim()?.removeSuffix(".txt")?.removeSuffix(".json")
        }
        val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)
        if (plainMatch != null) {
            return plainMatch.groupValues[1].trim().removeSuffix(".txt").removeSuffix(".json")
        }
        return null
    }

    private fun decodePossiblyBase64Title(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("base64:", ignoreCase = true)) {
            val b64 = trimmed.substringAfter(":").trim()
            val decoded = decodeBase64Strict(b64)
            if (!decoded.isNullOrBlank()) return decoded.trim()
        }
        return runCatching { URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
    }

    private data class BodyMetadata(
        val title: String? = null,
        val intervalMinutes: Int? = null
    )

    private fun extractBodyMetadata(body: String): BodyMetadata {
        var title: String? = null
        var intervalMinutes: Int? = null

        // Check comment directives (#profile-update-interval: 6, #profile-title: ...)
        body.lineSequence().take(40).forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#") || line.startsWith("//")) {
                val stripped = line.trimStart('#', '/').trim()
                val idx = stripped.indexOf(':')
                if (idx > 0) {
                    val key = stripped.substring(0, idx).trim().lowercase()
                    val value = stripped.substring(idx + 1).trim()
                    when (key) {
                        "profile-update-interval", "update-interval", "update_interval", "refresh-interval" -> {
                            if (intervalMinutes == null) {
                                intervalMinutes = parseDurationToMinutes(value, defaultUnitHours = true)
                            }
                        }
                        "profile-title", "title", "name" -> {
                            if (title.isNullOrBlank() && value.isNotBlank()) {
                                title = decodePossiblyBase64Title(value)
                            }
                        }
                    }
                }
            }
        }

        // Check JSON root metadata
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            runCatching {
                val obj = JSONObject(trimmed)
                if (title.isNullOrBlank()) {
                    title = obj.optString("title").ifBlank { obj.optString("profile_title") }.ifBlank { null }
                }
                if (intervalMinutes == null) {
                    val rawVal = listOf(
                        "profile_update_interval",
                        "profile-update-interval",
                        "update_interval",
                        "update-interval",
                        "refresh_interval_hours"
                    ).firstNotNullOfOrNull { key ->
                        if (obj.has(key) && !obj.isNull(key)) obj.get(key).toString() else null
                    }
                    if (!rawVal.isNullOrBlank()) {
                        intervalMinutes = parseDurationToMinutes(rawVal, defaultUnitHours = true)
                    } else if (obj.has("refresh_interval_minutes")) {
                        val mins = obj.optInt("refresh_interval_minutes", 0)
                        if (mins > 0) intervalMinutes = mins
                    }
                }
            }
        }

        return BodyMetadata(title = title, intervalMinutes = intervalMinutes)
    }

    private fun tryDecodeBase64IfNeeded(raw: String): String {
        if (raw.isBlank()) return raw
        if (raw.startsWith("{") || raw.startsWith("[") ||
            raw.contains("://") || raw.contains("proxies:") || raw.contains("BEGIN CERTIFICATE")
        ) {
            return raw
        }
        val compact = raw.replace("\\s+".toRegex(), "")
        if (compact.length < 16 || !compact.matches(Regex("^[A-Za-z0-9+/=_-]+$"))) {
            return raw
        }
        val decoded = decodeBase64Strict(compact) ?: return raw
        val isMostlyPrintable = decoded.count { it.code in 9..13 || it.code in 32..126 || it.code >= 160 } >=
            (decoded.length * 0.85)
        return if (isMostlyPrintable) decoded else raw
    }

    private fun decodeBase64Strict(input: String): String? {
        val normalized = input.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> normalized
        }
        val androidDecoded = runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), StandardCharsets.UTF_8)
        }.getOrNull()
        if (androidDecoded != null) return androidDecoded
        return runCatching {
            String(java.util.Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun parseJsonProfiles(
        jsonText: String,
        subscriptionId: Long?,
        fallbackPrefix: String
    ): List<MasqueProfileEntity> {
        val result = mutableListOf<MasqueProfileEntity>()
        runCatching {
            val trimmed = jsonText.trim()
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj ->
                        extractProfilesFromJsonObject(
                            root = obj,
                            subscriptionId = subscriptionId,
                            fallbackName = "$fallbackPrefix #${i + 1}",
                            out = result
                        )
                    }
                }
            } else {
                extractProfilesFromJsonObject(
                    root = JSONObject(trimmed),
                    subscriptionId = subscriptionId,
                    fallbackName = fallbackPrefix,
                    out = result
                )
            }
        }
        return result
    }

    /**
     * Handles:
     * 1. Xray / 3x-ui full config objects with `outbounds[]`, `remarks`, and `dns.servers[]`
     * 2. Wrapper objects with `profiles[]` or `nodes[]`
     * 3. Single flat MASQUE profile JSON objects
     */
    private fun extractProfilesFromJsonObject(
        root: JSONObject,
        subscriptionId: Long?,
        fallbackName: String,
        out: MutableList<MasqueProfileEntity>
    ) {
        val rootRemark = root.optString("remarks")
            .ifBlank { root.optString("remark") }
            .ifBlank { root.optString("name") }
            .ifBlank { root.optString("title") }
            .trim()
            .ifBlank { fallbackName }

        val rootDns = extractDnsServers(root.opt("dns"))

        when {
            root.has("profiles") && root.optJSONArray("profiles") != null -> {
                val arr = root.getJSONArray("profiles")
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj ->
                        extractProfilesFromJsonObject(obj, subscriptionId, "$rootRemark #${i + 1}", out)
                    }
                }
            }
            root.has("nodes") && root.optJSONArray("nodes") != null -> {
                val arr = root.getJSONArray("nodes")
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj ->
                        extractProfilesFromJsonObject(obj, subscriptionId, "$rootRemark #${i + 1}", out)
                    }
                }
            }
            (root.has("endpoints") && root.optJSONArray("endpoints") != null) ||
                (root.has("outbounds") && root.optJSONArray("outbounds") != null) -> {
                var nodeIndex = 0
                root.optJSONArray("endpoints")?.let { endpointsArr ->
                    for (i in 0 until endpointsArr.length()) {
                        val endpoint = endpointsArr.optJSONObject(i) ?: continue
                        if (isMasqueOutbound(endpoint)) {
                            nodeIndex++
                            val nodeFallback = if (nodeIndex == 1) rootRemark else "$rootRemark #$nodeIndex"
                            jsonObjectToProfile(
                                obj = endpoint,
                                subscriptionId = subscriptionId,
                                fallbackName = nodeFallback,
                                inheritedRemarks = rootRemark,
                                inheritedDns = rootDns
                            )?.let(out::add)
                        } else {
                            val candidateFallback = if (nodeIndex == 0) rootRemark else "$rootRemark #${nodeIndex + 1}"
                            MultiProtocolConfigParser.parseJsonOutbound(
                                outbound = endpoint,
                                subscriptionId = subscriptionId,
                                fallbackName = candidateFallback,
                                inheritedRemarks = rootRemark,
                                inheritedDns = rootDns
                            )?.let {
                                nodeIndex++
                                out.add(it)
                            }
                        }
                    }
                }
                root.optJSONArray("outbounds")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val outbound = arr.optJSONObject(i) ?: continue
                        if (isMasqueOutbound(outbound)) {
                            nodeIndex++
                            val nodeFallback = if (nodeIndex == 1) rootRemark else "$rootRemark #$nodeIndex"
                            jsonObjectToProfile(
                                obj = outbound,
                                subscriptionId = subscriptionId,
                                fallbackName = nodeFallback,
                                inheritedRemarks = rootRemark,
                                inheritedDns = rootDns
                            )?.let(out::add)
                        } else {
                            val candidateFallback = if (nodeIndex == 0) rootRemark else "$rootRemark #${nodeIndex + 1}"
                            MultiProtocolConfigParser.parseJsonOutbound(
                                outbound = outbound,
                                subscriptionId = subscriptionId,
                                fallbackName = candidateFallback,
                                inheritedRemarks = rootRemark,
                                inheritedDns = rootDns
                            )?.let {
                                nodeIndex++
                                out.add(it)
                            }
                        }
                    }
                }
            }
            else -> {
                if (isFlatOrMasqueProfile(root)) {
                    jsonObjectToProfile(
                        obj = root,
                        subscriptionId = subscriptionId,
                        fallbackName = rootRemark,
                        inheritedRemarks = null,
                        inheritedDns = rootDns
                    )?.let(out::add)
                } else {
                    MultiProtocolConfigParser.parseJsonOutbound(
                        outbound = root,
                        subscriptionId = subscriptionId,
                        fallbackName = rootRemark,
                        inheritedRemarks = null,
                        inheritedDns = rootDns
                    )?.let(out::add)
                }
            }
        }
    }

    private fun isMasqueOutbound(outbound: JSONObject): Boolean {
        val protocol = outbound.optString("protocol")
            .ifBlank { outbound.optString("type") }
            .trim()
            .lowercase()
        val network = outbound.optJSONObject("streamSettings")
            ?.optString("network")
            ?.trim()
            ?.lowercase()
            .orEmpty()
        val hasMasqueSettings = outbound.optJSONObject("streamSettings")?.optJSONObject("masqueSettings") != null

        if (protocol == "masque" || protocol == "masque-client" || protocol == "connect-ip" || protocol == "http3") return true
        if (network == "masque" || hasMasqueSettings) return true
        return false
    }

    private fun isFlatOrMasqueProfile(obj: JSONObject): Boolean {
        val protocol = obj.optString("protocol")
            .ifBlank { obj.optString("type") }
            .trim()
            .lowercase()
        if (protocol.isNotBlank() && protocol !in setOf("masque", "masque-client", "connect-ip", "http3")) {
            return false
        }
        return true
    }

    private fun extractDnsServers(dnsVal: Any?): String {
        return when (dnsVal) {
            is JSONArray -> (0 until dnsVal.length()).mapNotNull { idx ->
                when (val item = dnsVal.opt(idx)) {
                    is String -> item.trim().takeIf(String::isNotBlank)
                    is JSONObject -> item.optString("address").trim().takeIf(String::isNotBlank)
                    else -> null
                }
            }.joinToString(", ")
            is JSONObject -> extractDnsServers(dnsVal.opt("servers"))
            is String -> dnsVal.trim()
            else -> ""
        }
    }

    private fun extractStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            arr.optString(i).trim().takeIf(String::isNotBlank)?.let(list::add)
        }
        return list
    }

    private fun jsonObjectToProfile(
        obj: JSONObject,
        subscriptionId: Long?,
        fallbackName: String,
        inheritedRemarks: String? = null,
        inheritedDns: String = ""
    ): MasqueProfileEntity? {
        val settingsObj = obj.optJSONObject("settings")
        val streamSettings = obj.optJSONObject("streamSettings")
        val masqueSettings = streamSettings?.optJSONObject("masqueSettings")
            ?: obj.optJSONObject("masqueSettings")
        val tlsObj = streamSettings?.optJSONObject("tlsSettings")
            ?: obj.optJSONObject("tls")
            ?: obj.optJSONObject("tlsSettings")

        val rawServer = obj.optString("server")
            .ifBlank { obj.optString("server_address") }
            .ifBlank { obj.optString("endpoint") }
            .ifBlank { obj.optString("host") }
            .ifBlank { obj.optString("address") }
            .ifBlank { settingsObj?.optString("address").orEmpty() }
            .ifBlank { settingsObj?.optString("server").orEmpty() }
            .ifBlank { settingsObj?.optString("host").orEmpty() }
            .ifBlank { masqueSettings?.optString("address").orEmpty() }
            .ifBlank { masqueSettings?.optString("server").orEmpty() }
            .trim()

        if (rawServer.isBlank()) return null

        val (host, parsedPort) = splitHostAndPort(rawServer)
        if (!isValidHost(host)) return null

        val port = listOf(
            obj.optInt("port", -1),
            obj.optInt("server_port", -1),
            settingsObj?.optInt("port", -1) ?: -1,
            masqueSettings?.optInt("port", -1) ?: -1,
            parsedPort ?: -1
        ).firstOrNull { it in 1..65535 } ?: 443

        val sni = obj.optString("sni")
            .ifBlank { obj.optString("server_name") }
            .ifBlank { tlsObj?.optString("serverName").orEmpty() }
            .ifBlank { tlsObj?.optString("server_name").orEmpty() }
            .ifBlank { masqueSettings?.optString("sni").orEmpty() }
            .ifBlank { host }

        // Prefer config-level remarks over generic Xray outbound tag ("proxy")
        val outboundTag = obj.optString("tag").trim()
        val meaningfulTag = outboundTag.takeUnless { it.equals("proxy", ignoreCase = true) }.orEmpty()
        val name = obj.optString("name")
            .ifBlank { obj.optString("remarks") }
            .ifBlank { obj.optString("remark") }
            .ifBlank { obj.optString("profile_name") }
            .ifBlank { inheritedRemarks.orEmpty() }
            .ifBlank { meaningfulTag }
            .ifBlank { fallbackName }
            .trim()

        val alpnList = extractStringList(tlsObj?.optJSONArray("alpn"))
            .ifEmpty { extractStringList(obj.optJSONArray("alpn")) }
        val alpnString = alpnList.joinToString(", ")
            .ifBlank { obj.optString("alpn").trim() }

        val explicitTransport = obj.optString("transport")
            .ifBlank { masqueSettings?.optString("transport").orEmpty() }
            .ifBlank { obj.optString("mode") }
            .ifBlank {
                val net = obj.optString("network")
                if (net.equals("masque", ignoreCase = true)) "" else net
            }

        val transport = when {
            explicitTransport.isNotBlank() -> TransportMode.fromCode(explicitTransport).code
            alpnList.isNotEmpty() && alpnList.all { it.equals("h3", ignoreCase = true) } -> TransportMode.QUIC_H3.code
            alpnList.isNotEmpty() && alpnList.all { it.equals("h2", ignoreCase = true) } -> TransportMode.TCP_H2.code
            else -> TransportMode.AUTO.code
        }

        val addressList = extractStringList(obj.optJSONArray("address"))
        val arrayIpv4 = addressList.firstOrNull { !it.contains(':') }.orEmpty()
        val arrayIpv6 = addressList.firstOrNull { it.contains(':') }.orEmpty()

        val clientIpv4 = obj.optString("client_ipv4")
            .ifBlank { obj.optString("ipv4") }
            .ifBlank { obj.optString("ip") }
            .ifBlank { obj.optString("local_address") }
            .ifBlank { arrayIpv4 }
            .ifBlank { masqueSettings?.optString("ipv4").orEmpty() }
            .ifBlank { masqueSettings?.optString("ip").orEmpty() }
            .ifBlank { settingsObj?.optString("ipv4").orEmpty() }
            .ifBlank { "10.8.0.2/24" }

        val clientIpv6 = obj.optString("client_ipv6")
            .ifBlank { obj.optString("ipv6") }
            .ifBlank { arrayIpv6 }
            .ifBlank { masqueSettings?.optString("ipv6").orEmpty() }
            .ifBlank { settingsObj?.optString("ipv6").orEmpty() }

        val mtu = listOf(
            obj.optInt("mtu", -1),
            masqueSettings?.optInt("mtu", -1) ?: -1,
            settingsObj?.optInt("mtu", -1) ?: -1
        ).firstOrNull { it in 1200..1500 } ?: 1280

        val dns = extractDnsServers(obj.opt("dns"))
            .ifBlank { obj.optString("dns_servers").trim() }
            .ifBlank { inheritedDns }
            .ifBlank { "1.1.1.1, 9.9.9.9" }

        val path = obj.optString("connect_ip_path")
            .ifBlank { masqueSettings?.optString("path").orEmpty() }
            .ifBlank { masqueSettings?.optString("template").orEmpty() }
            .ifBlank { settingsObj?.optString("path").orEmpty() }
            .ifBlank { obj.optString("path") }
            .ifBlank { obj.optString("template") }
            .ifBlank { "/.well-known/masque/ip/*/*/" }

        val authUser = masqueSettings?.optString("user").orEmpty()
            .ifBlank { masqueSettings?.optString("username").orEmpty() }
            .ifBlank { settingsObj?.optString("user").orEmpty() }
            .ifBlank { obj.optString("user") }
            .ifBlank { obj.optString("username") }
            .trim()

        val token = masqueSettings?.optString("pass").orEmpty()
            .ifBlank { masqueSettings?.optString("password").orEmpty() }
            .ifBlank { masqueSettings?.optString("token").orEmpty() }
            .ifBlank { settingsObj?.optString("pass").orEmpty() }
            .ifBlank { settingsObj?.optString("password").orEmpty() }
            .ifBlank { settingsObj?.optString("token").orEmpty() }
            .ifBlank { obj.optString("pass") }
            .ifBlank { obj.optString("token") }
            .ifBlank { obj.optString("auth_token") }
            .ifBlank { obj.optString("password") }
            .ifBlank { obj.optString("key") }

        val clientCert = obj.optString("client_cert")
            .ifBlank { obj.optString("cert") }
            .ifBlank { obj.optString("client_cert_pem") }
            .ifBlank { masqueSettings?.optString("client_cert").orEmpty() }

        val clientKey = obj.optString("client_key")
            .ifBlank { obj.optString("private_key") }
            .ifBlank { obj.optString("private-key") }
            .ifBlank { obj.optString("client_key_pem") }
            .ifBlank { masqueSettings?.optString("client_key").orEmpty() }

        val caCert = obj.optString("ca_cert")
            .ifBlank { obj.optString("ca") }
            .ifBlank { obj.optString("ca_cert_pem") }
            .ifBlank { masqueSettings?.optString("ca_cert").orEmpty() }

        val serverPubKey = obj.optString("public_key")
            .ifBlank { obj.optString("public-key") }
            .ifBlank { obj.optString("server_public_key") }
            .ifBlank { masqueSettings?.optString("public_key").orEmpty() }

        val echConfig = obj.optString("ech")
            .ifBlank { obj.optString("ech_config") }
            .ifBlank { tlsObj?.optString("echConfigList").orEmpty() }
            .ifBlank { tlsObj?.optJSONObject("ech")?.optString("config").orEmpty() }
            .ifBlank { masqueSettings?.optString("ech").orEmpty() }

        val insecure = obj.optBoolean(
            "insecure",
            tlsObj?.optBoolean("allowInsecure", tlsObj.optBoolean("insecure", false)) ?: false
        )

        val isSingBoxMasqueEndpoint = obj.optString("type").equals("masque-client", ignoreCase = true)
        val protocolMetaJson = if (isSingBoxMasqueEndpoint) {
            JSONObject().apply {
                put("sourceFormat", "singbox-endpoint")
                put("rawEndpoint", obj)
                val protoField = obj.optString("protocol").trim()
                if (protoField.isNotBlank()) put("protocol", protoField)
            }.toString()
        } else {
            ""
        }
        val sourceLabel = when {
            isSingBoxMasqueEndpoint -> "singbox-json"
            streamSettings != null || settingsObj != null -> "xray-json"
            else -> "json"
        }

        return MasqueProfileEntity(
            subscriptionId = subscriptionId,
            stableKey = buildStableKey(host, port, name),
            name = name,
            serverHost = host,
            serverPort = port,
            sni = sni,
            connectIpPath = path,
            transport = transport,
            clientIpv4 = clientIpv4,
            clientIpv6 = clientIpv6,
            mtu = mtu,
            dnsServers = dns,
            authUsername = authUser,
            authToken = token,
            alpn = alpnString,
            clientCertPem = clientCert,
            clientKeyPem = clientKey,
            caCertPem = caCert,
            serverPublicKey = serverPubKey,
            echConfig = echConfig,
            insecureSkipVerify = insecure,
            protocolMetaJson = protocolMetaJson,
            rawConfigSource = sourceLabel
        )
    }

    private fun parseYamlMasqueProfiles(
        yaml: String,
        subscriptionId: Long?,
        fallbackPrefix: String
    ): List<MasqueProfileEntity> {
        val profiles = mutableListOf<MasqueProfileEntity>()
        val blocks = mutableListOf<MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null

        yaml.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            if (trimmed.startsWith("- ")) {
                val block = mutableMapOf<String, String>()
                current = block
                blocks.add(block)
                val rest = trimmed.removePrefix("- ").trim()
                parseYamlKeyValue(rest)?.let { (k, v) -> block[k] = v }
            } else {
                val activeBlock = current
                if (activeBlock != null && !trimmed.endsWith(":")) {
                    parseYamlKeyValue(trimmed)?.let { (k, v) -> activeBlock[k] = v }
                }
            }
        }

        blocks.forEachIndexed { idx, map ->
            val type = map["type"]?.lowercase()
            if (type != null && type != "masque" && type != "connect-ip") {
                MultiProtocolConfigParser.parseYamlProxyBlock(
                    map = map,
                    subscriptionId = subscriptionId,
                    fallbackName = "$fallbackPrefix #${idx + 1}"
                )?.let(profiles::add)
                return@forEachIndexed
            }
            val server = map["server"] ?: map["host"] ?: return@forEachIndexed
            if (!isValidHost(server)) return@forEachIndexed
            val port = map["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
            val name = map["name"]?.ifBlank { null } ?: "$fallbackPrefix #${idx + 1}"
            val sni = map["sni"] ?: map["servername"] ?: server
            profiles.add(
                MasqueProfileEntity(
                    subscriptionId = subscriptionId,
                    stableKey = buildStableKey(server, port, name),
                    name = name,
                    serverHost = server,
                    serverPort = port,
                    sni = sni,
                    connectIpPath = map["path"] ?: "/.well-known/masque/ip/*/*/",
                    transport = TransportMode.fromCode(map["network"] ?: map["transport"]).code,
                    clientIpv4 = map["ip"] ?: map["ipv4"] ?: "10.8.0.2/24",
                    clientIpv6 = map["ipv6"].orEmpty(),
                    mtu = (map["mtu"]?.toIntOrNull() ?: 1280).coerceIn(1200, 1500),
                    dnsServers = map["dns"] ?: "1.1.1.1, 9.9.9.9",
                    authToken = map["password"] ?: map["token"].orEmpty(),
                    clientKeyPem = map["private-key"] ?: map["private_key"].orEmpty(),
                    serverPublicKey = map["public-key"] ?: map["public_key"].orEmpty(),
                    echConfig = map["ech"] ?: map["ech-config"].orEmpty(),
                    insecureSkipVerify = map["skip-cert-verify"]?.equals("true", ignoreCase = true) == true,
                    rawConfigSource = "yaml"
                )
            )
        }
        return profiles
    }

    private fun parseYamlKeyValue(line: String): Pair<String, String>? {
        val idx = line.indexOf(':')
        if (idx <= 0) return null
        val key = line.substring(0, idx).trim().lowercase()
        val value = line.substring(idx + 1).trim().trim('"', '\'')
        return key to value
    }

    private fun parseSingleUri(
        line: String,
        subscriptionId: Long?,
        fallbackName: String
    ): MasqueProfileEntity? {
        val supportedSchemes = listOf("masque://", "connect-ip://", "h3://", "quic://", "https://")
        val lower = line.lowercase()
        val matchedScheme = supportedSchemes.firstOrNull { lower.startsWith(it) } ?: return null

        // For generic https:// lines, only treat as a profile if it explicitly looks like a MASQUE endpoint
        if (matchedScheme == "https://" && !lower.contains("masque") && !lower.contains("connect-ip") && !lower.contains("#")) {
            return null
        }

        return runCatching {
            val normalizedForUri = if (matchedScheme == "masque://" || matchedScheme == "connect-ip://") {
                "https://" + line.substring(matchedScheme.length)
            } else {
                line
            }
            val parsed = URI(normalizedForUri)
            val host = parsed.host?.trim().orEmpty()
            if (!isValidHost(host)) return@runCatching null
            val port = parsed.port.takeIf { it in 1..65535 } ?: 443
            val queryParams = parseQueryParameters(parsed.rawQuery.orEmpty())

            val remark = parsed.rawFragment?.let {
                runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
            }?.trim()?.ifBlank { null } ?: fallbackName

            val rawUserInfo = parsed.rawUserInfo?.let {
                runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
            }.orEmpty()
            val (uriUser, uriPassOrToken) = if (rawUserInfo.contains(":")) {
                rawUserInfo.substringBefore(":") to rawUserInfo.substringAfter(":")
            } else {
                "" to rawUserInfo
            }
            val authUser = uriUser.ifBlank { queryParams["user"].orEmpty().ifBlank { queryParams["username"].orEmpty() } }
            val token = uriPassOrToken
                .ifBlank { queryParams["pass"].orEmpty() }
                .ifBlank { queryParams["password"].orEmpty() }
                .ifBlank { queryParams["token"].orEmpty() }
                .ifBlank { queryParams["auth"].orEmpty() }

            val sni = queryParams["sni"]
                ?: queryParams["peer"]
                ?: queryParams["servername"]
                ?: host

            val alpn = queryParams["alpn"].orEmpty()
            val transport = TransportMode.fromCode(
                queryParams["transport"] ?: queryParams["network"] ?: queryParams["mode"]
            ).code

            val path = parsed.rawPath?.takeIf { it.isNotBlank() && it != "/" }
                ?: queryParams["path"]
                ?: queryParams["template"]
                ?: "/.well-known/masque/ip/*/*/"

            val mtu = (queryParams["mtu"]?.toIntOrNull() ?: 1280).coerceIn(1200, 1500)

            MasqueProfileEntity(
                subscriptionId = subscriptionId,
                stableKey = buildStableKey(host, port, remark),
                name = remark,
                serverHost = host,
                serverPort = port,
                sni = sni,
                connectIpPath = path,
                transport = transport,
                clientIpv4 = queryParams["ip"] ?: queryParams["ipv4"] ?: "10.8.0.2/24",
                clientIpv6 = queryParams["ipv6"].orEmpty(),
                mtu = mtu,
                dnsServers = queryParams["dns"] ?: "1.1.1.1, 9.9.9.9",
                authUsername = authUser,
                authToken = token,
                alpn = alpn,
                clientCertPem = decodeInlinePem(queryParams["cert"] ?: queryParams["client_cert"].orEmpty()),
                clientKeyPem = decodeInlinePem(
                    queryParams["key"] ?: queryParams["client_key"] ?: queryParams["private_key"] ?: queryParams["private-key"].orEmpty()
                ),
                caCertPem = decodeInlinePem(queryParams["ca"] ?: queryParams["ca_cert"].orEmpty()),
                serverPublicKey = queryParams["pub"] ?: queryParams["public_key"] ?: queryParams["public-key"].orEmpty(),
                echConfig = queryParams["ech"] ?: queryParams["ech_config"].orEmpty(),
                insecureSkipVerify = queryParams["insecure"] == "1" || queryParams["insecure"]?.equals("true", ignoreCase = true) == true,
                rawConfigSource = "uri"
            )
        }.getOrNull()
    }

    private fun decodeInlinePem(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.contains("BEGIN ")) return trimmed
        val decoded = decodeBase64Strict(trimmed)
        return if (decoded != null && decoded.contains("BEGIN ")) decoded else trimmed
    }

    private fun parseQueryParameters(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        rawQuery.split("&").forEach { pair ->
            val parts = pair.split("=", limit = 2)
            if (parts.isNotEmpty() && parts[0].isNotBlank()) {
                val key = runCatching { URLDecoder.decode(parts[0], "UTF-8") }.getOrDefault(parts[0]).lowercase()
                val value = if (parts.size == 2) {
                    runCatching { URLDecoder.decode(parts[1], "UTF-8") }.getOrDefault(parts[1])
                } else ""
                result[key] = value
            }
        }
        return result
    }

    private fun splitHostAndPort(raw: String): Pair<String, Int?> {
        val cleaned = raw.removePrefix("https://").removePrefix("masque://").substringBefore("/")
        if (cleaned.startsWith("[")) {
            val endBracket = cleaned.indexOf(']')
            if (endBracket > 0) {
                val host = cleaned.substring(1, endBracket)
                val portPart = cleaned.substring(endBracket + 1).removePrefix(":")
                return host to portPart.toIntOrNull()
            }
        }
        val colonCount = cleaned.count { it == ':' }
        if (colonCount == 1) {
            val host = cleaned.substringBefore(':')
            val port = cleaned.substringAfter(':').toIntOrNull()
            return host to port
        }
        return cleaned to null
    }

    private fun isValidHost(host: String): Boolean {
        if (host.isBlank() || host.length > 253) return false
        if (host.any { it.isWhitespace() || it == '/' || it == '\\' }) return false
        return true
    }

    private fun sanitizeExternalUrl(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        return if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            trimmed
        } else null
    }

    private fun buildStableKey(host: String, port: Int, name: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${host.lowercase()}:$port:${name.lowercase()}".toByteArray(StandardCharsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun deduplicateProfiles(profiles: List<MasqueProfileEntity>): List<MasqueProfileEntity> {
        val seen = LinkedHashMap<String, MasqueProfileEntity>()
        for (p in profiles) {
            seen[p.stableKey] = p
        }
        return seen.values.toList()
    }
}
