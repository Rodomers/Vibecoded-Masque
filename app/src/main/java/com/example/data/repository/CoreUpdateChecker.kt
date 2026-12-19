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
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Read-only upstream version checker for all non-MASQUE VPN cores bundled or supported in `:cores`:
 * - AmneziaWG / WireGuard (`com.zaneschepke:amneziawg-android` via Maven Central metadata)
 * - Xray-core (`2dust/AndroidLibXrayLite` via GitHub Releases API)
 * - sing-box (`singbox-android/libbox` via GitHub Releases API, fallback `SagerNet/sing-box`)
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

        val awgDeferred = async(Dispatchers.IO) {
            val entry = byId["amneziawg_go"]
            val installed = entry?.versionLabel?.takeIf { it.isNotBlank() } ?: "2.3.7"
            val bundled = entry?.isBundled == true
            val latest = fetchMavenLatestVersion(AMNEZIAWG_MAVEN_METADATA_URL)
            buildStatus(
                coreId = "amneziawg_go",
                name = "AmneziaWG / WireGuard",
                sourceLabel = "Maven Central",
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = installed
            )
        }

        val xrayDeferred = async(Dispatchers.IO) {
            val entry = byId["xray_libv2ray"]
            val bundled = entry?.isBundled == true
            val installed = if (bundled) {
                entry.versionLabel.takeIf { it.isNotBlank() } ?: "v26.12.11"
            } else {
                "не подключено"
            }
            val latest = fetchGithubLatestTag(XRAY_RELEASES_API)
            buildStatus(
                coreId = "xray_libv2ray",
                name = "Xray-core (libv2ray.aar)",
                sourceLabel = "GitHub Releases",
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = installed.takeIf { bundled }
            )
        }

        val singBoxDeferred = async(Dispatchers.IO) {
            val entry = byId["singbox_libbox"]
            val bundled = entry?.isBundled == true
            // Do NOT call Libbox.version() eagerly in the UI process (would load libgojni.so).
            val installed = if (bundled) "подключено (libbox)" else "не подключено"
            val latest = fetchGithubLatestTag(SINGBOX_LIBBOX_RELEASES_API)
                ?: fetchGithubLatestTag(SINGBOX_UPSTREAM_RELEASES_API)
            buildStatus(
                coreId = "singbox_libbox",
                name = "sing-box (libbox.aar)",
                sourceLabel = "GitHub Releases",
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                // Without eager Libbox.version(), we can't safely SemVer-compare an unversioned local libbox.aar
                comparableInstalledVersion = null
            )
        }

        listOf(awgDeferred.await(), xrayDeferred.await(), singBoxDeferred.await())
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
                val json = JSONObject(resp.body?.string().orEmpty())
                json.optString("tag_name").trim().takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    companion object {
        const val AMNEZIAWG_MAVEN_METADATA_URL =
            "https://repo1.maven.org/maven2/com/zaneschepke/amneziawg-android/maven-metadata.xml"
        const val XRAY_RELEASES_API =
            "https://api.github.com/repos/2dust/AndroidLibXrayLite/releases/latest"
        const val SINGBOX_LIBBOX_RELEASES_API =
            "https://api.github.com/repos/singbox-android/libbox/releases/latest"
        const val SINGBOX_UPSTREAM_RELEASES_API =
            "https://api.github.com/repos/SagerNet/sing-box/releases/latest"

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
