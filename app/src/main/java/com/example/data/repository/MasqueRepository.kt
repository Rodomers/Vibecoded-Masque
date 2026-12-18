package com.example.data.repository

import com.example.data.local.MasqueDatabase
import com.example.data.local.MasquePreferences
import com.example.data.local.MasqueProfileEntity
import com.example.data.local.SplitTunnelAppEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.CoreReleaseInfo
import com.example.data.model.CoreSettings
import com.example.data.model.SplitTunnelMode
import com.example.data.model.ThemeMode
import com.example.data.subscription.MasqueConfigParser
import com.example.data.subscription.SubscriptionFetcher
import com.example.data.subscription.SubscriptionScheduler
import kotlinx.coroutines.flow.Flow
import java.net.URI

class MasqueRepository(
    private val database: MasqueDatabase,
    private val preferences: MasquePreferences,
    private val subscriptionFetcher: SubscriptionFetcher,
    private val subscriptionScheduler: SubscriptionScheduler,
    private val coreUpdateChecker: CoreUpdateChecker
) {
    private val subscriptionDao = database.subscriptionDao()
    private val profileDao = database.masqueProfileDao()
    private val splitDao = database.splitTunnelAppDao()

    val subscriptions: Flow<List<SubscriptionEntity>> = subscriptionDao.observeAll()
    val profiles: Flow<List<MasqueProfileEntity>> = profileDao.observeAll()
    val splitApps: Flow<List<SplitTunnelAppEntity>> = splitDao.observeAll()
    val activeProfileId: Flow<Long?> = preferences.activeProfileId
    val splitTunnelMode: Flow<SplitTunnelMode> = preferences.splitTunnelMode
    val coreSettings: Flow<CoreSettings> = preferences.coreSettings
    val themeMode: Flow<ThemeMode> = preferences.themeMode

    suspend fun getProfileById(id: Long): MasqueProfileEntity? = profileDao.getById(id)

    suspend fun getActiveProfileNow(): MasqueProfileEntity? {
        val activeId = preferences.getActiveProfileIdNow()
        return if (activeId != null) {
            profileDao.getById(activeId) ?: profileDao.getFirst()
        } else {
            profileDao.getFirst()
        }
    }

    suspend fun selectProfile(profileId: Long) {
        preferences.setActiveProfileId(profileId)
    }

    suspend fun addSubscriptionAndSync(
        rawUrl: String,
        customName: String?,
        fallbackIntervalMinutes: Int
    ): Result<SubscriptionEntity> {
        val trimmedUrl = rawUrl.trim()
        val validation = runCatching { subscriptionFetcher.validateSubscriptionUrl(trimmedUrl) }
        if (validation.isFailure) {
            return Result.failure(validation.exceptionOrNull()!!)
        }

        val inferredName = customName?.trim()?.ifBlank { null }
            ?: runCatching { URI(trimmedUrl).host }.getOrNull()
            ?: "Подписка MASQUE"

        val urlInterval = MasqueConfigParser.parseIntervalFromUrl(trimmedUrl)
        val initialEntity = SubscriptionEntity(
            name = inferredName,
            url = trimmedUrl,
            autoUpdateEnabled = true,
            serverIntervalMinutes = urlInterval,
            intervalSource = if (urlInterval != null) "url_param" else "manual_fallback",
            fallbackIntervalMinutes = fallbackIntervalMinutes.coerceIn(15, 7 * 24 * 60),
            lastSyncStatus = "Синхронизация…"
        )

        val insertedId = subscriptionDao.insert(initialEntity)
        val syncResult = syncSubscription(insertedId)
        val latest = subscriptionDao.getById(insertedId) ?: initialEntity.copy(id = insertedId)
        return if (syncResult.isSuccess) {
            Result.success(latest)
        } else {
            // Keep subscription stored so user can inspect the error & retry, but return failure with message
            Result.failure(syncResult.exceptionOrNull() ?: IllegalStateException("Ошибка синхронизации"))
        }
    }

    suspend fun syncSubscription(subscriptionId: Long): Result<Int> {
        val existing = subscriptionDao.getById(subscriptionId)
            ?: return Result.failure(IllegalArgumentException("Подписка не найдена"))

        val activeBefore = preferences.getActiveProfileIdNow()?.let { profileDao.getById(it) }
        val fetchResult = subscriptionFetcher.fetchSubscription(existing.url, subscriptionId)

        return fetchResult.fold(
            onSuccess = { parsed ->
                val now = System.currentTimeMillis()
                val updatedSub = existing.copy(
                    name = parsed.title?.takeIf { existing.name.isBlank() || existing.name == runCatching { URI(existing.url).host }.getOrNull() }
                        ?: existing.name,
                    serverIntervalMinutes = parsed.intervalMinutes ?: existing.serverIntervalMinutes,
                    intervalSource = if (parsed.intervalMinutes != null) parsed.intervalSource.code else existing.intervalSource,
                    lastUpdatedMs = now,
                    lastSyncStatus = "Синхронизировано (${parsed.profiles.size} узл.)",
                    lastSyncError = null,
                    uploadBytes = parsed.userInfo?.uploadBytes,
                    downloadBytes = parsed.userInfo?.downloadBytes,
                    totalBytes = parsed.userInfo?.totalBytes,
                    expireEpochSeconds = parsed.userInfo?.expireEpochSeconds,
                    supportUrl = parsed.supportUrl,
                    webPageUrl = parsed.webPageUrl,
                    nodeCount = parsed.profiles.size
                )
                val nextSyncAt = if (updatedSub.autoUpdateEnabled) {
                    now + updatedSub.effectiveIntervalMinutes() * 60_000L
                } else 0L

                val finalSub = updatedSub.copy(nextScheduledUpdateMs = nextSyncAt)
                subscriptionDao.update(finalSub)

                val insertedIds = profileDao.replaceForSubscription(subscriptionId, parsed.profiles)

                // Preserve active profile by stableKey if it belonged to this subscription, or select first if none active
                val updatedProfiles = profileDao.getBySubscription(subscriptionId)
                if (activeBefore != null && activeBefore.subscriptionId == subscriptionId) {
                    val matched = updatedProfiles.firstOrNull { it.stableKey == activeBefore.stableKey }
                        ?: updatedProfiles.firstOrNull()
                    if (matched != null) {
                        preferences.setActiveProfileId(matched.id)
                    }
                } else if (preferences.getActiveProfileIdNow() == null && insertedIds.isNotEmpty()) {
                    preferences.setActiveProfileId(insertedIds.first())
                }

                subscriptionScheduler.scheduleOrCancel(finalSub)
                Result.success(parsed.profiles.size)
            },
            onFailure = { error ->
                val failed = existing.copy(
                    lastSyncStatus = "Ошибка обновления",
                    lastSyncError = error.message ?: "Не удалось получить подписку"
                )
                subscriptionDao.update(failed)
                subscriptionScheduler.scheduleOrCancel(failed)
                Result.failure(error)
            }
        )
    }

    suspend fun syncAllSubscriptions(): Pair<Int, Int> {
        val all = subscriptionDao.getAll()
        var succeeded = 0
        var failed = 0
        for (sub in all) {
            if (syncSubscription(sub.id).isSuccess) succeeded++ else failed++
        }
        return succeeded to failed
    }

    suspend fun updateSubscriptionSettings(
        subscription: SubscriptionEntity,
        autoUpdateEnabled: Boolean,
        overrideServerInterval: Boolean,
        fallbackIntervalMinutes: Int
    ) {
        val updated = subscription.copy(
            autoUpdateEnabled = autoUpdateEnabled,
            overrideServerInterval = overrideServerInterval,
            fallbackIntervalMinutes = fallbackIntervalMinutes.coerceIn(15, 7 * 24 * 60)
        )
        val nextSyncAt = if (updated.autoUpdateEnabled) {
            System.currentTimeMillis() + updated.effectiveIntervalMinutes() * 60_000L
        } else 0L
        val withSchedule = updated.copy(nextScheduledUpdateMs = nextSyncAt)
        subscriptionDao.update(withSchedule)
        subscriptionScheduler.scheduleOrCancel(withSchedule)
    }

    suspend fun deleteSubscription(subscriptionId: Long) {
        subscriptionScheduler.cancel(subscriptionId)
        val active = preferences.getActiveProfileIdNow()?.let { profileDao.getById(it) }
        subscriptionDao.deleteById(subscriptionId)
        if (active?.subscriptionId == subscriptionId) {
            preferences.setActiveProfileId(profileDao.getFirst()?.id)
        }
    }

    suspend fun importManualConfig(rawConfig: String): Result<List<MasqueProfileEntity>> {
        val parsed = MasqueConfigParser.parseProfiles(
            rawInput = rawConfig,
            subscriptionId = null,
            fallbackNamePrefix = "VPN"
        )
        if (parsed.isEmpty()) {
            return Result.failure(
                IllegalArgumentException(
                    "Не удалось распознать конфиг. Поддерживаются masque://, vless://, vmess://, trojan://, ss://, hy2://, tuic://, wireguard://, AmneziaWG INI, JSON и YAML."
                )
            )
        }
        val ids = profileDao.insertAll(parsed)
        if (preferences.getActiveProfileIdNow() == null && ids.isNotEmpty()) {
            preferences.setActiveProfileId(ids.first())
        }
        return Result.success(parsed)
    }

    suspend fun deleteProfile(profileId: Long) {
        val activeId = preferences.getActiveProfileIdNow()
        profileDao.deleteById(profileId)
        if (activeId == profileId) {
            preferences.setActiveProfileId(profileDao.getFirst()?.id)
        }
    }

    suspend fun updateProfilePing(profileId: Long, pingMs: Long?) {
        profileDao.updatePing(profileId, pingMs)
    }

    suspend fun setSplitTunnelMode(mode: SplitTunnelMode) {
        preferences.setSplitTunnelMode(mode)
    }

    suspend fun getSplitTunnelModeNow(): SplitTunnelMode = preferences.getSplitTunnelModeNow()

    suspend fun getSelectedSplitPackagesNow(): List<String> = splitDao.getSelectedPackages()

    suspend fun toggleSplitApp(packageName: String, appLabel: String, selected: Boolean) {
        val trimmed = packageName.trim()
        if (trimmed.isBlank()) return
        if (selected) {
            splitDao.upsert(SplitTunnelAppEntity(packageName = trimmed, appLabel = appLabel.ifBlank { trimmed }))
        } else {
            splitDao.remove(trimmed)
        }
    }

    suspend fun clearSplitApps() {
        splitDao.clearAll()
    }

    suspend fun importSplitApps(
        apps: List<SplitTunnelAppEntity>,
        replaceExisting: Boolean,
        newMode: SplitTunnelMode? = null
    ) {
        if (replaceExisting) {
            splitDao.replaceAll(apps)
        } else if (apps.isNotEmpty()) {
            splitDao.upsertAll(apps)
        }
        if (newMode != null) {
            preferences.setSplitTunnelMode(newMode)
        }
    }

    suspend fun updateCoreSettings(transform: (CoreSettings) -> CoreSettings) {
        preferences.updateCoreSettings(transform)
    }

    suspend fun getCoreSettingsNow(): CoreSettings = preferences.getCoreSettingsNow()

    suspend fun setShouldRestoreVpn(shouldRestore: Boolean) {
        preferences.setShouldRestoreVpn(shouldRestore)
    }

    suspend fun getShouldRestoreVpnNow(): Boolean = preferences.getShouldRestoreVpnNow()

    suspend fun setThemeMode(mode: ThemeMode) {
        preferences.setThemeMode(mode)
    }

    suspend fun checkUpstreamCoreRelease(repoOverride: String? = null): Result<CoreReleaseInfo> {
        val repo = repoOverride ?: preferences.getCoreSettingsNow().upstreamCoreRepo
        return coreUpdateChecker.fetchLatestRelease(repo)
    }
}
