package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.model.ThemeMode
import com.example.data.model.VpnConnectionState
import com.example.data.model.CoreFreshness
import com.example.ui.CoreVersionsState
import com.example.ui.MasqueViewModel
import com.example.ui.components.AnimatedIconSwap
import com.example.ui.components.directionalTabTransition
import com.example.ui.screens.CoreSettingsScreen
import com.example.ui.screens.SplitTunnelScreen
import com.example.ui.screens.SubscriptionsScreen
import com.example.ui.screens.TunnelScreen
import com.example.ui.theme.MasqueVpnTheme
import com.example.updater.AppUpdateState
import com.example.util.AppLanguage
import com.example.util.AppLocaleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private enum class MainTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    TUNNEL("tunnel", R.string.nav_tunnel, Icons.Filled.Shield, Icons.Outlined.Shield),
    SUBSCRIPTIONS("subscriptions", R.string.nav_subscriptions, Icons.Filled.CloudSync, Icons.Outlined.CloudSync),
    SPLIT_TUNNEL("split_tunnel", R.string.nav_split_tunnel, Icons.Filled.Apps, Icons.Outlined.Apps),
    CORE("core", R.string.nav_core, Icons.Filled.Memory, Icons.Outlined.Memory)
}

class MainActivity : ComponentActivity() {

    private val viewModel: MasqueViewModel by viewModels()
    private val _autoConnectRequests = MutableStateFlow(0)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocaleManager.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val autoConnectTick by _autoConnectRequests.asStateFlow().collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val isDarkTheme = when (uiState.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }

            DisposableEffect(isDarkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDarkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDarkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                )
                onDispose {}
            }

            MasqueVpnTheme(darkTheme = isDarkTheme) {
                MasqueVpnRoot(
                    viewModel = viewModel,
                    isDarkTheme = isDarkTheme,
                    autoConnectTick = autoConnectTick,
                    onLanguageSelected = { lang ->
                        viewModel.setAppLanguage(lang)
                        recreate()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.reconcileServiceState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == ACTION_AUTO_CONNECT_VPN) {
            _autoConnectRequests.value = _autoConnectRequests.value + 1
            return
        }
        val data = intent?.data ?: return
        if (data.scheme.equals("masque", ignoreCase = true) ||
            data.scheme.equals("vless", ignoreCase = true) ||
            data.scheme.equals("vpn", ignoreCase = true)
        ) {
            viewModel.importManualConfig(data.toString())
        }
    }

    companion object {
        const val ACTION_AUTO_CONNECT_VPN = "com.example.ACTION_AUTO_CONNECT_VPN"
    }
}

