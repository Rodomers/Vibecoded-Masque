package com.example.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MasqueVpnApp
import com.example.core.CoreBinaryVersionDetector
import com.example.data.local.MasqueProfileEntity
import com.example.data.local.SplitTunnelAppEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.CongestionControl
import com.example.data.model.CoreEngineInfo
import com.example.data.model.CoreSettings
import com.example.data.model.CoreVersionStatus
import com.example.data.model.InstalledAppInfo
import com.example.data.model.LogLevel
import com.example.data.model.MasqueEngineMode
import com.example.data.model.SingBoxLogLevel
import com.example.data.model.SingBoxTunStack
import com.example.data.model.SplitTunnelMode
import com.example.data.model.SupportedCoreEntry
import com.example.data.model.ThemeMode
import com.example.data.model.TransportMode
import com.example.data.model.TunnelLogEntry
import com.example.data.model.TunnelTrafficStats
import com.example.data.model.VpnConnectionState
import com.example.data.subscription.MasqueConfigParser
import com.example.updater.AppUpdateConfig
import com.example.updater.AppUpdateState
import com.example.updater.GitHubAppUpdater
import com.example.util.AppLanguage
import com.example.util.AppLocaleManager
import com.example.util.CrashReportStore
import com.example.vpn.VpnConnectionLauncher
import com.example.vpn.VpnRuntimeState
import com.example.widget.VpnWidgetUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface CoreVersionsState {
    data object Idle : CoreVersionsState
    data object Loading : CoreVersionsState
    data class Loaded(val statuses: List<CoreVersionStatus>) : CoreVersionsState
}

data class MasqueUiState(
    val connectionState: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val lastError: String? = null,
    val trafficStats: TunnelTrafficStats = TunnelTrafficStats(),
    val logs: List<TunnelLogEntry> = emptyList(),
    val subscriptions: List<SubscriptionEntity> = emptyList(),
    val profiles: List<MasqueProfileEntity> = emptyList(),
    val activeProfile: MasqueProfileEntity? = null,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.ALL,
    val selectedSplitApps: List<SplitTunnelAppEntity> = emptyList(),
    val coreSettings: CoreSettings = CoreSettings(),
    val coreEngineInfo: CoreEngineInfo = CoreEngineInfo(
        engineName = "Built-in MASQUE RFC 9484 Engine",
        version = "1.0.0-kt",
        protocolSpec = "RFC 9484 CONNECT-IP",
        isExternalGomobileAar = false,
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
        capabilities = emptyList()
    ),
    val supportedCores: List<SupportedCoreEntry> = emptyList(),
    val isSyncingSubscriptionIds: Set<Long> = emptySet(),
    val isAddingSubscription: Boolean = false,
    val pingingProfileIds: Set<Long> = emptySet(),
    val splitDirtyWhileConnected: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val lastCrashReport: String? = null
)

class MasqueViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as MasqueVpnApp
    private val repository = app.repository
    private val coreEngine = app.coreEngine

    private val syncingIds = MutableStateFlow<Set<Long>>(emptySet())
    private val addingSubscription = MutableStateFlow(false)
    private val pingingIds = MutableStateFlow<Set<Long>>(emptySet())
    private val splitDirty = MutableStateFlow(false)
    private val _appLanguage = MutableStateFlow(AppLocaleManager.getSavedLanguage(application))
    private val _lastCrashReport = MutableStateFlow(CrashReportStore.readCrashReport(application))
    private val _detectedCoreVersions = MutableStateFlow<Map<String, String>>(emptyMap())

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _isLoadingApps = MutableStateFlow(false)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps.asStateFlow()

    @Volatile
    private var lastSubscriptionsTabCheckElapsedMs: Long = 0L

    private val _coreVersionsState = MutableStateFlow<CoreVersionsState>(CoreVersionsState.Idle)
    val coreVersionsState: StateFlow<CoreVersionsState> = _coreVersionsState.asStateFlow()

    private val appUpdater = GitHubAppUpdater()
    private val _appUpdateState = MutableStateFlow<AppUpdateState>(
        if (AppUpdateConfig.isConfigured) AppUpdateState.Idle else AppUpdateState.Disabled
    )
    val appUpdateState: StateFlow<AppUpdateState> = _appUpdateState.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val vpnStateFlow = combine(
        VpnRuntimeState.connectionState,
        VpnRuntimeState.lastError,
        VpnRuntimeState.trafficStats,
        VpnRuntimeState.logs
    ) { state, err, stats, logs ->
        VpnBundle(state, err, stats, logs)
    }

    private val dataStateFlow = combine(
        repository.subscriptions,
        repository.profiles,
        repository.activeProfileId,
        repository.splitTunnelMode,
        repository.splitApps
    ) { subs, profiles, activeId, splitMode, splitApps ->
        DataBundle(subs, profiles, activeId, splitMode, splitApps)
    }

    private val uiFlagsFlow = combine(
        syncingIds,
        addingSubscription,
        pingingIds,
        splitDirty,
        repository.coreSettings
    ) { syncing, adding, pinging, dirty, settings ->
        FlagsBundle(syncing, adding, pinging, dirty, settings)
    }

    private val prefsFlow = combine(
        repository.themeMode,
        _appLanguage,
        _lastCrashReport,
        _detectedCoreVersions
    ) { themeMode, appLang, crashReport, detectedVersions ->
        PrefsBundle(themeMode, appLang, crashReport, detectedVersions)
    }

    val uiState: StateFlow<MasqueUiState> = combine(
        vpnStateFlow,
        dataStateFlow,
        uiFlagsFlow,
        prefsFlow
    ) { vpn, data, flags, prefs ->
        val activeProfile = data.profiles.firstOrNull { it.id == data.activeProfileId }
            ?: data.profiles.firstOrNull()
        val patchedCores = applyDetectedCoreVersions(coreEngine.supportedCores, prefs.detectedCoreVersions)
        val patchedEngineInfo = buildPatchedEngineInfo(coreEngine.engineInfo, patchedCores)
        MasqueUiState(
            connectionState = vpn.state,
            lastError = vpn.error,
            trafficStats = vpn.stats,
            logs = vpn.logs,
            subscriptions = data.subscriptions,
            profiles = data.profiles,
            activeProfile = activeProfile,
            splitTunnelMode = data.splitMode,
            selectedSplitApps = data.splitApps,
            coreSettings = flags.settings,
            coreEngineInfo = patchedEngineInfo,
            supportedCores = patchedCores,
            isSyncingSubscriptionIds = flags.syncingIds,
            isAddingSubscription = flags.adding,
            pingingProfileIds = flags.pingingIds,
            splitDirtyWhileConnected = flags.splitDirty && vpn.state == VpnConnectionState.CONNECTED,
            themeMode = prefs.themeMode,
            appLanguage = prefs.appLanguage,
            lastCrashReport = prefs.lastCrashReport
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MasqueUiState(
            coreEngineInfo = coreEngine.engineInfo,
            supportedCores = coreEngine.supportedCores,
            appLanguage = _appLanguage.value,
            lastCrashReport = _lastCrashReport.value
        )
    )

    init {
        refreshLocalCoreVersions()
        checkCoreVersions()
        if (AppUpdateConfig.isConfigured) {
            checkAppUpdates()
        }
        viewModelScope.launch {
            VpnRuntimeState.connectionState.collect { state ->
                if (state == VpnConnectionState.CONNECTED) {
                    refreshLocalCoreVersions()
                }
            }
        }
    }

    fun startVpnConnection() {
        val active = uiState.value.activeProfile
        if (active == null) {
            emitMessage("Сначала добавьте подписку или профиль VPN")
            return
        }
        splitDirty.value = false
        VpnConnectionLauncher.startConnect(app, active.id)
    }

    fun stopVpnConnection() {
        splitDirty.value = false
        VpnConnectionLauncher.stopDisconnect(app)
    }

    fun forceResetVpnState() {
        splitDirty.value = false
        VpnConnectionLauncher.forceReset(app)
    }

    fun reconcileServiceState() {
        VpnRuntimeState.reconcileIfServiceDead()
        if (VpnRuntimeState.connectionState.value == VpnConnectionState.CONNECTED) {
            com.example.vpn.MasqueVpnService.requestHealthCheckIfAlive(app)
        }
        val latestCrash = CrashReportStore.readCrashReport(app)
        if (latestCrash != _lastCrashReport.value) {
            _lastCrashReport.value = latestCrash
        }
        refreshLocalCoreVersions()
    }

    fun dismissCrashReport() {
        CrashReportStore.clearCrashReport(app)
        _lastCrashReport.value = null
    }

    fun setAppLanguage(language: AppLanguage) {
        _appLanguage.value = language
        AppLocaleManager.applyLanguage(app, language)
        VpnWidgetUpdater.updateAll(app)
    }

    fun reconnectVpn() {
        val active = uiState.value.activeProfile ?: return
        splitDirty.value = false
        VpnRuntimeState.appendLog(LogLevel.INFO, "Переподключение туннеля с обновлёнными правилами…")
        VpnConnectionLauncher.startConnect(app, active.id)
    }

    fun selectProfile(profile: MasqueProfileEntity) {
        viewModelScope.launch {
            repository.selectProfile(profile.id)
            if (uiState.value.connectionState == VpnConnectionState.CONNECTED) {
                VpnConnectionLauncher.startConnect(app, profile.id)
                emitMessage("Переключение на ${profile.name}…")
            }
        }
    }

    fun addSubscription(url: String, customName: String, fallbackIntervalMinutes: Int) {
        if (addingSubscription.value) return
        viewModelScope.launch {
            addingSubscription.value = true
            val result = repository.addSubscriptionAndSync(url, customName, fallbackIntervalMinutes)
            addingSubscription.value = false
            result.fold(
                onSuccess = { sub ->
                    val mins = sub.effectiveIntervalMinutes()
                    emitMessage("Подписка «${sub.name}» добавлена · узлов: ${sub.nodeCount} · автообновление: ${formatInterval(mins)}")
                },
                onFailure = { err ->
                    emitMessage(err.message ?: "Не удалось загрузить подписку")
                }
            )
        }
    }

    fun syncSubscription(subscriptionId: Long) {
        viewModelScope.launch {
            syncingIds.value = syncingIds.value + subscriptionId
            val result = repository.syncSubscription(subscriptionId)
            syncingIds.value = syncingIds.value - subscriptionId
            lastSubscriptionsTabCheckElapsedMs = SystemClock.elapsedRealtime()
            result.fold(
                onSuccess = { count -> emitMessage("Подписка обновлена · получено узлов: $count") },
                onFailure = { err -> emitMessage(err.message ?: "Ошибка обновления подписки") }
            )
        }
    }

    fun syncAllSubscriptions() {
        syncAllSubscriptionsInternal(silent = false)
    }

    /**
     * Background subscription refresh triggered when entering the Subscriptions/Keys tab.
     * Skips if already checked within the last 60 seconds or if a sync is already running.
     */
    fun onSubscriptionsTabEntered() {
        val now = SystemClock.elapsedRealtime()
        if (lastSubscriptionsTabCheckElapsedMs != 0L &&
            now - lastSubscriptionsTabCheckElapsedMs < SUBSCRIPTION_TAB_REFRESH_COOLDOWN_MS
        ) {
            return
        }
        if (syncingIds.value.isNotEmpty()) return
        val allSubs = uiState.value.subscriptions
        if (allSubs.isEmpty()) return
        lastSubscriptionsTabCheckElapsedMs = now
        syncAllSubscriptionsInternal(silent = true)
    }

    private fun syncAllSubscriptionsInternal(silent: Boolean) {
        viewModelScope.launch {
            val allSubs = uiState.value.subscriptions
            if (allSubs.isEmpty()) {
                if (!silent) emitMessage("Нет подписок для обновления")
                return@launch
            }
            if (syncingIds.value.isNotEmpty() && silent) return@launch
            val ids = allSubs.map { it.id }.toSet()
            lastSubscriptionsTabCheckElapsedMs = SystemClock.elapsedRealtime()
            syncingIds.value = syncingIds.value + ids
            val (ok, fail) = repository.syncAllSubscriptions()
            syncingIds.value = syncingIds.value - ids
            if (!silent) {
                val summary = if (fail == 0) {
                    "Обновлено подписок: $ok"
                } else {
                    "Обновлено: $ok · ошибок: $fail"
                }
                emitMessage(summary)
            }
        }
    }

    fun updateSubscriptionSettings(
        subscription: SubscriptionEntity,
        autoUpdateEnabled: Boolean,
        overrideServerInterval: Boolean,
        fallbackIntervalMinutes: Int
    ) {
        viewModelScope.launch {
            repository.updateSubscriptionSettings(
                subscription = subscription,
                autoUpdateEnabled = autoUpdateEnabled,
                overrideServerInterval = overrideServerInterval,
                fallbackIntervalMinutes = fallbackIntervalMinutes
            )
            emitMessage("Настройки расписания подписки сохранены")
        }
    }

    fun deleteSubscription(subscriptionId: Long) {
        viewModelScope.launch {
            repository.deleteSubscription(subscriptionId)
            emitMessage("Подписка удалена")
        }
    }

    fun importManualConfig(rawConfig: String) {
        viewModelScope.launch {
            val result = repository.importManualConfig(rawConfig)
            result.fold(
                onSuccess = { imported ->
                    val protos = imported.map { it.vpnProtocol.shortBadge }.distinct().joinToString(", ")
                    emitMessage("Импортировано профилей: ${imported.size} ($protos)")
                },
                onFailure = { err ->
                    emitMessage(err.message ?: "Ошибка импорта профиля")
                }
            )
        }
    }

    fun deleteProfile(profileId: Long) {
        viewModelScope.launch {
            repository.deleteProfile(profileId)
            emitMessage("Профиль удалён")
        }
    }

    fun probeProfileLatency(profile: MasqueProfileEntity) {
        viewModelScope.launch {
            pingingIds.value = pingingIds.value + profile.id
            val latency = coreEngine.probeLatency(profile.toCoreProfile())
            repository.updateProfilePing(profile.id, latency)
            pingingIds.value = pingingIds.value - profile.id
            if (latency == null) {
                emitMessage("${profile.name}: сервер не отвечает")
            }
        }
    }

    fun setSplitTunnelMode(mode: SplitTunnelMode) {
        viewModelScope.launch {
            repository.setSplitTunnelMode(mode)
            if (uiState.value.connectionState == VpnConnectionState.CONNECTED) {
                splitDirty.value = true
            }
        }
    }

    fun toggleSplitApp(packageName: String, appLabel: String, selected: Boolean) {
        viewModelScope.launch {
            repository.toggleSplitApp(packageName, appLabel, selected)
            if (uiState.value.connectionState == VpnConnectionState.CONNECTED) {
                splitDirty.value = true
            }
        }
    }

    fun addCustomSplitPackage(packageName: String) {
        val cleaned = packageName.trim()
        if (!cleaned.matches(Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$"))) {
            emitMessage("Некорректное имя пакета (например, com.example.app)")
            return
        }
        toggleSplitApp(cleaned, cleaned, true)
        emitMessage("Пакет $cleaned добавлен в список")
    }

    fun clearSplitApps() {
        viewModelScope.launch {
            repository.clearSplitApps()
            if (uiState.value.connectionState == VpnConnectionState.CONNECTED) {
                splitDirty.value = true
            }
            emitMessage("Список приложений очищен")
        }
    }

    fun importSplitAppList(rawText: String, replaceExisting: Boolean) {
        viewModelScope.launch {
            val parsed = com.example.data.subscription.SplitTunnelListCodec.parseAppList(
                raw = rawText,
                excludeOwnPackage = app.packageName
            )
            if (parsed.packages.isEmpty()) {
                emitMessage("Не найдено ни одного корректного имени пакета Android (com.example.app)")
                return@launch
            }
            val labelByPkg = _installedApps.value.associate { it.packageName to it.appName }
            val entities = parsed.packages.map { pkg ->
                com.example.data.local.SplitTunnelAppEntity(
                    packageName = pkg,
                    appLabel = labelByPkg[pkg] ?: pkg
                )
            }
            val currentMode = uiState.value.splitTunnelMode
            val targetMode = when {
                parsed.detectedMode != null && (replaceExisting || currentMode == SplitTunnelMode.ALL) -> parsed.detectedMode
                currentMode == SplitTunnelMode.ALL -> SplitTunnelMode.BYPASS
                else -> null
            }
            repository.importSplitApps(
                apps = entities,
                replaceExisting = replaceExisting,
                newMode = targetMode
            )
            if (uiState.value.connectionState == VpnConnectionState.CONNECTED) {
                splitDirty.value = true
            }
            val actionWord = if (replaceExisting) "Импортировано" else "Добавлено"
            emitMessage("$actionWord приложений: ${entities.size} (${parsed.detectedFormat})")
        }
    }

    fun exportSplitAppList(asJson: Boolean): String {
        val packages = uiState.value.selectedSplitApps.map { it.packageName }
        return if (asJson) {
            com.example.data.subscription.SplitTunnelListCodec.exportAsJson(
                mode = uiState.value.splitTunnelMode,
                packages = packages
            )
        } else {
            com.example.data.subscription.SplitTunnelListCodec.exportAsPlainText(packages)
        }
    }

    fun ensureInstalledAppsLoaded() {
        if (_installedApps.value.isEmpty() && !_isLoadingApps.value) {
            loadInstalledApps()
        }
    }

    fun loadInstalledApps() {
        if (_isLoadingApps.value) return
        viewModelScope.launch {
            _isLoadingApps.value = true
            val loaded = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(mainIntent, 0)
                }

                val ownPackage = app.packageName
                resolved
                    .mapNotNull { it.activityInfo?.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != ownPackage }
                    .map { info ->
                        val label = runCatching { pm.getApplicationLabel(info).toString() }
                            .getOrDefault(info.packageName)
                        val icon = runCatching { pm.getApplicationIcon(info) }.getOrNull()
                        val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        InstalledAppInfo(
                            packageName = info.packageName,
                            appName = label,
                            isSystemApp = isSys,
                            icon = icon
                        )
                    }
                    .sortedBy { it.appName.lowercase() }
            }
            _installedApps.value = loaded
            _isLoadingApps.value = false
        }
    }

    fun updateMasqueEngineMode(mode: MasqueEngineMode) {
        viewModelScope.launch {
            val previousMode = uiState.value.coreSettings.masqueEngineMode
            repository.updateCoreSettings { it.copy(masqueEngineMode = mode) }
            val active = uiState.value.activeProfile
            val state = uiState.value.connectionState
            val isMasqueActive = active?.vpnProtocol == com.example.data.model.VpnProtocol.MASQUE
            val isTunnelRunning = state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING
            if (isTunnelRunning && isMasqueActive && previousMode != mode) {
                emitMessage(
                    when (mode) {
                        MasqueEngineMode.BUILTIN -> "Переключение MASQUE на отдельное ядро — переподключение…"
                        MasqueEngineMode.SINGBOX -> "Переключение MASQUE на sing-box (masque-client) — переподключение…"
                    }
                )
                VpnConnectionLauncher.startConnect(app, active.id)
            } else {
                VpnConnectionLauncher.syncStartPayloadOnDisk(app)
                emitMessage(
                    when (mode) {
                        MasqueEngineMode.BUILTIN -> "Для MASQUE выбрано отдельное встроенное ядро"
                        MasqueEngineMode.SINGBOX -> "Для MASQUE выбрано ядро sing-box (masque-client)"
                    }
                )
            }
        }
    }

    fun updateTransportMode(mode: TransportMode) {
        viewModelScope.launch {
            val previous = uiState.value.coreSettings.transportMode
            repository.updateCoreSettings { it.copy(transportMode = mode) }
            val active = uiState.value.activeProfile
            val state = uiState.value.connectionState
            if ((state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING) &&
                active?.vpnProtocol == com.example.data.model.VpnProtocol.MASQUE &&
                previous != mode
            ) {
                emitMessage("Транспорт MASQUE изменён (${mode.shortLabel}) — переподключение…")
                VpnConnectionLauncher.startConnect(app, active.id)
            } else {
                VpnConnectionLauncher.syncStartPayloadOnDisk(app)
            }
        }
    }

    fun updateMtu(mtu: Int) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(mtu = mtu.coerceIn(1200, 1500)) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateCongestionControl(cc: CongestionControl) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(congestionControl = cc) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateDnsServers(dns: String) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(dnsServers = dns) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
            emitMessage("DNS-серверы обновлены")
        }
    }

    fun updateEnableEch(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(enableEch = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateEnableIpv6(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(enableIpv6 = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateAutoReconnect(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(autoReconnect = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateAutoStartOnBoot(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(autoStartOnBoot = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
            emitMessage(
                if (enabled) "Автозапуск VPN после перезагрузки включён"
                else "Автозапуск после перезагрузки отключён"
            )
        }
    }

    fun updateBackgroundWatchdog(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(backgroundWatchdog = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateMasqueKeepaliveSec(seconds: Int) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(masqueKeepaliveSec = seconds.coerceIn(10, 120)) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateSingBoxTunStack(stack: SingBoxTunStack) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(singBoxTunStack = stack) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateSingBoxStrictRoute(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(singBoxStrictRoute = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateSingBoxSniffing(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(singBoxSniffing = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateSingBoxLogLevel(level: SingBoxLogLevel) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(singBoxLogLevel = level) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateSingBoxMuxEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(singBoxMuxEnabled = enabled) }
            VpnConnectionLauncher.syncStartPayloadOnDisk(app)
        }
    }

    fun updateAwgKeepaliveSec(seconds: Int) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(awgKeepaliveSec = seconds.coerceIn(0, 120)) }
        }
    }

    fun updateAwgOverrideProfileMtu(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(awgOverrideProfileMtu = enabled) }
        }
    }

    fun updateAwgOverrideProfileDns(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateCoreSettings { it.copy(awgOverrideProfileDns = enabled) }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            repository.setThemeMode(mode)
        }
    }

    fun cycleThemeMode(currentlyDark: Boolean) {
        val next = if (currentlyDark) ThemeMode.LIGHT else ThemeMode.DARK
        setThemeMode(next)
    }

    fun refreshLocalCoreVersions() {
        viewModelScope.launch {
            val detected = withContext(Dispatchers.IO) {
                CoreBinaryVersionDetector.detectVersionsMap(app, coreEngine.supportedCores)
            }
            if (detected.isNotEmpty() && detected != _detectedCoreVersions.value) {
                _detectedCoreVersions.value = detected
            }
        }
    }

    fun checkCoreVersions() {
        viewModelScope.launch {
            _coreVersionsState.value = CoreVersionsState.Loading
            val localDetected = withContext(Dispatchers.IO) {
                CoreBinaryVersionDetector.detectVersionsMap(app, coreEngine.supportedCores)
            }
            if (localDetected.isNotEmpty() && localDetected != _detectedCoreVersions.value) {
                _detectedCoreVersions.value = localDetected
            }
            val patchedCores = applyDetectedCoreVersions(coreEngine.supportedCores, localDetected)
            val statuses = repository.checkAllCoreVersions(patchedCores)
            _coreVersionsState.value = CoreVersionsState.Loaded(statuses)
        }
    }

    private fun applyDetectedCoreVersions(
        cores: List<SupportedCoreEntry>,
        detected: Map<String, String>
    ): List<SupportedCoreEntry> {
        if (detected.isEmpty()) return cores
        return cores.map { entry ->
            val ver = detected[entry.id]
            if (entry.isBundled && !ver.isNullOrBlank() && CoreBinaryVersionDetector.isConcreteVersion(ver)) {
                if (entry.id == CoreBinaryVersionDetector.CORE_SINGBOX) {
                    val isLx = CoreBinaryVersionDetector.isSingBoxLxVersion(ver, entry.aarFileName)
                    entry.copy(
                        name = if (isLx) "sing-box-lx (единое ядро)" else "sing-box (единое ядро)",
                        repoUrl = if (isLx) "https://github.com/Leadaxe/sing-box-lx" else "https://github.com/SagerNet/sing-box",
                        versionLabel = ver
                    )
                } else {
                    entry.copy(versionLabel = ver)
                }
            } else {
                entry
            }
        }
    }

    private fun buildPatchedEngineInfo(
        base: CoreEngineInfo,
        cores: List<SupportedCoreEntry>
    ): CoreEngineInfo {
        val parts = buildList {
            cores.firstOrNull { it.id == CoreBinaryVersionDetector.CORE_SINGBOX && it.isBundled }
                ?.let { entry ->
                    val ver = entry.versionLabel.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
                    if (ver != null) {
                        val label = if (CoreBinaryVersionDetector.isSingBoxLxVersion(ver, entry.aarFileName)) {
                            "sing-box-lx"
                        } else {
                            "sing-box"
                        }
                        add("$label $ver")
                    }
                }
            cores.firstOrNull { it.id == CoreBinaryVersionDetector.CORE_XRAY && it.isBundled }
                ?.versionLabel
                ?.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
                ?.let { add("Xray $it") }
            cores.firstOrNull { it.id == CoreBinaryVersionDetector.CORE_AMNEZIA && it.isBundled }
                ?.versionLabel
                ?.takeIf { CoreBinaryVersionDetector.isConcreteVersion(it) }
                ?.let { add("AmneziaWG $it") }
        }
        val versionSummary = if (parts.isNotEmpty()) parts.joinToString(" · ") else base.version
        return base.copy(version = versionSummary)
    }

    fun checkAppUpdates() {
        if (!AppUpdateConfig.isConfigured) {
            _appUpdateState.value = AppUpdateState.Disabled
            return
        }
        viewModelScope.launch {
            _appUpdateState.value = AppUpdateState.Checking
            val result = appUpdater.checkLatestAppRelease()
            _appUpdateState.value = result.fold(
                onSuccess = { AppUpdateState.Loaded(it) },
                onFailure = { AppUpdateState.Error(it.message ?: "Не удалось проверить обновления приложения") }
            )
        }
    }

    fun exportActiveProfileJson(): String? {
        val active = uiState.value.activeProfile ?: return null
        return MasqueConfigParser.exportProfileToJson(active)
    }

    fun clearLogs() {
        VpnRuntimeState.clearLogs()
    }

    fun notifyMessage(text: String) {
        emitMessage(text)
    }

    private fun emitMessage(text: String) {
        _messages.tryEmit(text)
    }

    private data class VpnBundle(
        val state: VpnConnectionState,
        val error: String?,
        val stats: TunnelTrafficStats,
        val logs: List<TunnelLogEntry>
    )

    private data class DataBundle(
        val subscriptions: List<SubscriptionEntity>,
        val profiles: List<MasqueProfileEntity>,
        val activeProfileId: Long?,
        val splitMode: SplitTunnelMode,
        val splitApps: List<SplitTunnelAppEntity>
    )

    private data class FlagsBundle(
        val syncingIds: Set<Long>,
        val adding: Boolean,
        val pingingIds: Set<Long>,
        val splitDirty: Boolean,
        val settings: CoreSettings
    )

    private data class PrefsBundle(
        val themeMode: ThemeMode,
        val appLanguage: AppLanguage,
        val lastCrashReport: String?,
        val detectedCoreVersions: Map<String, String>
    )

    companion object {
        const val SUBSCRIPTION_TAB_REFRESH_COOLDOWN_MS: Long = 60_000L
    }
}

fun formatInterval(minutes: Int): String = when {
    minutes >= 1440 && minutes % 1440 == 0 -> "${minutes / 1440} д"
    minutes >= 60 && minutes % 60 == 0 -> "${minutes / 60} ч"
    minutes >= 60 -> "${minutes / 60} ч ${minutes % 60} м"
    else -> "$minutes мин"
}
