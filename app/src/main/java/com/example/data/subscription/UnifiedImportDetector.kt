package com.example.data.subscription

import com.example.data.model.VpnProtocol
import java.net.URI

enum class ImportInputMode(val labelRu: String) {
    AUTO("Авто"),
    SUBSCRIPTION("Подписка"),
    CONFIG("Конфиг")
}

sealed interface DetectedInput {
    data object Empty : DetectedInput
    data class SubscriptionUrl(
        val url: String,
        val is3xuiSubEndpoint: Boolean
    ) : DetectedInput
    data class DirectConfig(
        val nodeCount: Int,
        val protocols: List<VpnProtocol>
    ) : DetectedInput
    data object Unknown : DetectedInput
}

/**
 * Auto-detects whether user input in the unified Add dialog is an HTTP(S) subscription URL
 * or a direct VPN config/key/URI/JSON/YAML/WireGuard INI.
 */
object UnifiedImportDetector {

    private val SUB_PATH_HINT = Regex("(?i)/sub/")

    fun detect(raw: String): DetectedInput {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return DetectedInput.Empty

        val lines = trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size == 1 && looksLikeSubscriptionUrl(lines[0])) {
            val url = lines[0]
            return DetectedInput.SubscriptionUrl(
                url = url,
                is3xuiSubEndpoint = SUB_PATH_HINT.containsMatchIn(url)
            )
        }

        val parsed = MasqueConfigParser.parseProfiles(
            rawInput = trimmed,
            subscriptionId = null,
            fallbackNamePrefix = "VPN"
        )
        if (parsed.isNotEmpty()) {
            return DetectedInput.DirectConfig(
                nodeCount = parsed.size,
                protocols = parsed.map { it.vpnProtocol }.distinct()
            )
        }

        return DetectedInput.Unknown
    }

    fun looksLikeSubscriptionUrl(singleLine: String): Boolean {
        val lower = singleLine.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false
        if (singleLine.any { it.isWhitespace() }) return false
        val uri = runCatching { URI(singleLine) }.getOrNull() ?: return false
        return !uri.host.isNullOrBlank()
    }
}
