package com.example.updater

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class AppReleaseInfo(
    val repo: String,
    val currentVersion: String,
    val latestTag: String,
    val releaseName: String,
    val publishedAt: String,
    val htmlUrl: String,
    val changelog: String,
    val apkAssetName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long?,
    val isUpdateAvailable: Boolean
)

sealed interface AppUpdateState {
    data object Disabled : AppUpdateState
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class Loaded(val info: AppReleaseInfo) : AppUpdateState
    data class Error(val message: String) : AppUpdateState
}

/**
 * Read-only GitHub Releases checker for the Android app itself.
 *
 * Play-policy compliant: uses zero restricted permissions (no REQUEST_INSTALL_PACKAGES, no runtime DCL);
 * the user opens the GitHub APK download URL or release page via standard browser Intent.ACTION_VIEW.
 */
class GitHubAppUpdater(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    suspend fun checkLatestAppRelease(
        repoInput: String = AppUpdateConfig.githubRepo,
        currentVersion: String = AppUpdateConfig.currentAppVersion,
        supportedAbis: Array<String> = Build.SUPPORTED_ABIS ?: arrayOf("arm64-v8a")
    ): Result<AppReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedRepo = normalizeRepo(repoInput)
            val request = Request.Builder()
                .url("https://api.github.com/repos/$normalizedRepo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "MasqueVPN-Android/$currentVersion")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    throw IOException("В репозитории $normalizedRepo пока нет опубликованных GitHub Releases")
                }
                if (!response.isSuccessful) {
                    throw IOException("GitHub API вернул HTTP ${response.code}")
                }
                val json = JSONObject(response.body?.string().orEmpty())
                val tag = json.optString("tag_name").ifBlank { "latest" }
                val name = json.optString("name").ifBlank { tag }
                val publishedAt = json.optString("published_at").take(10)
                val htmlUrl = json.optString("html_url").ifBlank { "https://github.com/$normalizedRepo/releases" }
                val changelog = json.optString("body").trim().take(420).ifBlank {
                    "Доступна новая сборка приложения на GitHub."
                }

                val assets = json.optJSONArray("assets") ?: JSONArray()
                val bestApk = pickBestApkAsset(assets, supportedAbis)

                AppReleaseInfo(
                    repo = normalizedRepo,
                    currentVersion = currentVersion,
                    latestTag = tag,
                    releaseName = name,
                    publishedAt = publishedAt,
                    htmlUrl = htmlUrl,
                    changelog = changelog,
                    apkAssetName = bestApk?.first,
                    apkDownloadUrl = bestApk?.second,
                    apkSizeBytes = bestApk?.third,
                    isUpdateAvailable = SemVerComparator.isNewer(tag, currentVersion)
                )
            }
        }
    }

    private fun pickBestApkAsset(
        assets: JSONArray,
        supportedAbis: Array<String>
    ): Triple<String, String, Long>? {
        val apks = mutableListOf<Triple<String, String, Long>>()
        for (i in 0 until assets.length()) {
            val item = assets.optJSONObject(i) ?: continue
            val name = item.optString("name")
            val url = item.optString("browser_download_url")
            val size = item.optLong("size", 0L)
            if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                apks.add(Triple(name, url, size))
            }
        }
        if (apks.isEmpty()) return null

        // Prefer APK matching primary device ABI, then universal, then first available APK
        val primaryAbi = supportedAbis.firstOrNull()?.lowercase().orEmpty()
        if (primaryAbi.isNotBlank()) {
            apks.firstOrNull { it.first.lowercase().contains(primaryAbi) }?.let { return it }
        }
        apks.firstOrNull { it.first.lowercase().contains("universal") }?.let { return it }
        return apks.first()
    }

    fun normalizeRepo(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .removeSuffix(".git")
            .trim('/')
        val parts = cleaned.split("/")
        if (parts.size < 2 ||
            !parts[0].matches(Regex("^[A-Za-z0-9_.-]+$")) ||
            !parts[1].matches(Regex("^[A-Za-z0-9_.-]+$"))
        ) {
            throw IllegalArgumentException("Укажите GitHub-репозиторий в формате owner/repo")
        }
        return "${parts[0]}/${parts[1]}"
    }
}
