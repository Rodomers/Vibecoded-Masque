package com.example.updater

import com.example.BuildConfig

/**
 * Isolated configuration for GitHub-based app release checking.
 *
 * Where to configure your own repository when rebuilding in Android Studio:
 *   -> app/build.gradle.kts -> defaultConfig -> buildConfigField("String", "APP_UPDATE_GITHUB_REPO", "\"owner/repo\"")
 *
 * To completely disable or strip this feature (e.g. for Google Play distribution):
 *   1. Leave APP_UPDATE_GITHUB_REPO as "" in app/build.gradle.kts (or set ENABLE_GITHUB_APP_UPDATER = false), OR
 *   2. Delete the entire `com.example.updater` package.
 */
object AppUpdateConfig {
    const val ENABLE_GITHUB_APP_UPDATER: Boolean = true

    val githubRepo: String
        get() = BuildConfig.APP_UPDATE_GITHUB_REPO.trim()

    val currentAppVersion: String
        get() = BuildConfig.VERSION_NAME

    val isConfigured: Boolean
        get() = ENABLE_GITHUB_APP_UPDATER && githubRepo.isNotBlank()
}
