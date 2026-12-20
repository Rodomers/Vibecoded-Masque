package com.example.data.repository

import android.content.Context
import com.example.core.CoreBinaryVersionDetector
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
 * - AmneziaWG (`amnezia-vpn/amneziawg-go` for `0.x.y` Go core versions, or `amnezia-vpn/amneziawg-android` for `>= 1.x` AARs)
 * - Xray-core (`2dust/AndroidLibXrayLite` via GitHub Releases API — optional fallback)
 *
 * Detects installed versions automatically from runtime `:vpn` cache, Gradle build-time binary scan,
 * or pure-byte `.so`/APK scanning (never calling `dlopen()` in the UI process, and never requiring
 * version numbers in `.aar` filenames).
 *
 * Intentionally never prompts to download or dynamically update native `.aar` / `.so` binaries.
 */
class CoreUpdateChecker(
    private val appContext: Context? = null
) {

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
            val buildVer = entry?.versionLabel?.trim().orEmpty()
            val detectedVersion = if (bundled) {
                resolveVersion(CoreBinaryVersionDetector.CORE_SINGBOX, buildVer)
            } else {
                null
            }
            val aarName = entry?.aarFileName?.takeIf { it.isNotBlank() } ?: "libbox.aar"
            val skippedAar = entry?.skippedAarName?.takeIf { it.isNotBlank() }
            val installed = when {
                !bundled && skippedAar != null -> "пропущено ($skippedAar · конфликт go.Seq)"
                !bundled -> "не подключено"
                detectedVersion != null -> "$detectedVersion ($aarName)"
                else -> "подключено ($aarName · определится при запуске)"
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
                comparableInstalledVersion = detectedVersion.takeIf { bundled && SemVerComparator.parseNumericParts(it.orEmpty()) != null }
            )
        }

        val awgDeferred = async(Dispatchers.IO) {
            val entry = byId["amneziawg_go"]
            val bundled = entry?.isBundled == true
            val buildVer = entry?.versionLabel?.trim().orEmpty()
            val detectedVersion = if (bundled) {
                resolveVersion(CoreBinaryVersionDetector.CORE_AMNEZIA, buildVer)
            } else {
                null
            }
            val aarName = entry?.aarFileName?.takeIf { it.isNotBlank() } ?: "amneziawg.aar"
            val installed = when {
                !bundled -> "не подключено"
                detectedVersion != null -> "$detectedVersion ($aarName)"
                else -> "подключено ($aarName · определится при запуске)"
            }
            val parsedMajor = detectedVersion?.let { SemVerComparator.parseNumericParts(it)?.firstOrNull() }
            val compareAgainstGoRepo = parsedMajor != null && parsedMajor == 0
            val (latest, sourceLabel) = if (compareAgainstGoRepo) {
                val tag = fetchGithubLatestTag(AMNEZIAWG_GO_LATEST_API)
                    ?: fetchGithubLatestTag(AMNEZIAWG_GO_LIST_API)
                tag to "amnezia-vpn/amneziawg-go"
            } else {
                val tag = fetchGithubLatestTag(AMNEZIAWG_OFFICIAL_LATEST_API)
                    ?: fetchGithubLatestTag(AMNEZIAWG_OFFICIAL_LIST_API)
                    ?: fetchGithubLatestTag(AMNEZIAWG_GO_LATEST_API)
                    ?: fetchGithubLatestTag(AMNEZIAWG_GO_LIST_API)
                tag to "amnezia-vpn/amneziawg-android"
            }
            buildStatus(
                coreId = "amneziawg_go",
                name = "AmneziaWG (amneziawg-android)",
                sourceLabel = sourceLabel,
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = detectedVersion.takeIf { bundled && SemVerComparator.parseNumericParts(it.orEmpty()) != null }
            )
        }

        val xrayDeferred = async(Dispatchers.IO) {
            val entry = byId["xray_libv2ray"]
            val bundled = entry?.isBundled == true
            val buildVer = entry?.versionLabel?.trim().orEmpty()
            val detectedVersion = if (bundled) {
                resolveVersion(CoreBinaryVersionDetector.CORE_XRAY, buildVer)
            } else {
                null
            }
            val aarName = entry?.aarFileName?.takeIf { it.isNotBlank() } ?: "libv2ray.aar"
            val skippedAar = entry?.skippedAarName?.takeIf { it.isNotBlank() }
            val installed = when {
                !bundled && skippedAar != null -> "пропущено ($skippedAar · конфликт go.Seq)"
                !bundled -> "не подключено (опционально)"
                detectedVersion != null -> "$detectedVersion ($aarName)"
                else -> "подключено ($aarName · определится при запуске)"
            }
            val latest = fetchGithubLatestTag(XRAY_RELEASES_API)
            buildStatus(
                coreId = "xray_libv2ray",
                name = "Xray-core (резерв)",
                sourceLabel = "GitHub Releases",
                installedVersion = installed,
                latestVersion = latest,
                isBundled = bundled,
                comparableInstalledVersion = detectedVersion.takeIf { bundled && SemVerComparator.parseNumericParts(it.orEmpty()) != null }
            )
        }

        listOf(singBoxDeferred.await(), awgDeferred.await(), xrayDeferred.await())
    }

    private fun resolveVersion(coreId: String, buildConfigVersion: String): String? {
        val ctx = appContext
        if (ctx != null) {
            return CoreBinaryVersionDetector.detectVersion(
                context = ctx,
                coreId = coreId,
                buildConfigVersion = buildConfigVersion
            )
        }
        return buildConfigVersion.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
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
        const val AMNEZIAWG_GO_LATEST_API =
            "https://api.github.com/repos/amnezia-vpn/amneziawg-go/releases/latest"
        const val AMNEZIAWG_GO_LIST_API =
            "https://api.github.com/repos/amnezia-vpn/amneziawg-go/releases?per_page=1"
        const val AMNEZIAWG_OFFICIAL_LATEST_API =
            "https://api.github.com/repos/amnezia-vpn/amneziawg-android/releases/latest"
        const val AMNEZIAWG_OFFICIAL_LIST_API =
            "https://api.github.com/repos/amnezia-vpn/amneziawg-android/releases?per_page=1"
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
    }
}
