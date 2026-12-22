package com.example.ui.screens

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.MasqueProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.IntervalSource
import com.example.data.model.TransportMode
import com.example.data.model.VpnProtocol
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
    var showUnifiedAddDialog by remember { mutableStateOf(false) }
    var editingSubscription by remember { mutableStateOf<SubscriptionEntity?>(null) }
    var inspectingProfile by remember { mutableStateOf<MasqueProfileEntity?>(null) }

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

            // Unified Smart Add Button (Subscription URL or Direct Config/Key)
            item {
                StaggeredReveal(index = 1) {
                    Button(
                        onClick = { showUnifiedAddDialog = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("add_unified_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Добавить подписку или конфиг")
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
                                    text = "Вставьте ссылку подписки (/sub/ или /json/) либо отдельный ключ MASQUE, VLESS, VMess, Trojan, Shadowsocks, Hysteria2, TUIC, WireGuard или AmneziaWG — приложение само распознает формат.",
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

            // Server Nodes Section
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

    if (showUnifiedAddDialog) {
        UnifiedAddDialog(
            isLoading = uiState.isAddingSubscription,
            onDismiss = { showUnifiedAddDialog = false },
            onAddSubscription = { url, name, fallbackMin ->
                onAddSubscription(url, name, fallbackMin)
                showUnifiedAddDialog = false
            },
            onImportConfig = { raw ->
                onImportManualConfig(raw)
                showUnifiedAddDialog = false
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
            supportedCores = uiState.supportedCores,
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
    val expireDateFmt = remember { SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()) }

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
                            text = "До ${expireDateFmt.format(Date(exp * 1000L))}",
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

@OptIn(ExperimentalLayoutApi::class)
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
                    contentDescription = if (selected) "Выбранный узел" else "VPN-узел",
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
                val subtitleTransport = if (profile.vpnProtocol == VpnProtocol.MASQUE) {
                    TransportMode.fromCode(profile.transport).shortLabel
                } else {
                    profile.transport.ifBlank { profile.vpnProtocol.shortBadge }
                }
                Text(
                    text = "${profile.serverHost}:${profile.serverPort} · $subtitleTransport",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    ProtocolBadge(profile.vpnProtocol.shortBadge)
                    if (profile.alpn.isNotBlank()) {
                        MiniBadge("ALPN ${profile.alpn}")
                    }
                    if (profile.hasBasicAuth && profile.vpnProtocol == VpnProtocol.MASQUE) {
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
private fun ProtocolBadge(label: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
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

private fun formatGb(bytes: Long): String = "%.2f ГБ".format(bytes / 1_073_741_824.0)
