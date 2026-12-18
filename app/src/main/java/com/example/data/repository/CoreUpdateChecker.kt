package com.example.data.repository

import com.example.BuildConfig
import com.example.data.model.CoreReleaseInfo
import com.example.updater.SemVerComparator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Queries GitHub Releases metadata (read-only) for the configured MASQUE core repository
 * so users can track new upstream gomobile/core releases without unsafe dynamic code loading.
 */
class CoreUpdateChecker {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun fetchLatestRelease(repoInput: String): Result<CoreReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val normalizedRepo = normalizeGithubRepo(repoInput)
            val apiUrl = "https://api.github.com/repos/$normalizedRepo/releases/latest"

            val request = Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "MasqueVPN-Android/1.0")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    // Repository might have tags/commits without a published Release yet; check repo metadata
                    return@runCatching fetchFallbackRepoInfo(normalizedRepo)
                }
                if (!response.isSuccessful) {
                    throw IOException("GitHub API вернул HTTP ${response.code}")
                }
                val body = response.body?.string().orEmpty()
                val json = JSONObject(body)

                val assets = json.optJSONArray("assets") ?: JSONArray()
                var aarAsset: String? = null
                for (i in 0 until assets.length()) {
                    val assetName = assets.optJSONObject(i)?.optString("name").orEmpty()
                    if (assetName.endsWith(".aar", ignoreCase = true) || assetName.contains("android", ignoreCase = true)) {
                        aarAsset = assetName
                        break
                    }
                }

                val remoteTag = json.optString("tag_name").ifBlank { "latest" }
                val bundled = BuildConfig.BUNDLED_CORE_VERSION
                CoreReleaseInfo(
                    repo = normalizedRepo,
                    tagName = remoteTag,
                    releaseName = json.optString("name").ifBlank { remoteTag },
                    publishedAt = json.optString("published_at").take(10),
                    htmlUrl = json.optString("html_url").ifBlank { "https://github.com/$normalizedRepo/releases" },
                    changelogSummary = json.optString("body").trim().take(280).ifBlank {
                        "Обновление ядра MASQUE CONNECT-IP."
                    },
                    aarAssetName = aarAsset,
                    bundledVersion = bundled,
                    isOutdated = SemVerComparator.isNewer(remoteTag, bundled)
                )
            }
        }
    }

    private fun fetchFallbackRepoInfo(normalizedRepo: String): CoreReleaseInfo {
        val repoRequest = Request.Builder()
            .url("https://api.github.com/repos/$normalizedRepo")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "MasqueVPN-Android/1.0")
            .get()
            .build()

        client.newCall(repoRequest).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Репозиторий $normalizedRepo недоступен (HTTP ${resp.code})")
            }
            val json = JSONObject(resp.body?.string().orEmpty())
            val defaultBranch = json.optString("default_branch").ifBlank { "main" }
            val pushedAt = json.optString("pushed_at").take(10)
            val bundled = BuildConfig.BUNDLED_CORE_VERSION
            return CoreReleaseInfo(
                repo = normalizedRepo,
                tagName = "branch:$defaultBranch",
                releaseName = "Ветка $defaultBranch (без GitHub Release)",
                publishedAt = pushedAt,
                htmlUrl = json.optString("html_url").ifBlank { "https://github.com/$normalizedRepo" },
                changelogSummary = json.optString("description").ifBlank {
                    "Соберите masque.aar из исходного кода ветки $defaultBranch с помощью gomobile bind."
                },
                aarAssetName = null,
                bundledVersion = bundled,
                isOutdated = false
            )
        }
    }

    fun normalizeGithubRepo(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .removeSuffix(".git")
            .trim('/')
        val parts = cleaned.split("/")
        if (parts.size < 2 || !parts[0].matches(Regex("^[A-Za-z0-9_.-]+$")) || !parts[1].matches(Regex("^[A-Za-z0-9_.-]+$"))) {
            throw IllegalArgumentException("Укажите репозиторий в формате owner/repo (например, Next1971/masque-vpn)")
        }
        return "${parts[0]}/${parts[1]}"
    }
}
