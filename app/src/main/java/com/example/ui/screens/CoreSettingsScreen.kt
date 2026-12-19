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
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.model.CongestionControl
import com.example.data.model.CoreBackendMode
import com.example.data.model.ThemeMode
import com.example.data.model.TransportMode
import com.example.ui.CoreReleaseState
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
    coreReleaseState: CoreReleaseState,
    appUpdateState: AppUpdateState,
    onThemeModeChanged: (ThemeMode) -> Unit,
    onLanguageChanged: (AppLanguage) -> Unit,
    onCoreBackendChanged: (CoreBackendMode) -> Unit,
    onCheckCoreUpdates: (String) -> Unit,
    onCheckAppUpdates: () -> Unit,
    onUpdateUpstreamRepo: (String) -> Unit,
    onTransportChanged: (TransportMode) -> Unit,
    onMtuChanged: (Int) -> Unit,
    onCongestionChanged: (CongestionControl) -> Unit,
    onDnsSaved: (String) -> Unit,
    onEchChanged: (Boolean) -> Unit,
    onIpv6Changed: (Boolean) -> Unit,
    onAutoReconnectChanged: (Boolean) -> Unit,
    onAutoStartOnBootChanged: (Boolean) -> Unit,
    onExportJsonConfig: () -> Unit,
    onImportJsonConfig: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var repoText by remember(uiState.coreSettings.upstreamCoreRepo) {
        mutableStateOf(uiState.coreSettings.upstreamCoreRepo)
    }
    var dnsText by remember(uiState.coreSettings.dnsServers) {
        mutableStateOf(uiState.coreSettings.dnsServers)
    }
    var mtuSlider by remember(uiState.coreSettings.mtu) {
        mutableFloatStateOf(uiState.coreSettings.mtu.toFloat())
    }
    var showUpgradeGuide by remember { mutableStateOf(false) }

    // Automatically check GitHub Releases once when the Core screen is opened
    LaunchedEffect(uiState.coreSettings.upstreamCoreRepo) {
        if (coreReleaseState is CoreReleaseState.Idle && uiState.coreSettings.upstreamCoreRepo.isNotBlank()) {
            onCheckCoreUpdates(uiState.coreSettings.upstreamCoreRepo)
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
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

            // Updatable MASQUE Core Engine Card
            item {
                StaggeredReveal(index = 2) {
                    val info = uiState.coreEngineInfo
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
                                text = "Активное ядро туннеля",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            SingleChoiceSegmentedButtonRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("core_backend_selector")
                            ) {
                                CoreBackendMode.entries.forEachIndexed { idx, mode ->
                                    val enabled = mode != CoreBackendMode.GOMOBILE_AAR || info.isExternalGomobileAar
                                    SegmentedButton(
                                        selected = uiState.coreSettings.coreBackendMode == mode,
                                        onClick = { onCoreBackendChanged(mode) },
                                        enabled = enabled,
                                        shape = SegmentedButtonDefaults.itemShape(idx, CoreBackendMode.entries.size),
                                        modifier = Modifier.testTag("core_backend_${mode.code}")
                                    ) {
                                        Text(mode.labelRu, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Text(
                                text = uiState.coreSettings.coreBackendMode.descriptionRu,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        OutlinedTextField(
                            value = repoText,
                            onValueChange = { repoText = it },
                            label = { Text(stringResource(R.string.core_repo_label)) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("core_repo_input")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    onUpdateUpstreamRepo(repoText)
                                    onCheckCoreUpdates(repoText)
                                },
                                enabled = coreReleaseState !is CoreReleaseState.Loading && repoText.isNotBlank(),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("check_core_updates_button"),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                if (coreReleaseState is CoreReleaseState.Loading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.SystemUpdateAlt,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.core_check_updates),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = { showUpgradeGuide = true },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("core_upgrade_guide_button"),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Text("masque.aar")
                            }
                        }

                        // Upstream GitHub Release Status
                        AnimatedContent(
                            targetState = coreReleaseState,
                            transitionSpec = { fadeIn() togetherWith fadeOut() },
                            label = "core_release_state"
                        ) { state ->
                            when (state) {
                                is CoreReleaseState.Loaded -> {
                                    val rel = state.info
                                    val containerColor = if (rel.isOutdated) {
                                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                                    }
                                    val contentColor = if (rel.isOutdated) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    }
                                    Surface(
                                        shape = MaterialTheme.shapes.medium,
                                        color = containerColor,
                                        border = if (rel.isOutdated) {
                                            BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                                        } else null,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("core_release_status_card")
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (rel.isOutdated) Icons.Filled.WarningAmber else Icons.Filled.CheckCircle,
                                                    contentDescription = null,
                                                    tint = if (rel.isOutdated) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Text(
                                                    text = if (rel.isOutdated) {
                                                        "Ядро masque.aar устарело (${rel.bundledVersion} → ${rel.tagName})"
                                                    } else {
                                                        "Ядро актуально (${rel.bundledVersion} · релиз ${rel.tagName})"
                                                    },
                                                    style = MaterialTheme.typography.titleSmall,
                                                    color = contentColor
                                                )
                                            }
                                            Text(
                                                text = "${rel.repo}${if (rel.publishedAt.isNotBlank()) " · ${rel.publishedAt}" else ""}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = contentColor.copy(alpha = 0.8f)
                                            )
                                            Text(
                                                text = rel.changelogSummary,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = contentColor
                                            )
                                            rel.aarAssetName?.let { asset ->
                                                Text(
                                                    text = "Артефакт ядра: $asset",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            TextButton(
                                                onClick = {
                                                    runCatching {
                                                        context.startActivity(
                                                            Intent(Intent.ACTION_VIEW, Uri.parse(rel.htmlUrl))
                                                        )
                                                    }
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(stringResource(R.string.core_open_release))
                                            }
                                        }
                                    }
                                }
                                is CoreReleaseState.Error -> {
                                    Text(
                                        text = state.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                                else -> Unit
                            }
                        }
                    }
                }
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

            // Transport & Protocol Settings Card
            item {
                StaggeredReveal(index = 5) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = MaterialTheme.shapes.large
                    ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_transport_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )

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

                        // Congestion Control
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
                            title = stringResource(R.string.settings_ech_title),
                            description = stringResource(R.string.settings_ech_desc),
                            checked = uiState.coreSettings.enableEch,
                            onCheckedChange = onEchChanged
                        )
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
                            title = stringResource(R.string.settings_autostart_title),
                            description = stringResource(R.string.settings_autostart_desc),
                            checked = uiState.coreSettings.autoStartOnBoot,
                            onCheckedChange = onAutoStartOnBootChanged
                        )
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

    if (showUpgradeGuide) {
        AlertDialog(
            onDismissRequest = { showUpgradeGuide = false },
            title = { Text(stringResource(R.string.core_upgrade_guide)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Приложение автоматически проверяет новые релизы ядра на GitHub, однако политика безопасности Android 14+ и Google Play запрещает динамическую загрузку и исполнение нативных библиотек (.aar/.so) в обход установки APK.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Чтобы обновить встроенный masque.aar из github.com/Next1971/masque-vpn:",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "1. Соберите новый masque.aar из репозитория Next1971/masque-vpn:\n   gomobile bind -target=android -o masque.aar ./mobile\n" +
                            "2. Поместите masque.aar в app/libs/ и обновите BUNDLED_CORE_VERSION в app/build.gradle.kts.\n" +
                            "3. Пересоберите APK — приложение автоматически снимет предупреждение об устаревании ядра.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showUpgradeGuide = false }) {
                    Text("Понятно")
                }
            }
        )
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
