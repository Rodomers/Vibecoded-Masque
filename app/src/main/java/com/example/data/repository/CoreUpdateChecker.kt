package com.example.data.repository

import com.example.data.model.CoreFreshness
import com.example.data.model.CoreVersionStatus
import com.example.data.model.SupportedCoreEntry
import com.example.updater.SemVerComparator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Read-only upstream version checker for all non-MASQUE VPN cores bundled or supported in `:cores`:
 * - sing-box-lx (`Leadaxe/sing-box-lx` via GitHub Releases API, with pre-release fallback)
 * - AmneziaWG / WireGuard (`amnezia-vpn/amneziawg-android` official GitHub Releases vs Maven fork `2.3.7`)
 * - Xray-core (`2dust/AndroidLibXrayLite` via GitHub Releases API — optional fallback)
 *
 * Intentionally never prompts to download or dynamically update native `.aar` / `.so` binaries.
 */
class CoreUpdateChecker {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun checkAllCoreVersions(
        supportedCores: List<SupportedCoreEntry>
    ): List<CoreVersionStatus> = coroutineScope {
        val byId = supportedCores.associateBy { it.id }

        val singBoxDeferred = async(Dispatchers.IO) {
            val entry = byId["singbox_libbox"]
            val bundled = entry?.isBundled == true
            val detectedVersion = entry?.versionLabel?.trim().orEmpty()
                .takeIf { it.isNotBlank() && !it.equals("libbox", ignoreCase = true) }
            val aarName = entry?.aarFileName?.takeIf { it.isNotBlank() } ?: "libbox.aar"
            // Never call Libbox.version() eagerly in the UI process (would load libgojni.so).
            // Use the version extracted by Gradle from the bundled `libbox-<ver>.aar` filename.
            val installed = when {
                !bundled -> "не подключено"
                detectedVersion != null -> "$detectedVersion ($aarName)"
                else -> "подключено ($aarName, версия не в имени)"
            }
            val latest = fetchGithubLatestTag(SINGBOX_LX_LATEST_RELEASE_API)
                ?: fetchGithubLatestTag(SINGBOX_LX_RELEASES_LIST_API)
            buildStatus(
                coreId = "singbox_libbox",
                name = "sing-box-lx (единое ядро)",
                sourceLabel = "Leadaxe/sing-box-lx",
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = detectedVersion.takeIf { bundled }
            )
        }

        val awgDeferred = async(Dispatchers.IO) {
            val entry = byId["amneziawg_go"]
            val isLocalAar = entry?.source == com.example.data.model.CoreSourceType.LOCAL_AAR
            val rawVersion = entry?.versionLabel?.trim().orEmpty()
            val comparableVersion = rawVersion
                .takeIf { it.isNotBlank() && !it.equals("local", ignoreCase = true) }
            val bundled = entry?.isBundled == true
            val aarName = entry?.aarFileName?.takeIf { it.isNotBlank() } ?: "amneziawg.aar"
            val installed = when {
                isLocalAar && comparableVersion != null -> "$comparableVersion ($aarName)"
                isLocalAar -> "локальный ($aarName, версия не в имени)"
                else -> rawVersion.ifBlank { "2.3.7" }
            }
            val latest = fetchGithubLatestTag(AMNEZIAWG_OFFICIAL_LATEST_API)
                ?: fetchGithubLatestTag(AMNEZIAWG_OFFICIAL_LIST_API)
                ?: fetchMavenLatestVersion(AMNEZIAWG_MAVEN_METADATA_URL)
            buildStatus(
                coreId = "amneziawg_go",
                name = if (isLocalAar) "AmneziaWG (локальный .aar)" else "AmneziaWG / WireGuard (резерв)",
                sourceLabel = if (isLocalAar) {
                    "Локальный .aar · GitHub (офиц.)"
                } else {
                    "Maven ${rawVersion.ifBlank { "2.3.7" }} (форк) · GitHub (офиц.)"
                },
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = comparableVersion
            )
        }

        val xrayDeferred = async(Dispatchers.IO) {
            val entry = byId["xray_libv2ray"]
            val bundled = entry?.isBundled == true
            val installed = if (bundled) {
                entry.versionLabel.takeIf { it.isNotBlank() } ?: "v26.12.11"
            } else {
                "не подключено (опционально)"
            }
            val latest = fetchGithubLatestTag(XRAY_RELEASES_API)
            buildStatus(
                coreId = "xray_libv2ray",
                name = "Xray-core (резерв)",
                sourceLabel = "GitHub Releases",
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = installed.takeIf { bundled }
            )
        }

        listOf(singBoxDeferred.await(), awgDeferred.await(), xrayDeferred.await())
    }

