package com.example.data.subscription

import com.example.data.model.SplitTunnelMode
import org.json.JSONArray
import org.json.JSONObject

data class ParsedSplitAppList(
    val packages: List<String>,
    val detectedMode: SplitTunnelMode?,
    val detectedFormat: String
)

/**
 * Multi-client parser and exporter for Android per-app split-tunneling lists.
 *
 * Compatible with:
 * - v2rayNG / NekoBox / Exclave / Incy / Amnezia (plain newline-separated package names)
 * - Happ / Xray / V2Ray JSON routing rules (`routing.rules[].package_name`, `per-app-proxy-list`)
 * - Hiddify / sing-box JSON (`include_package`, `exclude_package`, `bypass_apps`, `include_apps`)
 * - YAML package lists (`- com.example.app`)
 */
object SplitTunnelListCodec {

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    private val INCLUDE_KEYS = setOf(
        "include_package", "includepackage", "include_apps", "includeapps",
        "allowedapplications", "allowed_applications", "proxy_apps", "vpn_apps",
        "proxy_packages", "include"
    )
    private val BYPASS_KEYS = setOf(
        "exclude_package", "excludepackage", "exclude_apps", "excludeapps",
        "bypass_apps", "bypassapps", "disallowedapplications", "disallowed_applications",
        "direct_apps", "bypass_packages", "exclude", "bypass"
    )
    private val GENERIC_PACKAGE_KEYS = setOf(
        "package_name", "packagename", "packages", "package", "apps", "app_list",
        "applist", "per_app_proxy_list", "per-app-proxy-list", "perappproxylist",
        "per_app_list", "split_apps", "split_tunnel_apps", "process_name"
    )

