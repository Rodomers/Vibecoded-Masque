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
 * Read-only upstream version checker for active/bundled VPN cores in `:cores`:
 * - Built-in MASQUE (`masque_builtin_h2`, bundled with app — checked against app GitHub Releases)
 * - sing-box-lx (`Leadaxe/sing-box-lx` via GitHub Releases API, with pre-release fallback)
 * - AmneziaWG (`amnezia-vpn/amneziawg-go` for `0.x.y` Go core versions, or `amnezia-vpn/amneziawg-android` for `>= 1.x` AARs)
 * - Xray-core (`2dust/AndroidLibXrayLite` via GitHub Releases API — shown only when bundled)
 *
 * Unused / unbundled cores are omitted so the UI stays focused on active cores.
 * Intentionally never prompts to download or dynamically update native `.aar` / `.so` binaries.
 */
class CoreUpdateChecker(
    private val appContext: Context? = null
) {

    private val client: OkHttpClient
        get() = sharedClient

    suspend fun checkAllCoreVersions(
        supportedCores: List<SupportedCoreEntry>
    ): List<CoreVersionStatus> = coroutineScope {
        val byId = supportedCores.associateBy { it.id }

        val singBoxEntry = byId["singbox_libbox"]
        val awgEntry = byId["amneziawg_go"]
        val xrayEntry = byId["xray_libv2ray"]
        val masqueEntry = byId["masque_builtin_h2"]

        val jobs = mutableListOf<kotlinx.coroutines.Deferred<CoreVersionStatus>>()

        if (singBoxEntry?.isBundled == true) {
            jobs += async(Dispatchers.IO) {
                val buildVer = singBoxEntry.versionLabel.trim()
                val detectedVersion = resolveVersion(CoreBinaryVersionDetector.CORE_SINGBOX, buildVer)
                val aarName = singBoxEntry.aarFileName?.takeIf { it.isNotBlank() } ?: "libbox.aar"
                val installed = if (detectedVersion != null) {
                    "$detectedVersion ($aarName)"
                } else {
                    "подключено ($aarName · определится при запуске)"
                }
                val isLxFlavor = CoreBinaryVersionDetector.isSingBoxLxVersion(detectedVersion, aarName)
                val includePrereleases = detectedVersion != null && SemVerComparator.isPrerelease(detectedVersion)
                val (latest, coreName, sourceLabel) = if (isLxFlavor) {
                    val tag = fetchGithubBestTag(SINGBOX_LX_RELEASES_LIST_API, includePrereleases)
                        ?: fetchGithubLatestTag(SINGBOX_LX_LATEST_RELEASE_API)
                    Triple(tag, "sing-box-lx", "Leadaxe/sing-box-lx")
                } else {
                    val tag = fetchGithubBestTag(SINGBOX_OFFICIAL_RELEASES_LIST_API, includePrereleases)
                        ?: fetchGithubLatestTag(SINGBOX_OFFICIAL_LATEST_RELEASE_API)
                    Triple(tag, "sing-box", "SagerNet/sing-box")
                }
                buildStatus(
                    coreId = "singbox_libbox",
                    name = coreName,
                    sourceLabel = sourceLabel,
                    installedVersion = installed,
                    latestVersion = latest,
                    isBundled = true,
                    comparableInstalledVersion = detectedVersion.takeIf { SemVerComparator.parseNumericParts(it.orEmpty()) != null }
                )
            }
        }

        if (awgEntry?.isBundled == true) {
            jobs += async(Dispatchers.IO) {
                val buildVer = awgEntry.versionLabel.trim()
                val detectedVersion = resolveVersion(CoreBinaryVersionDetector.CORE_AMNEZIA, buildVer)
                val aarName = awgEntry.aarFileName?.takeIf { it.isNotBlank() } ?: "amneziawg.aar"
                val installed = if (detectedVersion != null) {
                    "$detectedVersion ($aarName)"
                } else {
                    "подключено ($aarName · определится при запуске)"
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
                    isBundled = true,
                    comparableInstalledVersion = detectedVersion.takeIf { SemVerComparator.parseNumericParts(it.orEmpty()) != null }
                )
            }
        }

        if (xrayEntry?.isBundled == true) {
            jobs += async(Dispatchers.IO) {
                val buildVer = xrayEntry.versionLabel.trim()
                val detectedVersion = resolveVersion(CoreBinaryVersionDetector.CORE_XRAY, buildVer)
                val aarName = xrayEntry.aarFileName?.takeIf { it.isNotBlank() } ?: "libv2ray.aar"
                val installed = if (detectedVersion != null) {
                    "$detectedVersion ($aarName)"
                } else {
                    "подключено ($aarName · определится при запуске)"
                }
                val latest = fetchGithubLatestTag(XRAY_RELEASES_API)
                buildStatus(
                    coreId = "xray_libv2ray",
                    name = "Xray-core",
                    sourceLabel = "2dust/AndroidLibXrayLite",
                    installedVersion = installed,
                    latestVersion = latest,
                    isBundled = true,
                    comparableInstalledVersion = detectedVersion.takeIf { SemVerComparator.parseNumericParts(it.orEmpty()) != null }
                )
            }
        }

        if (masqueEntry == null || masqueEntry.isBundled) {
            jobs += async(Dispatchers.IO) {
                checkMasqueBuiltInCore(masqueEntry)
            }
        }

        jobs.map { it.await() }
    }

    private suspend fun checkMasqueBuiltInCore(entry: SupportedCoreEntry?): CoreVersionStatus {
        val coreVer = entry?.versionLabel?.trim()?.takeIf { it.isNotBlank() } ?: "2.1.0-h2"
        val appVer = com.example.updater.AppUpdateConfig.currentAppVersion.trim()
        val repoNormalized = normalizeGithubRepoOrNull(com.example.updater.AppUpdateConfig.githubRepo)

        if (com.example.updater.AppUpdateConfig.isConfigured && repoNormalized != null) {
            val latestTag = fetchGithubLatestTag("https://api.github.com/repos/$repoNormalized/releases/latest")
                ?: fetchGithubLatestTag("https://api.github.com/repos/$repoNormalized/releases?per_page=1")
            val comparableAppVer = appVer.takeIf { SemVerComparator.parseNumericParts(it) != null }
            return buildStatus(
                coreId = "masque_builtin_h2",
                name = "MASQUE (RFC 9484 · HTTP/2)",
                sourceLabel = "Встроенное ядро",
                installedVersion = "$coreVer (app v$appVer)",
                latestVersion = latestTag,
                isBundled = true,
                comparableInstalledVersion = comparableAppVer
            )
        }

        return CoreVersionStatus(
            coreId = "masque_builtin_h2",
            name = "MASQUE (RFC 9484 · HTTP/2)",
            sourceLabel = "Встроенное ядро",
            installedVersion = "$coreVer (app v$appVer)",
            latestVersion = "v$appVer",
            isBundled = true,
            freshness = CoreFreshness.UP_TO_DATE
        )
    }

    private fun normalizeGithubRepoOrNull(raw: String): String? {
        val cleaned = raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .removeSuffix(".git")
            .trim('/')
        val parts = cleaned.split("/")
        if (parts.size < 2) return null
        val owner = parts[0]
        val repo = parts[1]
        if (!owner.matches(Regex("^[A-Za-z0-9_.-]+$")) || !repo.matches(Regex("^[A-Za-z0-9_.-]+$"))) {
            return null
        }
        return "$owner/$repo"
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

    private suspend fun fetchGithubBestTag(
        url: String,
        includePrereleases: Boolean
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "VbPN-Android/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseBestTagFromReleasesJson(resp.body?.string().orEmpty(), includePrereleases)
            }
        }.getOrNull()
    }

    companion object {
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .build()
        }

        const val SINGBOX_OFFICIAL_LATEST_RELEASE_API =
            "https://api.github.com/repos/SagerNet/sing-box/releases/latest"
        const val SINGBOX_OFFICIAL_RELEASES_LIST_API =
            "https://api.github.com/repos/SagerNet/sing-box/releases?per_page=15"
        const val SINGBOX_LX_LATEST_RELEASE_API =
            "https://api.github.com/repos/Leadaxe/sing-box-lx/releases/latest"
        const val SINGBOX_LX_RELEASES_LIST_API =
            "https://api.github.com/repos/Leadaxe/sing-box-lx/releases?per_page=15"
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
         * or a `/releases?per_page=N` JSON array.
         */
        fun parseLatestTagFromReleasesJson(body: String): String? =
            parseBestTagFromReleasesJson(body, includePrereleases = true)

        /**
         * Selects the highest SemVer `tag_name` from a GitHub releases response,
         * skipping drafts and (unless [includePrereleases] is true) pre-releases so
         * backport hotfixes published later never shadow a newer version.
         */
        fun parseBestTagFromReleasesJson(
            body: String,
            includePrereleases: Boolean
        ): String? {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return null
            return runCatching {
                when {
                    trimmed.startsWith("{") -> {
                        val obj = JSONObject(trimmed)
                        if (obj.optBoolean("draft", false)) null
                        else obj.optString("tag_name").trim().takeIf { it.isNotBlank() }
                    }
                    trimmed.startsWith("[") -> {
                        val arr = JSONArray(trimmed)
                        val candidates = mutableListOf<Pair<String, Boolean>>()
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            if (obj.optBoolean("draft", false)) continue
                            val tag = obj.optString("tag_name").trim()
                            if (tag.isBlank()) continue
                            val isPre = obj.optBoolean("prerelease", false) || SemVerComparator.isPrerelease(tag)
                            candidates += tag to isPre
                        }
                        val filtered = if (includePrereleases) {
                            candidates
                        } else {
                            candidates.filter { !it.second }.ifEmpty { candidates }
                        }
                        var best: String? = null
                        for ((tag, _) in filtered) {
                            val currentBest = best
                            if (currentBest == null || SemVerComparator.isNewer(tag, currentBest)) {
                                best = tag
                            }
                        }
                        best
                    }
                    else -> null
                }
            }.getOrNull()
        }
    }
}
