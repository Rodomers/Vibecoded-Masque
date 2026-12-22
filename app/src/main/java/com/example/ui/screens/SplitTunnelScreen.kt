package com.example.ui.screens

import android.graphics.drawable.Drawable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.example.R
import com.example.data.model.InstalledAppInfo
import com.example.data.model.SplitTunnelMode
import com.example.ui.MasqueUiState
import com.example.ui.components.AnimatedStatusText
import com.example.ui.components.SmoothExpandVisibility
import com.example.ui.components.StaggeredReveal
import com.example.ui.components.pressScale

@Composable
fun SplitTunnelScreen(
    uiState: MasqueUiState,
    installedApps: List<InstalledAppInfo>,
    isLoadingApps: Boolean,
    onModeChanged: (SplitTunnelMode) -> Unit,
    onToggleApp: (packageName: String, label: String, selected: Boolean) -> Unit,
    onAddCustomPackage: (String) -> Unit,
    onImportAppListText: (rawText: String, replaceExisting: Boolean) -> Unit,
    onImportAppListFile: (replaceExisting: Boolean) -> Unit,
    onExportAppListText: (asJson: Boolean) -> String,
    onExportAppListFile: (asJson: Boolean) -> Unit,
    onShowMessage: (String) -> Unit,
    onClearSelection: () -> Unit,
    onReconnectVpn: () -> Unit,
    onReloadApps: () -> Unit,
    modifier: Modifier = Modifier
) {
    var searchQuery by remember { mutableStateOf("") }
    var showSelectedOnly by remember { mutableStateOf(false) }
    var showCustomPkgDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showGuideDialog by remember { mutableStateOf(false) }

    val selectedSet by remember(uiState.selectedSplitApps) {
        derivedStateOf { uiState.selectedSplitApps.map { it.packageName }.toSet() }
    }

    // Merge installed launcher apps with any manually added custom package names
    val mergedApps by remember(installedApps, uiState.selectedSplitApps, searchQuery, showSelectedOnly) {
        derivedStateOf {
            val byPkg = LinkedHashMap<String, InstalledAppInfo>()
            installedApps.forEach { byPkg[it.packageName] = it }
            uiState.selectedSplitApps.forEach { saved ->
                if (!byPkg.containsKey(saved.packageName)) {
                    byPkg[saved.packageName] = InstalledAppInfo(
                        packageName = saved.packageName,
                        appName = saved.appLabel,
                        isSystemApp = false,
                        icon = null
                    )
                }
            }
            val q = searchQuery.trim().lowercase()
            byPkg.values
                .filter { app ->
                    (!showSelectedOnly || selectedSet.contains(app.packageName)) &&
                        (q.isEmpty() || app.appName.lowercase().contains(q) || app.packageName.lowercase().contains(q))
                }
                .sortedWith(
                    compareByDescending<InstalledAppInfo> { selectedSet.contains(it.packageName) }
                        .thenBy { it.appName.lowercase() }
                )
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            StaggeredReveal(index = 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.split_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Row {
                        IconButton(
                            onClick = { showGuideDialog = true },
                            modifier = Modifier.testTag("split_guide_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.HelpOutline,
                                contentDescription = "Инструкция по импорту и экспорту списков",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = { showCustomPkgDialog = true },
                            modifier = Modifier.testTag("add_custom_package_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = stringResource(R.string.split_add_custom_pkg),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        IconButton(onClick = onReloadApps) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Обновить список приложений",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Reconnect Banner when rules changed during active VPN session
            SmoothExpandVisibility(visible = uiState.splitDirtyWhileConnected) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.split_reconnect_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onReconnectVpn,
                            modifier = Modifier.testTag("split_reconnect_button")
                        ) {
                            Text(
                                text = stringResource(R.string.split_reconnect_action),
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                }
            }

            // Split Tunnel Mode Segmented Control
            StaggeredReveal(index = 1) {
                val modes = listOf(
                    SplitTunnelMode.ALL to stringResource(R.string.split_mode_all),
                    SplitTunnelMode.BYPASS to stringResource(R.string.split_mode_bypass),
                    SplitTunnelMode.INCLUDE to stringResource(R.string.split_mode_include)
                )
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("split_mode_selector")
                ) {
                    modes.forEachIndexed { index, (mode, label) ->
                        SegmentedButton(
                            selected = uiState.splitTunnelMode == mode,
                            onClick = { onModeChanged(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                            modifier = Modifier.testTag("split_mode_${mode.code}")
                        ) {
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            // Mode explanation
            val modeHelp = when (uiState.splitTunnelMode) {
                SplitTunnelMode.ALL -> "Весь трафик устройства идёт через MASQUE-туннель (кроме самого клиента)."
                SplitTunnelMode.BYPASS -> "Отмеченные приложения (${selectedSet.size}) пойдут напрямую в обход VPN."
                SplitTunnelMode.INCLUDE -> "Только отмеченные приложения (${selectedSet.size}) будут использовать VPN."
            }
            AnimatedStatusText(targetState = modeHelp, label = "split_mode_help") { help ->
                Text(
                    text = help,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Import / Export / Instructions Row (v2rayNG, Happ, Incy, Hiddify, NekoBox)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { showImportDialog = true },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("split_open_import_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Импорт", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }

                OutlinedButton(
                    onClick = { showExportDialog = true },
                    enabled = selectedSet.isNotEmpty(),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("split_open_export_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Экспорт", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            // Search & Filter Row
            StaggeredReveal(index = 2) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.split_search_hint)) },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Filled.Clear, contentDescription = "Очистить поиск")
                                }
                            }
                        },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("split_search_input")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = !showSelectedOnly,
                            onClick = { showSelectedOnly = false },
                            label = { Text("${stringResource(R.string.split_filter_all)} (${installedApps.size})") }
                        )
                        FilterChip(
                            selected = showSelectedOnly,
                            onClick = { showSelectedOnly = true },
                            label = { Text("${stringResource(R.string.split_filter_selected)} (${selectedSet.size})") }
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        if (selectedSet.isNotEmpty()) {
                            TextButton(onClick = onClearSelection) {
                                Text(stringResource(R.string.split_reset))
                            }
                        }
                    }
                }
            }

            // Apps List
            if (isLoadingApps && mergedApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else {
                val floatingNavBottom = com.example.ui.components.LocalFloatingNavBottomPadding.current
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = 16.dp + floatingNavBottom),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(mergedApps, key = { it.packageName }) { app ->
                        val isSelected = selectedSet.contains(app.packageName)
                        val enabled = uiState.splitTunnelMode != SplitTunnelMode.ALL
                        SplitAppRow(
                            app = app,
                            isSelected = isSelected,
                            selectionActive = enabled,
                            onToggle = { checked ->
                                onToggleApp(app.packageName, app.appName, checked)
                            },
                            modifier = Modifier.animateItem()
                        )
                    }
                }
            }
        }
    }

    if (showCustomPkgDialog) {
        AddCustomPackageDialog(
            onDismiss = { showCustomPkgDialog = false },
            onAdd = { pkg ->
                onAddCustomPackage(pkg)
                showCustomPkgDialog = false
            }
        )
    }

    if (showImportDialog) {
        ImportSplitAppsDialog(
            onDismiss = { showImportDialog = false },
            onImportText = onImportAppListText,
            onPickFile = onImportAppListFile
        )
    }

    if (showExportDialog) {
        ExportSplitAppsDialog(
            selectedCount = selectedSet.size,
            exportProvider = onExportAppListText,
            onDismiss = { showExportDialog = false },
            onCopiedMessage = onShowMessage,
            onSaveToFile = onExportAppListFile
        )
    }

    if (showGuideDialog) {
        SplitTunnelGuideDialog(onDismiss = { showGuideDialog = false })
    }
}

@Composable
private fun SplitAppRow(
    app: InstalledAppInfo,
    isSelected: Boolean,
    selectionActive: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor by animateColorAsState(
        targetValue = if (isSelected && selectionActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        animationSpec = tween(200),
        label = "split_row_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isSelected && selectionActive) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.outlineVariant
        },
        animationSpec = tween(200),
        label = "split_row_border"
    )

    Card(
        modifier = modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.985f),
        colors = CardDefaults.cardColors(containerColor = bgColor),
        border = BorderStroke(1.dp, borderColor),
        shape = MaterialTheme.shapes.medium
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    enabled = selectionActive,
                    interactionSource = interactionSource,
                    indication = ripple()
                ) { onToggle(!isSelected) }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppIconThumbnail(drawable = app.icon, contentDescription = app.appName)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.appName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Checkbox(
                checked = isSelected,
                onCheckedChange = if (selectionActive) onToggle else null,
                enabled = selectionActive
            )
        }
    }
}

@Composable
private fun AppIconThumbnail(drawable: Drawable?, contentDescription: String) {
    val bitmap = remember(drawable) {
        runCatching { drawable?.toBitmap(width = 84, height = 84)?.asImageBitmap() }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            modifier = Modifier.size(38.dp)
        )
    } else {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(38.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.Android,
                    contentDescription = contentDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@Composable
private fun AddCustomPackageDialog(
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit
) {
    var packageInput by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.split_add_custom_pkg)) },
        text = {
            OutlinedTextField(
                value = packageInput,
                onValueChange = { packageInput = it },
                label = { Text("Имя пакета (com.example.app)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onAdd(packageInput.trim()) },
                enabled = packageInput.isNotBlank()
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
