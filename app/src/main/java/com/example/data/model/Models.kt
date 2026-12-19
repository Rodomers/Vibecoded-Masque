package com.example.data.model

import android.graphics.drawable.Drawable

enum class SplitTunnelMode(val code: String) {
    ALL("all"),
    BYPASS("bypass"),
    INCLUDE("include");

    companion object {
        fun fromCode(code: String?): SplitTunnelMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ALL
    }
}

enum class IntervalSource(val code: String) {
    HTTP_HEADER("http_header"),
    URL_PARAM("url_param"),
    PAYLOAD_META("payload_meta"),
    MANUAL_FALLBACK("manual_fallback");

    companion object {
        fun fromCode(code: String?): IntervalSource =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: MANUAL_FALLBACK
    }
}

enum class ThemeMode(val code: String, val labelRu: String) {
    SYSTEM("system", "Системная"),
    LIGHT("light", "Светлая"),
    DARK("dark", "Тёмная");

    companion object {
        fun fromCode(code: String?): ThemeMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SYSTEM
    }
}

enum class VpnConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR
}

enum class CoreFreshness {
    UP_TO_DATE,
    OUTDATED,
    NOT_BUNDLED,
    UNKNOWN
}

data class CoreVersionStatus(
    val coreId: String,
    val name: String,
    val sourceLabel: String,
    val installedVersion: String,
    val latestVersion: String?,
    val isBundled: Boolean,
    val freshness: CoreFreshness
)

data class SubscriptionUserInfo(
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireEpochSeconds: Long? = null
)

data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
    val icon: Drawable? = null
)
