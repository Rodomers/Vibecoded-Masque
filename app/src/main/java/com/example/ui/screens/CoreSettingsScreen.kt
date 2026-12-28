package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.util.BatteryOptimizationHelper
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.model.CongestionControl
import com.example.data.model.CoreFreshness
import com.example.data.model.CoreVersionStatus
import com.example.data.model.MasqueEngineMode
import com.example.data.model.SingBoxLogLevel
import com.example.data.model.SingBoxTunStack
import com.example.data.model.ThemeMode
import com.example.data.model.TransportMode
import com.example.ui.CoreVersionsState
import com.example.ui.MasqueUiState
import com.example.ui.components.AnimatedIconSwap
import com.example.ui.components.StaggeredReveal
import com.example.updater.AppUpdateSectionCard
import com.example.updater.AppUpdateState
import com.example.util.AppLanguage
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CoreSettingsScreen(
    uiState: MasqueUiState,
    coreVersionsState: CoreVersionsState,
    appUpdateState: AppUpdateState,
    onThemeModeChanged: (ThemeMode) -> Unit,
    onLanguageChanged: (AppLanguage) -> Unit,
    onRefreshCoreVersions: () -> Unit,
    onCheckAppUpdates: () -> Unit,
    onMasqueEngineModeChanged: (MasqueEngineMode) -> Unit,
    onTransportChanged: (TransportMode) -> Unit,
    onMtuChanged: (Int) -> Unit,
    onCongestionChanged: (CongestionControl) -> Unit,
    onDnsSaved: (String) -> Unit,
    onEchChanged: (Boolean) -> Unit,
    onIpv6Changed: (Boolean) -> Unit,
    onAutoReconnectChanged: (Boolean) -> Unit,
    onAutoStartOnBootChanged: (Boolean) -> Unit,
    onBackgroundWatchdogChanged: (Boolean) -> Unit,
    onMasqueKeepaliveChanged: (Int) -> Unit,
    onSingBoxTunStackChanged: (SingBoxTunStack) -> Unit,
    onSingBoxStrictRouteChanged: (Boolean) -> Unit,
    onSingBoxSniffingChanged: (Boolean) -> Unit,
    onSingBoxLogLevelChanged: (SingBoxLogLevel) -> Unit,
    onSingBoxMuxChanged: (Boolean) -> Unit,
    onAwgKeepaliveChanged: (Int) -> Unit,
    onAwgOverrideMtuChanged: (Boolean) -> Unit,
    onAwgOverrideDnsChanged: (Boolean) -> Unit,
    onExportJsonConfig: () -> Unit,
    onImportJsonConfig: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasSingBox = uiState.supportedCores.any { it.id == "singbox_libbox" && it.isBundled }
    val hasAwg = uiState.supportedCores.any { (it.id == "amneziawg_go" || it.id == "singbox_libbox") && it.isBundled }
    var dnsText by remember(uiState.coreSettings.dnsServers) {
        mutableStateOf(uiState.coreSettings.dnsServers)
    }
    var mtuSlider by remember(uiState.coreSettings.mtu) {
        mutableFloatStateOf(uiState.coreSettings.mtu.toFloat())
    }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var batteryUnrestricted by remember {
        mutableStateOf(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (coreVersionsState is CoreVersionsState.Idle) {
            onRefreshCoreVersions()
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val floatingNavBottom = com.example.ui.components.LocalFloatingNavBottomPadding.current
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(
                start = 20.dp,
                top = 16.dp,
                end = 20.dp,
                bottom = 16.dp + floatingNavBottom
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                StaggeredReveal(index = 0) {
                    Text(
                        text = stringResource(R.string.core_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
            }

            // Appearance / Light & Dark Theme Card
            item {
                StaggeredReveal(index = 1) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        AnimatedIconSwap(targetState = uiState.themeMode, label = "appearance_icon") { mode ->
                                            Icon(
                                                imageVector = when (mode) {
                                                    ThemeMode.SYSTEM -> Icons.Filled.BrightnessAuto
                                                    ThemeMode.LIGHT -> Icons.Filled.LightMode
                                                    ThemeMode.DARK -> Icons.Filled.DarkMode
                                                },
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                                Column {
                                    Text(
                                        text = stringResource(R.string.settings_appearance_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_appearance_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            SingleChoiceSegmentedButtonRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("theme_mode_selector")
                            ) {
                                ThemeMode.entries.forEachIndexed { idx, mode ->
                                    val modeLabel = when (mode) {
                                        ThemeMode.SYSTEM -> stringResource(R.string.theme_system)
                                        ThemeMode.LIGHT -> stringResource(R.string.theme_light)
                                        ThemeMode.DARK -> stringResource(R.string.theme_dark)
                                    }
                                    SegmentedButton(
                                        selected = uiState.themeMode == mode,
                                        onClick = { onThemeModeChanged(mode) },
                                        shape = SegmentedButtonDefaults.itemShape(idx, ThemeMode.entries.size),
                                        modifier = Modifier.testTag("theme_mode_${mode.code}")
                                    ) {
                                        Text(modeLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Language Picker Card (App + QS Tile + Widgets)
            item {
                StaggeredReveal(index = 1) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Filled.Language,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                                Column {
                                    Text(
                                        text = stringResource(R.string.settings_language_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_language_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("language_picker_row")
                            ) {
                                AppLanguage.entries.forEach { lang ->
                                    val label = if (lang == AppLanguage.SYSTEM) {
                                        stringResource(R.string.settings_language_system)
                                    } else {
                                        lang.nativeLabel
                                    }
                                    FilterChip(
                                        selected = uiState.appLanguage == lang,
                                        onClick = { onLanguageChanged(lang) },
                                        label = { Text(label) },
                                        modifier = Modifier.testTag("language_chip_${lang.code}")
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Active Core Engine & Manual Core Selector Card
            item {
                StaggeredReveal(index = 2) {
                    val info = uiState.coreEngineInfo
                    val xrayEntry = uiState.supportedCores.firstOrNull { it.id == "xray_libv2ray" }
                    val singBoxEntry = uiState.supportedCores.firstOrNull { it.id == "singbox_libbox" }
                    val hasXray = xrayEntry?.isBundled == true
                    val hasSingBox = singBoxEntry?.isBundled == true
                    val skippedXray = xrayEntry?.skippedAarName?.takeIf { it.isNotBlank() }
                    val skippedSingBox = singBoxEntry?.skippedAarName?.takeIf { it.isNotBlank() }
                    val activeAarLabel = singBoxEntry?.aarFileName?.takeIf { hasSingBox && it.isNotBlank() }
                        ?: xrayEntry?.aarFileName?.takeIf { hasXray && it.isNotBlank() }
                        ?: "другим gomobile-ядром"
                    val singBoxLabel = if (com.example.core.CoreBinaryVersionDetector.isSingBoxLxVersion(
                            singBoxEntry?.versionLabel,
                            singBoxEntry?.aarFileName
                        )
                    ) "sing-box-lx" else "sing-box"
                    val bundledCoreSummary = when {
                        hasSingBox -> "Встроенное ядро: $singBoxLabel (${singBoxEntry.aarFileName?.ifBlank { "libbox.aar" } ?: "libbox.aar"})"
                        hasXray -> "Встроенное ядро: Xray-core (${xrayEntry.aarFileName?.ifBlank { "libv2ray.aar" } ?: "libv2ray.aar"})"
                        else -> "Встроенное ядро не найдено в APK"
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow)),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(46.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Filled.Memory,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = info.engineName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "${info.version} · ABI: ${info.abi}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = info.protocolSpec,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                info.capabilities.forEach { cap ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant
                                    ) {
                                        Text(
                                            text = cap,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = bundledCoreSummary,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "В один APK можно вшить только одно gomobile-ядро (sing-box-lx или Xray-core), поэтому используется встроенное ядро автоматически.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (!hasSingBox && skippedSingBox != null) {
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("singbox_skipped_banner")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Info,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.tertiary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Файл $skippedSingBox найден в cores/libs/, но пропущен из-за конфликта go.Seq / libgojni.so с $activeAarLabel. Для сборки с sing-box-lx задайте vpn.core.gomobileCore=singbox в gradle.properties (или -Pvpn.core.gomobileCore=singbox).",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                } else if (!hasSingBox) {
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Info,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Единое ядро Leadaxe/sing-box-lx (libbox*.aar) не найдено в cores/libs/ или app/libs/. Оно объединяет VLESS (включая mlkem768x25519plus и XHTTP), Hysteria2, TUIC v5 и AmneziaWG 2.0/3.x в одном файле.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                } else {
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.CheckCircle,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Активно единое ядро Leadaxe/sing-box-lx — поддержка VLESS mlkem768x25519plus, XHTTP, Hysteria2, TUIC v5 и AmneziaWG 2.0/3.x.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                                if (!hasXray && skippedXray != null) {
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("xray_skipped_banner")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.WarningAmber,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.tertiary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Найден $skippedXray в cores/libs/, но пропущен: Android не позволяет вшить два gomobile-AAR (go.Seq / libgojni.so) вместе с $activeAarLabel. Чтобы собрать APK с Xray-core, задайте vpn.core.gomobileCore=xray в gradle.properties (или -Pvpn.core.gomobileCore=xray).",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Dedicated Read-Only Core Versions Subsection (only active/bundled cores, including MASQUE)
            item {
                StaggeredReveal(index = 2) {
                    CoreVersionsStatusCard(
                        coreVersionsState = coreVersionsState,
                        bundledCoreNames = uiState.supportedCores
                            .filter { it.isBundled }
                            .map { it.name.substringBefore(" (") },
                        onRefresh = onRefreshCoreVersions
                    )
                }
            }

            // Isolated App Update Card (com.example.updater)
            item {
                StaggeredReveal(index = 3) {
                    AppUpdateSectionCard(
                        updateState = appUpdateState,
                        onCheckAppUpdate = onCheckAppUpdates
                    )
                }
            }

            // Supported Protocols & Open-Source VPN Cores Card
            item {
                StaggeredReveal(index = 4) {
                    SupportedProtocolsCard(
                        supportedCores = uiState.supportedCores
                    )
                }
            }

            // 1. Shared Network & Tunnel Settings Card (common across all cores)
            item {
                StaggeredReveal(index = 5) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("shared_core_settings_card"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Общие настройки сети и туннеля",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Применяются ко всем активным ядрам (MASQUE, sing-box, AmneziaWG)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            // MTU Slider
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = stringResource(R.string.settings_mtu_title),
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = "${mtuSlider.roundToInt()} байт",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Slider(
                                    value = mtuSlider,
                                    onValueChange = { mtuSlider = it },
                                    onValueChangeFinished = { onMtuChanged(mtuSlider.roundToInt()) },
                                    valueRange = 1200f..1500f,
                                    steps = 29
                                )
                            }

                            // DNS Input
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = dnsText,
                                    onValueChange = { dnsText = it },
                                    label = { Text(stringResource(R.string.settings_dns_title)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                FilledTonalButton(
                                    onClick = { onDnsSaved(dnsText) },
                                    modifier = Modifier.height(52.dp)
                                ) {
                                    Text("OK")
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            SettingToggleRow(
                                title = stringResource(R.string.settings_ipv6_title),
                                description = stringResource(R.string.settings_ipv6_desc),
                                checked = uiState.coreSettings.enableIpv6,
                                onCheckedChange = onIpv6Changed
                            )
                            SettingToggleRow(
                                title = stringResource(R.string.settings_reconnect_title),
                                description = stringResource(R.string.settings_reconnect_desc),
                                checked = uiState.coreSettings.autoReconnect,
                                onCheckedChange = onAutoReconnectChanged
                            )
                            SettingToggleRow(
                                title = "Контроль туннеля в фоне",
                                description = "Автоматически обновлять сокеты и переподключать VPN при выходе из Doze или «зависании» канала",
                                checked = uiState.coreSettings.backgroundWatchdog,
                                onCheckedChange = onBackgroundWatchdogChanged
                            )
                            SettingToggleRow(
                                title = stringResource(R.string.settings_autostart_title),
                                description = stringResource(R.string.settings_autostart_desc),
                                checked = uiState.coreSettings.autoStartOnBoot,
                                onCheckedChange = onAutoStartOnBootChanged
                            )

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = if (batteryUnrestricted) {
                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("battery_optimization_card")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = if (batteryUnrestricted) Icons.Filled.CheckCircle else Icons.Filled.WarningAmber,
                                        contentDescription = null,
                                        tint = if (batteryUnrestricted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = if (batteryUnrestricted) {
                                                "Фоновая работа: без ограничений"
                                            } else {
                                                "Оптимизация батареи ограничивает фон"
                                            },
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = if (batteryUnrestricted) {
                                                "Система не усыпляет и не выгружает VPN-процесс в фоне"
                                            } else {
                                                "Выберите «Не ограничивать» для VbPN, чтобы Android не замедлял и не отключал VPN в фоне"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (!batteryUnrestricted) {
                                        FilledTonalButton(
                                            onClick = { BatteryOptimizationHelper.openBatteryOptimizationSettings(context) },
                                            modifier = Modifier.testTag("open_battery_settings_button")
                                        ) {
                                            Text("Настроить")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. MASQUE Engine Settings Card
            item {
                StaggeredReveal(index = 6) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("masque_core_settings_card"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Настройки ядра MASQUE",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "RFC 9484 CONNECT-IP · HTTP/2 и HTTP/3",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (hasSingBox) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "Ядро для протокола MASQUE",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    SingleChoiceSegmentedButtonRow(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("masque_engine_mode_selector")
                                    ) {
                                        MasqueEngineMode.entries.forEachIndexed { idx, mode ->
                                            SegmentedButton(
                                                selected = uiState.coreSettings.masqueEngineMode == mode,
                                                onClick = { onMasqueEngineModeChanged(mode) },
                                                shape = SegmentedButtonDefaults.itemShape(idx, MasqueEngineMode.entries.size),
                                                modifier = Modifier.testTag("masque_engine_${mode.code}")
                                            ) {
                                                Text(mode.labelRu, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                    Text(
                                        text = when (uiState.coreSettings.masqueEngineMode) {
                                            MasqueEngineMode.BUILTIN ->
                                                "По умолчанию: встроенное ядро MASQUE 2.2 (асинхронный HTTP/2 Extended CONNECT-IP, автопереход на HTTP/1.1 Upgrade, IPv4/IPv6, mTLS)"
                                            MasqueEngineMode.SINGBOX ->
                                                "Маршрутизация через sing-box (masque-client · HTTP/3 QUIC и HTTP/2, требуется sing-box 1.15+)"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }

                            val transports = listOf(
                                TransportMode.AUTO to "Авто",
                                TransportMode.QUIC_H3 to "HTTP/3",
                                TransportMode.TCP_H2 to "HTTP/2"
                            )
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                transports.forEachIndexed { idx, (mode, label) ->
                                    SegmentedButton(
                                        selected = uiState.coreSettings.transportMode == mode,
                                        onClick = { onTransportChanged(mode) },
                                        shape = SegmentedButtonDefaults.itemShape(idx, transports.size)
                                    ) {
                                        Text(label)
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_congestion_title),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                SingleChoiceSegmentedButtonRow {
                                    CongestionControl.entries.forEachIndexed { idx, cc ->
                                        SegmentedButton(
                                            selected = uiState.coreSettings.congestionControl == cc,
                                            onClick = { onCongestionChanged(cc) },
                                            shape = SegmentedButtonDefaults.itemShape(idx, CongestionControl.entries.size)
                                        ) {
                                            Text(cc.label)
                                        }
                                    }
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Интервал Keepalive (HTTP/2 PING)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                val keepaliveOptions = listOf(10, 20, 30, 60)
                                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                    keepaliveOptions.forEachIndexed { idx, sec ->
                                        SegmentedButton(
                                            selected = uiState.coreSettings.masqueKeepaliveSec == sec,
                                            onClick = { onMasqueKeepaliveChanged(sec) },
                                            shape = SegmentedButtonDefaults.itemShape(idx, keepaliveOptions.size)
                                        ) {
                                            Text("${sec}с")
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            SettingToggleRow(
                                title = stringResource(R.string.settings_ech_title),
                                description = stringResource(R.string.settings_ech_desc),
                                checked = uiState.coreSettings.enableEch,
                                onCheckedChange = onEchChanged
                            )
                        }
                    }
                }
            }

            // 3. sing-box Engine Settings Card (shown only when sing-box is bundled)
            if (hasSingBox) {
                item {
                    StaggeredReveal(index = 7) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("singbox_core_settings_card"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Настройки ядра sing-box",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "VLESS, Reality, XHTTP, Hysteria2, TUIC v5, VMess, Trojan, SS",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "Стек TUN-интерфейса",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        SingBoxTunStack.entries.forEachIndexed { idx, stack ->
                                            SegmentedButton(
                                                selected = uiState.coreSettings.singBoxTunStack == stack,
                                                onClick = { onSingBoxTunStackChanged(stack) },
                                                shape = SegmentedButtonDefaults.itemShape(idx, SingBoxTunStack.entries.size),
                                                modifier = Modifier.testTag("singbox_stack_${stack.code}")
                                            ) {
                                                Text(stack.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                    Text(
                                        text = "Рекомендуется gVisor (полный userspace TCP/UDP стек — максимальная совместимость на Android 11–16+)",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "Уровень логирования ядра",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        SingBoxLogLevel.entries.forEachIndexed { idx, level ->
                                            SegmentedButton(
                                                selected = uiState.coreSettings.singBoxLogLevel == level,
                                                onClick = { onSingBoxLogLevelChanged(level) },
                                                shape = SegmentedButtonDefaults.itemShape(idx, SingBoxLogLevel.entries.size),
                                                modifier = Modifier.testTag("singbox_log_${level.code}")
                                            ) {
                                                Text(level.labelRu, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                                SettingToggleRow(
                                    title = "Анализ протоколов (Sniffing)",
                                    description = "Определять домен из TLS/HTTP трафика для корректной маршрутизации и DNS",
                                    checked = uiState.coreSettings.singBoxSniffing,
                                    onCheckedChange = onSingBoxSniffingChanged
                                )
                                SettingToggleRow(
                                    title = "Строгая маршрутизация (strict_route)",
                                    description = "Изолировать трафик внутри TUN; отключите, если возникают проблемы с локальным DNS",
                                    checked = uiState.coreSettings.singBoxStrictRoute,
                                    onCheckedChange = onSingBoxStrictRouteChanged
                                )
                                SettingToggleRow(
                                    title = "Мультиплексирование (h2mux)",
                                    description = "Только для серверов sing-box (TCP/WS); автоматически отключается для Xray, gRPC, H2/XHTTP и VLESS Vision/PQ",
                                    checked = uiState.coreSettings.singBoxMuxEnabled,
                                    onCheckedChange = onSingBoxMuxChanged
                                )
                            }
                        }
                    }
                }
            }

            // 4. AmneziaWG Engine Settings Card (shown when AmneziaWG or sing-box is bundled)
            if (hasAwg) {
                item {
                    StaggeredReveal(index = 8) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("amneziawg_core_settings_card"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Настройки ядра AmneziaWG",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "AmneziaWG 1.0 / 2.0 / 3.x и классический WireGuard",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "PersistentKeepalive (удержание NAT в фоне)",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    val awgKeepaliveOptions = listOf(0 to "Выкл", 15 to "15с", 25 to "25с", 45 to "45с")
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        awgKeepaliveOptions.forEachIndexed { idx, (sec, label) ->
                                            SegmentedButton(
                                                selected = uiState.coreSettings.awgKeepaliveSec == sec,
                                                onClick = { onAwgKeepaliveChanged(sec) },
                                                shape = SegmentedButtonDefaults.itemShape(idx, awgKeepaliveOptions.size),
                                                modifier = Modifier.testTag("awg_keepalive_$sec")
                                            ) {
                                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                                SettingToggleRow(
                                    title = "Переопределять MTU из профиля",
                                    description = "Принудительно применять общий MTU (${uiState.coreSettings.mtu}) вместо значения из .conf",
                                    checked = uiState.coreSettings.awgOverrideProfileMtu,
                                    onCheckedChange = onAwgOverrideMtuChanged
                                )
                                SettingToggleRow(
                                    title = "Переопределять DNS из профиля",
                                    description = "Использовать общие DNS-серверы вместо DNS из файла конфигурации AmneziaWG",
                                    checked = uiState.coreSettings.awgOverrideProfileDns,
                                    onCheckedChange = onAwgOverrideDnsChanged
                                )
                            }
                        }
                    }
                }
            }

            // Config JSON Import / Export Card
            item {
                StaggeredReveal(index = 4) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onImportJsonConfig,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("import_json_file_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_import_config))
                        }

                        OutlinedButton(
                            onClick = onExportJsonConfig,
                            enabled = uiState.activeProfile != null,
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("export_json_file_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_export_config))
                        }
                    }
                }
            }
        }
    }

}

@Composable
private fun CoreVersionsStatusCard(
    coreVersionsState: CoreVersionsState,
    bundledCoreNames: List<String>,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeNames = when (coreVersionsState) {
        is CoreVersionsState.Loaded -> coreVersionsState.statuses.map { it.name.substringBefore(" (") }
        else -> bundledCoreNames
    }.distinct()
    val subtitle = if (activeNames.isNotEmpty()) {
        "${activeNames.joinToString(", ")} (только статус актуальности)"
    } else {
        "Активные ядра (только статус актуальности)"
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("core_versions_status_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.large
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Версии ядер",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = coreVersionsState !is CoreVersionsState.Loading,
                    modifier = Modifier.testTag("refresh_core_versions_button")
                ) {
                    if (coreVersionsState is CoreVersionsState.Loading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Проверить версии ядер",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            AnimatedContent(
                targetState = coreVersionsState,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "core_versions_content"
            ) { state ->
                when (state) {
                    is CoreVersionsState.Loaded -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.statuses.forEach { item ->
                                CoreVersionStatusRow(status = item)
                            }
                        }
                    }
                    is CoreVersionsState.Loading -> {
                        Text(
                            text = "Проверка версий…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    CoreVersionsState.Idle -> {
                        Text(
                            text = "Нажмите обновление, чтобы проверить актуальность ядер.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CoreVersionStatusRow(status: CoreVersionStatus) {
    val isOutdated = status.freshness == CoreFreshness.OUTDATED
    val bgColor = when (status.freshness) {
        CoreFreshness.OUTDATED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        CoreFreshness.UP_TO_DATE -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        CoreFreshness.NOT_BUNDLED, CoreFreshness.UNKNOWN -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    }
    val statusBadgeText = when (status.freshness) {
        CoreFreshness.UP_TO_DATE -> "Актуально"
        CoreFreshness.OUTDATED -> "Ядро устарело"
        CoreFreshness.NOT_BUNDLED -> "Не подключено"
        CoreFreshness.UNKNOWN -> "Нет данных"
    }
    val statusTint = when (status.freshness) {
        CoreFreshness.UP_TO_DATE -> MaterialTheme.colorScheme.primary
        CoreFreshness.OUTDATED -> MaterialTheme.colorScheme.error
        CoreFreshness.NOT_BUNDLED, CoreFreshness.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = bgColor,
        border = if (isOutdated) BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("core_version_row_${status.coreId}")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = when (status.freshness) {
                    CoreFreshness.UP_TO_DATE -> Icons.Filled.CheckCircle
                    CoreFreshness.OUTDATED -> Icons.Filled.WarningAmber
                    CoreFreshness.NOT_BUNDLED, CoreFreshness.UNKNOWN -> Icons.Filled.Info
                },
                contentDescription = statusBadgeText,
                tint = statusTint,
                modifier = Modifier.size(18.dp)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = status.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val versionLine = buildString {
                    append(status.sourceLabel)
                    append(" · ")
                    append(status.installedVersion)
                    if (!status.latestVersion.isNullOrBlank()) {
                        append(" (последняя: ")
                        append(status.latestVersion)
                        append(")")
                    }
                }
                Text(
                    text = versionLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = statusBadgeText,
                style = MaterialTheme.typography.labelSmall,
                color = statusTint
            )
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