@Composable
private fun MasqueVpnRoot(
    viewModel: MasqueViewModel,
    isDarkTheme: Boolean,
    autoConnectTick: Int,
    onLanguageSelected: (AppLanguage) -> Unit
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
    val isLoadingApps by viewModel.isLoadingApps.collectAsStateWithLifecycle()
    val coreVersionsState by viewModel.coreVersionsState.collectAsStateWithLifecycle()
    val appUpdateState by viewModel.appUpdateState.collectAsStateWithLifecycle()

    val outdatedCoreBanner = (coreVersionsState as? CoreVersionsState.Loaded)
        ?.statuses
        ?.filter { it.freshness == CoreFreshness.OUTDATED }
        ?.takeIf { it.isNotEmpty() }
        ?.joinToString(", ") { it.name }
        ?.let { "Устарело ядро: $it. Подробнее во вкладке «Ядро»." }
    val appUpdateBanner = (appUpdateState as? AppUpdateState.Loaded)?.info?.takeIf { it.isUpdateAvailable }?.let {
        "Доступно обновление приложения ${it.latestTag} (текущая v${it.currentVersion})."
    }

    var currentTab by rememberSaveable { mutableStateOf(MainTab.TUNNEL) }
    val snackbarHostState = remember { SnackbarHostState() }
    val ioScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    // Background actions triggered when switching tabs
    LaunchedEffect(currentTab) {
        when (currentTab) {
            MainTab.SUBSCRIPTIONS -> viewModel.onSubscriptionsTabEntered()
            MainTab.SPLIT_TUNNEL -> viewModel.ensureInstalledAppsLoaded()
            else -> Unit
        }
    }

    // Also refresh subscriptions when returning from background directly to Subscriptions tab
    DisposableEffect(lifecycleOwner, currentTab) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && currentTab == MainTab.SUBSCRIPTIONS) {
                viewModel.onSubscriptionsTabEntered()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Return to primary Tunnel tab on back press from secondary tabs
    BackHandler(enabled = currentTab != MainTab.TUNNEL) {
        currentTab = MainTab.TUNNEL
    }

    // Collect ViewModel toast/snackbar notifications
    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    // Android VPN permission launcher
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.startVpnConnection()
        } else {
            viewModel.notifyMessage(context.getString(R.string.vpn_permission_denied))
        }
    }

    // Android 13+ runtime notification permission launcher
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.startVpnConnection()
        }
    }

    // SAF JSON config import launcher (zero storage permissions, bounded async IO)
    val importConfigLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            ioScope.launch {
                val readResult = withContext(Dispatchers.IO) {
                    readBoundedTextFromUri(context, uri, MAX_SAF_IMPORT_BYTES)
                }
                readResult.fold(
                    onSuccess = { content -> viewModel.importManualConfig(content) },
                    onFailure = { err -> viewModel.notifyMessage(err.message ?: "Не удалось прочитать файл конфигурации") }
                )
            }
        }
    }

    // SAF JSON config export launcher
    val exportConfigLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val json = viewModel.exportActiveProfileJson()
            if (json != null) {
                ioScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(json.toByteArray(Charsets.UTF_8))
                            }
                            true
                        }.getOrDefault(false)
                    }
                    viewModel.notifyMessage(if (ok) "Конфигурация сохранена" else "Ошибка сохранения файла")
                }
            }
        }
    }

    // SAF Split-Tunnel app list import & export launchers (zero storage permissions, bounded async IO)
    var pendingSplitImportReplace by remember { mutableStateOf(false) }
    val importSplitAppsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val replaceFlag = pendingSplitImportReplace
            ioScope.launch {
                val readResult = withContext(Dispatchers.IO) {
                    readBoundedTextFromUri(context, uri, MAX_SAF_IMPORT_BYTES)
                }
                readResult.fold(
                    onSuccess = { content -> viewModel.importSplitAppList(content, replaceExisting = replaceFlag) },
                    onFailure = { err -> viewModel.notifyMessage(err.message ?: "Не удалось прочитать файл списка приложений") }
                )
            }
        }
    }

    val exportSplitTxtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val content = viewModel.exportSplitAppList(asJson = false)
            ioScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(content.toByteArray(Charsets.UTF_8))
                        }
                        true
                    }.getOrDefault(false)
                }
                viewModel.notifyMessage(if (ok) "Список приложений сохранён (TXT)" else "Ошибка сохранения файла")
            }
        }
    }

    val exportSplitJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val content = viewModel.exportSplitAppList(asJson = true)
            ioScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(content.toByteArray(Charsets.UTF_8))
                        }
                        true
                    }.getOrDefault(false)
                }
                viewModel.notifyMessage(if (ok) "Список приложений сохранён (JSON)" else "Ошибка сохранения файла")
            }
        }
    }

    fun requestStartOrStopVpn() {
        viewModel.reconcileServiceState()
        val state = uiState.connectionState
        if (state == VpnConnectionState.DISCONNECTING) {
            // Never get stuck on Disconnecting: tapping resets immediately
            viewModel.forceResetVpnState()
            return
        }
        if (state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING) {
            viewModel.stopVpnConnection()
            return
        }
        if (uiState.activeProfile == null) {
            viewModel.notifyMessage(context.getString(R.string.add_profile_before_connect))
            currentTab = MainTab.SUBSCRIPTIONS
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.startVpnConnection()
        }
    }

    // Handle 1-tap connect requests coming from Quick Settings Tile or Home Widget
    LaunchedEffect(autoConnectTick) {
        if (autoConnectTick > 0) {
            val state = uiState.connectionState
            if (state == VpnConnectionState.DISCONNECTED || state == VpnConnectionState.ERROR) {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    viewModel.startVpnConnection()
                }
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavRail) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        MainTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentTab = tab },
                                icon = {
                                    AnimatedIconSwap(targetState = selected, label = "nav_icon_${tab.route}") { isSelected ->
                                        Icon(
                                            imageVector = if (isSelected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = stringResource(tab.labelRes)
                                        )
                                    }
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag("nav_tab_${tab.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavRail) {
                    NavigationRail(containerColor = MaterialTheme.colorScheme.surface) {
                        MainTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { currentTab = tab },
                                icon = {
                                    AnimatedIconSwap(targetState = selected, label = "rail_icon_${tab.route}") { isSelected ->
                                        Icon(
                                            imageVector = if (isSelected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = stringResource(tab.labelRes)
                                        )
                                    }
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag("nav_rail_${tab.route}")
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    AnimatedContent(
                        targetState = currentTab,
                        transitionSpec = {
                            directionalTabTransition(forward = targetState.ordinal >= initialState.ordinal)
                        },
                        label = "main_tab_transition"
                    ) { tab ->
                        when (tab) {
                            MainTab.TUNNEL -> TunnelScreen(
                                uiState = uiState,
                                isDarkTheme = isDarkTheme,
                                onToggleTheme = { viewModel.cycleThemeMode(isDarkTheme) },
                                onToggleConnection = ::requestStartOrStopVpn,
                                onOpenSubscriptions = { currentTab = MainTab.SUBSCRIPTIONS },
                                onOpenSplitTunnel = { currentTab = MainTab.SPLIT_TUNNEL },
                                onOpenCoreSettings = { currentTab = MainTab.CORE },
                                onProbeActiveProfile = {
                                    uiState.activeProfile?.let(viewModel::probeProfileLatency)
                                },
                                onSyncAllSubscriptions = viewModel::syncAllSubscriptions,
                                onClearLogs = viewModel::clearLogs,
                                onCopyCrashReport = { report ->
                                    val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("VbPN Crash Report", report))
                                    viewModel.notifyMessage("Отчёт о сбое скопирован")
                                },
                                onDismissCrashReport = viewModel::dismissCrashReport,
                                outdatedCoreBanner = outdatedCoreBanner,
                                appUpdateBanner = appUpdateBanner
                            )

                            MainTab.SUBSCRIPTIONS -> SubscriptionsScreen(
                                uiState = uiState,
                                onAddSubscription = viewModel::addSubscription,
                                onSyncSubscription = viewModel::syncSubscription,
                                onSyncAll = viewModel::syncAllSubscriptions,
                                onUpdateSubscriptionSchedule = viewModel::updateSubscriptionSettings,
                                onDeleteSubscription = viewModel::deleteSubscription,
                                onImportManualConfig = viewModel::importManualConfig,
                                onSelectProfile = viewModel::selectProfile,
                                onProbeLatency = viewModel::probeProfileLatency,
                                onDeleteProfile = viewModel::deleteProfile
                            )

                            MainTab.SPLIT_TUNNEL -> SplitTunnelScreen(
                                uiState = uiState,
                                installedApps = installedApps,
                                isLoadingApps = isLoadingApps,
                                onModeChanged = viewModel::setSplitTunnelMode,
                                onToggleApp = viewModel::toggleSplitApp,
                                onAddCustomPackage = viewModel::addCustomSplitPackage,
                                onImportAppListText = viewModel::importSplitAppList,
                                onImportAppListFile = { replaceExisting ->
                                    pendingSplitImportReplace = replaceExisting
                                    importSplitAppsLauncher.launch(arrayOf("text/plain", "application/json", "*/*"))
                                },
                                onExportAppListText = viewModel::exportSplitAppList,
                                onExportAppListFile = { asJson ->
                                    if (asJson) {
                                        exportSplitJsonLauncher.launch("masque_split_apps.json")
                                    } else {
                                        exportSplitTxtLauncher.launch("masque_split_apps.txt")
                                    }
                                },
                                onShowMessage = viewModel::notifyMessage,
                                onClearSelection = viewModel::clearSplitApps,
                                onReconnectVpn = viewModel::reconnectVpn,
                                onReloadApps = viewModel::loadInstalledApps
                            )

                            MainTab.CORE -> CoreSettingsScreen(
                                uiState = uiState,
                                coreVersionsState = coreVersionsState,
                                appUpdateState = appUpdateState,
                                onThemeModeChanged = viewModel::setThemeMode,
                                onLanguageChanged = onLanguageSelected,
                                onRefreshCoreVersions = viewModel::checkCoreVersions,
                                onCheckAppUpdates = viewModel::checkAppUpdates,
                                onTransportChanged = viewModel::updateTransportMode,
                                onMtuChanged = viewModel::updateMtu,
                                onCongestionChanged = viewModel::updateCongestionControl,
                                onDnsSaved = viewModel::updateDnsServers,
                                onEchChanged = viewModel::updateEnableEch,
                                onIpv6Changed = viewModel::updateEnableIpv6,
                                onAutoReconnectChanged = viewModel::updateAutoReconnect,
                                onAutoStartOnBootChanged = viewModel::updateAutoStartOnBoot,
                                onBackgroundWatchdogChanged = viewModel::updateBackgroundWatchdog,
                                onMasqueKeepaliveChanged = viewModel::updateMasqueKeepaliveSec,
                                onSingBoxTunStackChanged = viewModel::updateSingBoxTunStack,
                                onSingBoxStrictRouteChanged = viewModel::updateSingBoxStrictRoute,
                                onSingBoxSniffingChanged = viewModel::updateSingBoxSniffing,
                                onSingBoxLogLevelChanged = viewModel::updateSingBoxLogLevel,
                                onSingBoxMuxChanged = viewModel::updateSingBoxMuxEnabled,
                                onAwgKeepaliveChanged = viewModel::updateAwgKeepaliveSec,
                                onAwgOverrideMtuChanged = viewModel::updateAwgOverrideProfileMtu,
                                onAwgOverrideDnsChanged = viewModel::updateAwgOverrideProfileDns,
                                onExportJsonConfig = {
                                    val fileName = "vbpn_${uiState.activeProfile?.name?.replace(Regex("[^a-zA-Z0-9_-]"), "_") ?: "profile"}.json"
                                    exportConfigLauncher.launch(fileName)
                                },
                                onImportJsonConfig = {
                                    importConfigLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val MAX_SAF_IMPORT_BYTES = 2 * 1024 * 1024

private fun readBoundedTextFromUri(
    context: Context,
    uri: android.net.Uri,
    maxBytes: Int
): Result<String> = runCatching {
    val input = context.contentResolver.openInputStream(uri)
        ?: throw java.io.IOException("Не удалось открыть выбранный файл")
    input.use { stream ->
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Файл слишком большой (максимум ${maxBytes / (1024 * 1024)} МБ)")
            }
            out.write(buffer, 0, read)
        }
        out.toString(Charsets.UTF_8.name())
    }
}
