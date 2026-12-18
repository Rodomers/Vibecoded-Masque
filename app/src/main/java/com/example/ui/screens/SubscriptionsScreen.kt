package com.example.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.example.data.local.MasqueProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.IntervalSource
import com.example.data.model.TransportMode
import com.example.ui.MasqueUiState
import com.example.ui.components.AnimatedIconSwap
import com.example.ui.components.StaggeredReveal
import com.example.ui.components.pressScale
import com.example.ui.formatInterval
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SubscriptionsScreen(
    uiState: MasqueUiState,
    onAddSubscription: (url: String, name: String, fallbackMinutes: Int) -> Unit,
    onSyncSubscription: (Long) -> Unit,
    onSyncAll: () -> Unit,
    onUpdateSubscriptionSchedule: (SubscriptionEntity, Boolean, Boolean, Int) -> Unit,
    onDeleteSubscription: (Long) -> Unit,
    onImportManualConfig: (String) -> Unit,
    onSelectProfile: (MasqueProfileEntity) -> Unit,
    onProbeLatency: (MasqueProfileEntity) -> Unit,
    onDeleteProfile: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    var showAddSubDialog by remember { mutableStateOf(false) }
    var showManualImportDialog by remember { mutableStateOf(false) }
    var editingSubscription by remember { mutableStateOf<SubscriptionEntity?>(null) }
    var inspectingProfile by remember { mutableStateOf<MasqueProfileEntity?>(null) }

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
            // Header
            item {
                StaggeredReveal(index = 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.subscriptions_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        if (uiState.subscriptions.isNotEmpty()) {
                            IconButton(
                                onClick = onSyncAll,
                                modifier = Modifier.testTag("sync_all_subscriptions_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = stringResource(R.string.action_sync_all),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }

            // Action Buttons Row
            item {
                StaggeredReveal(index = 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { showAddSubDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("add_subscription_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Link,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.action_add_subscription))
                        }

                        FilledTonalButton(
                            onClick = { showManualImportDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                                .testTag("add_manual_profile_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.action_add_manual_profile))
                        }
                    }
                }
            }

            // Empty State
            if (uiState.subscriptions.isEmpty() && uiState.profiles.isEmpty()) {
                item {
                    StaggeredReveal(index = 2) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(60.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Filled.CloudSync,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(30.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(14.dp))
                                Text(
                                    text = stringResource(R.string.empty_subscriptions_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.empty_subscriptions_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Subscriptions List
            if (uiState.subscriptions.isNotEmpty()) {
                items(uiState.subscriptions, key = { "sub_${it.id}" }) { sub ->
                    SubscriptionCard(
                        subscription = sub,
                        isSyncing = uiState.isSyncingSubscriptionIds.contains(sub.id),
                        onSync = { onSyncSubscription(sub.id) },
                        onEditSchedule = { editingSubscription = sub },
                        onDelete = { onDeleteSubscription(sub.id) },
                        modifier = Modifier.animateItem()
                    )
                }
            }

            // MASQUE Server Nodes Section
            if (uiState.profiles.isNotEmpty()) {
                item {
                    StaggeredReveal(index = 2) {
                        Text(
                            text = stringResource(R.string.nodes_section_title, uiState.profiles.size),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }

                items(uiState.profiles, key = { "prof_${it.id}" }) { profile ->
                    val isSelected = uiState.activeProfile?.id == profile.id
                    val isPinging = uiState.pingingProfileIds.contains(profile.id)
                    ProfileNodeCard(
                        profile = profile,
                        isSelected = isSelected,
                        isPinging = isPinging,
                        onSelect = { onSelectProfile(profile) },
                        onPing = { onProbeLatency(profile) },
                        onInspect = { inspectingProfile = profile },
                        onDelete = if (profile.subscriptionId == null) {
                            { onDeleteProfile(profile.id) }
                        } else null,
                        modifier = Modifier.animateItem()
                    )
                }
            }
        }
    }

    if (showAddSubDialog) {
        AddSubscriptionDialog(
            isLoading = uiState.isAddingSubscription,
            onDismiss = { showAddSubDialog = false },
            onConfirm = { url, name, fallbackMin ->
                onAddSubscription(url, name, fallbackMin)
                showAddSubDialog = false
            }
        )
    }

    if (showManualImportDialog) {
        ManualProfileImportDialog(
            onDismiss = { showManualImportDialog = false },
            onImport = { raw ->
                onImportManualConfig(raw)
                showManualImportDialog = false
            }
        )
    }

    editingSubscription?.let { sub ->
        SubscriptionScheduleDialog(
            subscription = sub,
            onDismiss = { editingSubscription = null },
            onSave = { enabled, overrideServer, fallbackMin ->
                onUpdateSubscriptionSchedule(sub, enabled, overrideServer, fallbackMin)
                editingSubscription = null
            }
        )
    }

    inspectingProfile?.let { profile ->
        ProfileDetailsDialog(
            profile = profile,
            onDismiss = { inspectingProfile = null }
        )
    }
}

@Composable
private fun SubscriptionCard(
    subscription: SubscriptionEntity,
    isSyncing: Boolean,
    onSync: () -> Unit,
    onEditSchedule: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hostMasked = remember(subscription.url) {
        runCatching {
            val u = URI(subscription.url)
            val portPart = if (u.port > 0) ":${u.port}" else ""
            "${u.host}$portPart/…"
        }.getOrDefault("https://…")
    }
    val intervalSourceLabel = when (IntervalSource.fromCode(subscription.intervalSource)) {
        IntervalSource.HTTP_HEADER -> stringResource(R.string.interval_source_header)
        IntervalSource.URL_PARAM -> stringResource(R.string.interval_source_url)
        IntervalSource.PAYLOAD_META -> stringResource(R.string.interval_source_body)
        IntervalSource.MANUAL_FALLBACK -> stringResource(R.string.interval_source_manual)
    }
    val dateFmt = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow))
            .testTag("subscription_card_${subscription.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = subscription.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = hostMasked,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = onSync,
                    enabled = !isSyncing,
                    modifier = Modifier.testTag("sync_sub_${subscription.id}")
                ) {
                    if (isSyncing) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.action_sync_now),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                IconButton(onClick = onEditSchedule) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = "Расписание автообновления",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = stringResource(R.string.action_delete),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Interval metadata chip row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (subscription.autoUpdateEnabled) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Schedule,
                            contentDescription = null,
                            tint = if (subscription.autoUpdateEnabled) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (subscription.autoUpdateEnabled) {
                                "Каждые ${formatInterval(subscription.effectiveIntervalMinutes())}"
                            } else {
                                "Автообн. выкл"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (subscription.autoUpdateEnabled) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = if (subscription.overrideServerInterval) "Задано вручную" else intervalSourceLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }

            // Traffic quota progress bar from subscription-userinfo header if provided
            val total = subscription.totalBytes
            if (total != null && total > 0L) {
                val used = (subscription.uploadBytes ?: 0L) + (subscription.downloadBytes ?: 0L)
                val targetProgress = (used.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                val animatedProgress by animateFloatAsState(
                    targetValue = targetProgress,
                    animationSpec = tween(420),
                    label = "quota_progress"
                )
                Spacer(modifier = Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Трафик: ${formatGb(used)} / ${formatGb(total)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    subscription.expireEpochSeconds?.takeIf { it > 0L }?.let { exp ->
                        Text(
                            text = "До ${SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(exp * 1000L))}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            val lastUpdateText = if (subscription.lastUpdatedMs > 0L) {
                "Обновлено: ${dateFmt.format(Date(subscription.lastUpdatedMs))}"
            } else {
                subscription.lastSyncStatus
            }
            val nextUpdateText = if (subscription.autoUpdateEnabled && subscription.nextScheduledUpdateMs > 0L) {
                " · след.: ${dateFmt.format(Date(subscription.nextScheduledUpdateMs))}"
            } else ""
            Text(
                text = "$lastUpdateText$nextUpdateText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (!subscription.lastSyncError.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subscription.lastSyncError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun ProfileNodeCard(
    profile: MasqueProfileEntity,
    isSelected: Boolean,
    isPinging: Boolean,
    onSelect: () -> Unit,
    onPing: () -> Unit,
    onInspect: () -> Unit,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor by animateColorAsState(
        targetValue = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.30f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        animationSpec = tween(220),
        label = "node_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        animationSpec = tween(220),
        label = "node_border"
    )

    Card(
        modifier = modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.98f)
            .testTag("profile_node_${profile.id}"),
        colors = CardDefaults.cardColors(containerColor = bgColor),
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = borderColor
        ),
        shape = MaterialTheme.shapes.medium
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = interactionSource,
                    indication = ripple(),
                    onClick = onSelect
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AnimatedIconSwap(targetState = isSelected, label = "node_select_icon") { selected ->
                Icon(
                    imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Filled.Key,
                    contentDescription = if (selected) "Выбранный узел" else "Узел MASQUE",
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${profile.serverHost}:${profile.serverPort} · ${TransportMode.fromCode(profile.transport).shortLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    if (profile.alpn.isNotBlank()) {
                        MiniBadge("ALPN ${profile.alpn}")
                    }
                    if (profile.hasBasicAuth) {
                        MiniBadge("Auth")
                    }
                    if (profile.hasMtlsCredentials) {
                        MiniBadge("mTLS")
                    }
                    if (profile.hasEchConfig) {
                        MiniBadge("ECH")
                    }
                    MiniBadge("MTU ${profile.mtu}")
                }
            }

            IconButton(onClick = onPing) {
                if (isPinging) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Filled.Speed,
                            contentDescription = "Проверить пинг",
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = profile.lastPingMs?.let { "${it}ms" } ?: "—",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }

            IconButton(onClick = onInspect) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = "Детали узла",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }

            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = stringResource(R.string.action_delete),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniBadge(label: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun AddSubscriptionDialog(
    isLoading: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (url: String, name: String, fallbackMinutes: Int) -> Unit
) {
    val context = LocalContext.current
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var fallbackMinutesText by remember { mutableStateOf("360") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subscription_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.subscription_interval_info),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.subscription_url_label)) },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                if (clip.isNotBlank()) url = clip.trim()
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ContentPaste,
                                contentDescription = stringResource(R.string.action_paste_clipboard)
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subscription_url_input")
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.subscription_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = fallbackMinutesText,
                    onValueChange = { fallbackMinutesText = it.filter(Char::isDigit) },
                    label = { Text(stringResource(R.string.subscription_fallback_interval_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val fallbackMin = (fallbackMinutesText.toIntOrNull() ?: 360).coerceIn(15, 10080)
                    onConfirm(url.trim(), name.trim(), fallbackMin)
                },
                enabled = url.isNotBlank() && !isLoading,
                modifier = Modifier.testTag("confirm_add_subscription_button")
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

@Composable
private fun ManualProfileImportDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit
) {
    val context = LocalContext.current
    var rawText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.manual_profile_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = rawText,
                    onValueChange = { rawText = it },
                    label = { Text(stringResource(R.string.manual_profile_input_label)) },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("manual_profile_input")
                )
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                        if (clip.isNotBlank()) rawText = clip.trim()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_paste_clipboard))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onImport(rawText) },
                enabled = rawText.isNotBlank(),
                modifier = Modifier.testTag("confirm_manual_import_button")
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

@Composable
private fun SubscriptionScheduleDialog(
    subscription: SubscriptionEntity,
    onDismiss: () -> Unit,
    onSave: (autoEnabled: Boolean, overrideServer: Boolean, fallbackMinutes: Int) -> Unit
) {
    var autoEnabled by remember { mutableStateOf(subscription.autoUpdateEnabled) }
    var overrideServer by remember { mutableStateOf(subscription.overrideServerInterval) }
    var minutesText by remember { mutableStateOf(subscription.fallbackIntervalMinutes.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Расписание подписки") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val serverInt = subscription.serverIntervalMinutes
                Text(
                    text = if (serverInt != null) {
                        "Интервал из самой подписки: ${formatInterval(serverInt)}"
                    } else {
                        "Сервер подписки не передал заголовок интервала — используется запасной интервал."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Автообновление в фоне", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = autoEnabled, onCheckedChange = { autoEnabled = it })
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Переопределить интервал сервера", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = overrideServer, onCheckedChange = { overrideServer = it })
                }

                OutlinedTextField(
                    value = minutesText,
                    onValueChange = { minutesText = it.filter(Char::isDigit) },
                    label = { Text("Интервал (мин, от 15)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val mins = (minutesText.toIntOrNull() ?: 360).coerceIn(15, 10080)
                    onSave(autoEnabled, overrideServer, mins)
                }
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

@Composable
private fun ProfileDetailsDialog(
    profile: MasqueProfileEntity,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Lock, contentDescription = null) },
        title = { Text(profile.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DetailRow("Сервер", "${profile.serverHost}:${profile.serverPort}")
                DetailRow("SNI", profile.sni.ifBlank { profile.serverHost })
                DetailRow("CONNECT-IP путь", profile.connectIpPath)
                DetailRow("Транспорт", TransportMode.fromCode(profile.transport).labelRu)
                if (profile.alpn.isNotBlank()) DetailRow("ALPN", profile.alpn)
                DetailRow("IPv4 туннеля", profile.clientIpv4)
                if (profile.clientIpv6.isNotBlank()) DetailRow("IPv6", profile.clientIpv6)
                DetailRow("MTU", profile.mtu.toString())
                DetailRow("DNS", profile.dnsServers)
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                if (profile.hasBasicAuth) {
                    DetailRow("Авторизация", "${profile.authUsername} · пароль скрыт")
                } else {
                    DetailRow("Токен / ключ", if (profile.hasKeyMaterial) "Задан (защищён)" else "Нет")
                }
                DetailRow("mTLS сертификат", if (profile.hasMtlsCredentials) "Загружен (скрыт)" else "Нет")
                DetailRow("ECH", if (profile.hasEchConfig) "Настроен" else "Нет")
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        }
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun formatGb(bytes: Long): String = "%.2f ГБ".format(bytes / 1_073_741_824.0)