    fun isValidAndroidPackage(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.length < 4 || trimmed.length > 200) return false
        if (!PACKAGE_NAME_REGEX.matches(trimmed)) return false
        val lower = trimmed.lowercase()
        // Reject common domain/file extensions that aren't Android package names
        if (lower.startsWith("http.") || lower.startsWith("www.")) return false
        val lastSeg = lower.substringAfterLast('.')
        if (lastSeg in setOf("json", "txt", "yaml", "yml", "apk", "aar", "conf", "html", "htm")) {
            return false
        }
        return true
    }

    fun parseAppList(raw: String, excludeOwnPackage: String? = null): ParsedSplitAppList {
        val trimmed = raw.trim().removePrefix("\uFEFF")
        if (trimmed.isBlank()) {
            return ParsedSplitAppList(emptyList(), null, "Пустой список")
        }

        // 1. Try JSON object or JSON array (Happ, Hiddify, sing-box, Xray, MasqueVPN JSON)
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonParsed = runCatching { parseJson(trimmed, excludeOwnPackage) }.getOrNull()
            if (jsonParsed != null && jsonParsed.packages.isNotEmpty()) {
                return jsonParsed
            }
        }

        // 2. Plain text / YAML / CSV (v2rayNG, NekoBox, Incy, Amnezia, Exclave)
        val packages = linkedSetOf<String>()
        var detectedMode: SplitTunnelMode? = null
        var looksLikeYaml = false

        trimmed.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach

            // Check optional mode hint in comments or header lines
            val lowerLine = line.lowercase()
            if (lowerLine.startsWith("#") || lowerLine.startsWith("//") || lowerLine.startsWith("mode")) {
                when {
                    lowerLine.contains("bypass") || lowerLine.contains("exclude") || lowerLine.contains("обход") ->
                        detectedMode = SplitTunnelMode.BYPASS
                    lowerLine.contains("include") || lowerLine.contains("proxy") || lowerLine.contains("только") ->
                        detectedMode = SplitTunnelMode.INCLUDE
                }
                if (lowerLine.startsWith("#") || lowerLine.startsWith("//")) return@forEach
            }

            val stripped = line
                .removePrefix("- ")
                .also { if (line.startsWith("- ")) looksLikeYaml = true }
                .trim()
                .trim('"', '\'', ',')

            // Split by comma, semicolon, or whitespace
            stripped.split(',', ';', ' ', '\t').forEach { token ->
                val cleaned = cleanPackageToken(token)
                if (isValidAndroidPackage(cleaned) && cleaned != excludeOwnPackage) {
                    packages.add(cleaned)
                }
            }
        }

        val formatLabel = when {
            looksLikeYaml -> "YAML список"
            else -> "v2rayNG / NekoBox / TXT"
        }
        return ParsedSplitAppList(
            packages = packages.toList(),
            detectedMode = detectedMode,
            detectedFormat = formatLabel
        )
    }

    /**
     * Plain-text export directly compatible with v2rayNG, NekoBox, Exclave, Incy, and Amnezia.
     */
    fun exportAsPlainText(packages: List<String>): String =
        packages
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .joinToString("\n")

    /**
     * JSON export compatible with Happ, Hiddify, sing-box, and MasqueVPN backup/import.
     */
    fun exportAsJson(mode: SplitTunnelMode, packages: List<String>): String {
        val sorted = packages
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

        val root = JSONObject()
        root.put("format", "masquevpn-split-apps-v1")
        val effectiveMode = if (mode == SplitTunnelMode.ALL) SplitTunnelMode.BYPASS else mode
        root.put("mode", effectiveMode.code)

        val arr = JSONArray()
        sorted.forEach { arr.put(it) }

        if (effectiveMode == SplitTunnelMode.INCLUDE) {
            root.put("include_package", arr)
        } else {
            root.put("exclude_package", arr)
        }
        root.put("package_name", JSONArray(sorted))
        return root.toString(2)
    }

    private fun parseJson(trimmed: String, excludeOwnPackage: String?): ParsedSplitAppList {
        val packages = linkedSetOf<String>()
        var detectedMode: SplitTunnelMode? = null
        var formatLabel = "JSON (Happ / Hiddify / sing-box)"

        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            extractStringsFromArray(arr, packages, excludeOwnPackage)
            return ParsedSplitAppList(packages.toList(), null, "JSON массив")
        }

        val root = JSONObject(trimmed)

        // Check top-level mode hints
        parseModeHint(root)?.let { detectedMode = it }

        val fmt = root.optString("format").lowercase()
        if (fmt.contains("masquevpn")) {
            formatLabel = "MasqueVPN JSON"
        } else if (root.has("routing") || root.has("outbounds")) {
            formatLabel = "Xray / Happ JSON"
        } else if (root.has("route") || root.has("inbounds")) {
            formatLabel = "sing-box / Hiddify JSON"
        }

        fun visitObject(obj: JSONObject) {
            if (detectedMode == null) {
                parseModeHint(obj)?.let { detectedMode = it }
            }
            val outboundHint = obj.optString("outboundTag")
                .ifBlank { obj.optString("outbound") }
                .lowercase()

            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val key = rawKey.lowercase().trim()
                val value = obj.opt(rawKey) ?: continue

                when {
                    key in INCLUDE_KEYS -> {
                        val before = packages.size
                        extractValue(value, packages, excludeOwnPackage)
                        if (packages.size > before && detectedMode == null) {
                            detectedMode = SplitTunnelMode.INCLUDE
                        }
                    }
                    key in BYPASS_KEYS -> {
                        val before = packages.size
                        extractValue(value, packages, excludeOwnPackage)
                        if (packages.size > before && detectedMode == null) {
                            detectedMode = SplitTunnelMode.BYPASS
                        }
                    }
                    key in GENERIC_PACKAGE_KEYS -> {
                        val before = packages.size
                        extractValue(value, packages, excludeOwnPackage)
                        if (packages.size > before && detectedMode == null) {
                            when {
                                outboundHint.contains("direct") || outboundHint.contains("bypass") ->
                                    detectedMode = SplitTunnelMode.BYPASS
                                outboundHint.contains("proxy") || outboundHint.contains("vpn") || outboundHint.contains("masque") ->
                                    detectedMode = SplitTunnelMode.INCLUDE
                            }
                        }
                    }
                    value is JSONObject -> visitObject(value)
                    value is JSONArray -> {
                        for (i in 0 until value.length()) {
                            val item = value.opt(i)
                            if (item is JSONObject) visitObject(item)
                        }
                    }
                }
            }
        }

        visitObject(root)
        return ParsedSplitAppList(packages.toList(), detectedMode, formatLabel)
    }

    private fun parseModeHint(obj: JSONObject): SplitTunnelMode? {
        val modeStr = listOf("mode", "split_mode", "per_app_proxy_mode", "perAppProxyMode", "proxy_mode")
            .firstNotNullOfOrNull { key -> obj.optString(key).takeIf { it.isNotBlank() } }
            ?.lowercase()
        if (modeStr != null) {
            return when {
                modeStr.contains("bypass") || modeStr.contains("exclude") || modeStr.contains("direct") ->
                    SplitTunnelMode.BYPASS
                modeStr.contains("include") || modeStr.contains("allow") || modeStr.contains("proxy") ->
                    SplitTunnelMode.INCLUDE
                else -> null
            }
        }
        if (obj.has("bypass_mode") || obj.has("bypassApps") || obj.has("isBypass")) {
            val isBypass = obj.optBoolean("bypass_mode", obj.optBoolean("bypassApps", obj.optBoolean("isBypass", false)))
            return if (isBypass) SplitTunnelMode.BYPASS else SplitTunnelMode.INCLUDE
        }
        return null
    }

    private fun extractValue(value: Any, out: MutableSet<String>, excludeOwnPackage: String?) {
        when (value) {
            is JSONArray -> extractStringsFromArray(value, out, excludeOwnPackage)
            is String -> {
                value.split('\n', ',', ';', ' ').forEach { token ->
                    val cleaned = cleanPackageToken(token)
                    if (isValidAndroidPackage(cleaned) && cleaned != excludeOwnPackage) {
                        out.add(cleaned)
                    }
                }
            }
        }
    }

    private fun extractStringsFromArray(arr: JSONArray, out: MutableSet<String>, excludeOwnPackage: String?) {
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            if (item is String) {
                val cleaned = cleanPackageToken(item)
                if (isValidAndroidPackage(cleaned) && cleaned != excludeOwnPackage) {
                    out.add(cleaned)
                }
            }
        }
    }

    private fun cleanPackageToken(raw: String): String {
        var s = raw.trim().trim('"', '\'', ',', ';')
        for (prefix in listOf("package:", "app:", "android:", "pkg:")) {
            if (s.startsWith(prefix, ignoreCase = true)) {
                s = s.substring(prefix.length).trim()
            }
        }
        return s
    }
}