    private fun buildStatus(
        coreId: String,
        name: String,
        sourceLabel: String,
        installedVersion: String,
        latestVersion: String?,
        isBundled: Boolean,
        comparableInstalledVersion: String?
    ): CoreVersionStatus {
        val freshness = when {
            !isBundled -> CoreFreshness.NOT_BUNDLED
            latestVersion.isNullOrBlank() -> CoreFreshness.UNKNOWN
            comparableInstalledVersion.isNullOrBlank() -> CoreFreshness.UNKNOWN
            SemVerComparator.isNewer(latestVersion, comparableInstalledVersion) -> CoreFreshness.OUTDATED
            else -> CoreFreshness.UP_TO_DATE
        }
        return CoreVersionStatus(
            coreId = coreId,
            name = name,
            sourceLabel = sourceLabel,
            installedVersion = installedVersion,
            latestVersion = latestVersion,
            isBundled = isBundled,
            freshness = freshness
        )
    }

    private suspend fun fetchMavenLatestVersion(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "VbPN-Android/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseMavenReleaseVersion(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    private suspend fun fetchGithubLatestTag(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "VbPN-Android/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseLatestTagFromReleasesJson(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    companion object {
        const val SINGBOX_LX_LATEST_RELEASE_API =
            "https://api.github.com/repos/Leadaxe/sing-box-lx/releases/latest"
        const val SINGBOX_LX_RELEASES_LIST_API =
            "https://api.github.com/repos/Leadaxe/sing-box-lx/releases?per_page=1"
        const val AMNEZIAWG_OFFICIAL_LATEST_API =
            "https://api.github.com/repos/amnezia-vpn/amneziawg-android/releases/latest"
        const val AMNEZIAWG_OFFICIAL_LIST_API =
            "https://api.github.com/repos/amnezia-vpn/amneziawg-android/releases?per_page=1"
        const val AMNEZIAWG_MAVEN_METADATA_URL =
            "https://repo1.maven.org/maven2/com/zaneschepke/amneziawg-android/maven-metadata.xml"
        const val XRAY_RELEASES_API =
            "https://api.github.com/repos/2dust/AndroidLibXrayLite/releases/latest"

        /**
         * Extracts `tag_name` from either a GitHub `/releases/latest` JSON object
         * or a `/releases?per_page=1` JSON array (covers pre-release-only repos).
         */
        fun parseLatestTagFromReleasesJson(body: String): String? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            return runCatching {
                when {
                    trimmed.startsWith("{") -> JSONObject(trimmed).optString("tag_name")
                    trimmed.startsWith("[") -> {
                        val arr = JSONArray(trimmed)
                        if (arr.length() > 0) arr.optJSONObject(0)?.optString("tag_name").orEmpty() else ""
                    }
                    else -> ""
                }.trim().takeIf { it.isNotBlank() }
            }.getOrNull()
        }

        /**
         * Extracts `<release>` (falling back to `<latest>`) from standard Maven metadata XML.
         */
        fun parseMavenReleaseVersion(xml: String): String? {
            val release = Regex("""<release>\s*([^<\s]+)\s*</release>""").find(xml)?.groupValues?.getOrNull(1)
            if (!release.isNullOrBlank()) return release.trim()
            val latest = Regex("""<latest>\s*([^<\s]+)\s*</latest>""").find(xml)?.groupValues?.getOrNull(1)
            return latest?.trim()?.takeIf { it.isNotBlank() }
        }
    }
}
