package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.model.LogLevel
import com.example.data.model.SplitTunnelMode
import com.example.data.model.TransportMode
import com.example.data.model.VpnConnectionState
import com.example.ui.MasqueUiState
import com.example.ui.formatInterval
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TunnelScreen(
    uiState: MasqueUiState,
    onToggleConnection: () -> Unit,
    onOpenSubscriptions: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onOpenCoreSettings: () -> Unit,
    onProbeActiveProfile: () -> Unit,
    onSyncAllSubscriptions: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var logsExpanded by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(uiState.connectionState) {
        while (uiState.connectionState == VpnConnectionState.CONNECTED) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    val accentColor by animateColorAsState(
        targetValue = when (uiState.connectionState) {
            VpnConnectionState.CONNECTED -> MaterialTheme.colorScheme.primary
            VpnConnectionState.CONNECTING, VpnConnectionState.DISCONNECTING -> MaterialTheme.colorScheme.tertiary
            VpnConnectionState.ERROR -> MaterialTheme.colorScheme.error
            VpnConnectionState.DISCONNECTED -> MaterialTheme.colorScheme.outline
        },
        label = "tunnel_accent"
    )

    val statusText = when (uiState.connectionState) {
        VpnConnectionState.DISCONNECTED -> stringResource(R.string.status_disconnected)
        VpnConnectionState.CONNECTING -> stringResource(R.string.status_connecting)
        VpnConnectionState.CONNECTED -> stringResource(R.string.status_connected)
        VpnConnectionState.DISCONNECTING -> stringResource(R.string.status_disconnecting)
        VpnConnectionState.ERROR -> stringResource(R.string.status_error)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        accentColor.copy(alpha = 0.14f),
                        MaterialTheme.colorScheme.background
                    ),
                    center = Offset(500f, 360f),
                    radius = 900f
                )
            ),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top Brand & Engine Pill
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "RFC 9484 · CONNECT-IP",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    Surface(
                        onClick = onOpenCoreSettings,
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.testTag("core_status_pill")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Memory,
                                contentDescription = "Ядро MASQUE",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = if (uiState.coreEngineInfo.isExternalGomobileAar) {
                                    "masque.aar"
                                } else {
                                    uiState.coreEngineInfo.version
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            // Central Optic Power Orb
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    OpticPowerOrb(
                        state = uiState.connectionState,
                        accentColor = accentColor,
                        onClick = onToggleConnection
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.titleLarge,
                        color = if (uiState.connectionState == VpnConnectionState.DISCONNECTED) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            accentColor
                        }
                    )
                    if (uiState.connectionState == VpnConnectionState.CONNECTED) {
                        Text(
                            text = "${uiState.trafficStats.activeTransport} · ${uiState.trafficStats.assignedIp}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    } else if (!uiState.lastError.isNullOrBlank()) {
                        Text(
                            text = uiState.lastError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 6.dp, start = 16.dp, end = 16.dp)
                        )
                    }
                }
            }

            // Active MASQUE Profile Card
            item {
                val activeProfile = uiState.activeProfile
                val isPinging = activeProfile != null && uiState.pingingProfileIds.contains(activeProfile.id)
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("active_profile_card"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(
                        1.dp,
                        if (uiState.connectionState == VpnConnectionState.CONNECTED) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    ),
                    shape = MaterialTheme.shapes.large
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenSubscriptions)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(46.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (activeProfile?.hasMtlsCredentials == true) {
                                        Icons.Filled.Lock
                                    } else {
                                        Icons.Filled.Dns
                                    },
                                    contentDescription = "Активный узел",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(14.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeProfile?.name ?: stringResource(R.string.no_profile_selected),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (activeProfile != null) {
                                    "${activeProfile.serverHost}:${activeProfile.serverPort} · ${TransportMode.fromCode(activeProfile.transport).shortLabel}"
                                } else {
                                    stringResource(R.string.add_subscription_hint)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (activeProfile != null) {
                            IconButton(
                                onClick = onProbeActiveProfile,
                                modifier = Modifier.testTag("probe_active_ping_button")
                            ) {
                                if (isPinging) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            imageVector = Icons.Filled.Speed,
                                            contentDescription = stringResource(R.string.action_ping),
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(
                                            text = activeProfile.lastPingMs?.let { "${it}ms" } ?: "—",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                    }
                                }
                            }
                        }

                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "Выбрать сервер",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Telemetry Grid (2x2)
            item {
                val stats = uiState.trafficStats
                val elapsedSec = if (uiState.connectionState == VpnConnectionState.CONNECTED && stats.connectedSinceMs > 0L) {
                    ((nowMs - stats.connectedSinceMs) / 1000L).coerceAtLeast(0L)
                } else 0L

                val splitSummary = when (uiState.splitTunnelMode) {
                    SplitTunnelMode.ALL -> stringResource(R.string.split_summary_all)
                    SplitTunnelMode.BYPASS -> stringResource(R.string.split_summary_bypass, uiState.selectedSplitApps.size)
                    SplitTunnelMode.INCLUDE -> stringResource(R.string.split_summary_include, uiState.selectedSplitApps.size)
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TelemetryCard(
                            icon = Icons.Filled.ArrowDownward,
                            iconTint = MaterialTheme.colorScheme.primary,
                            label = stringResource(R.string.metric_download),
                            primaryValue = formatRateCompact(stats.rxBytesPerSec),
                            secondaryValue = formatBytesCompact(stats.rxBytes),
                            modifier = Modifier.weight(1f)
                        )
                        TelemetryCard(
                            icon = Icons.Filled.ArrowUpward,
                            iconTint = MaterialTheme.colorScheme.secondary,
                            label = stringResource(R.string.metric_upload),
                            primaryValue = formatRateCompact(stats.txBytesPerSec),
                            secondaryValue = formatBytesCompact(stats.txBytes),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TelemetryCard(
                            icon = Icons.Filled.Schedule,
                            iconTint = MaterialTheme.colorScheme.tertiary,
                            label = stringResource(R.string.metric_session),
                            primaryValue = formatElapsed(elapsedSec),
                            secondaryValue = "MTU ${uiState.coreSettings.mtu}",
                            modifier = Modifier.weight(1f)
                        )
                        TelemetryCard(
                            icon = Icons.Filled.Apps,
                            iconTint = MaterialTheme.colorScheme.primary,
                            label = stringResource(R.string.nav_split_tunnel),
                            primaryValue = splitSummary,
                            secondaryValue = if (uiState.coreSettings.enableEch) "ECH · Вкл" else "ECH · Выкл",
                            onClick = onOpenSplitTunnel,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("telemetry_split_card")
                        )
                    }
                }
            }

            // Subscription Auto-Update Status Strip
            if (uiState.subscriptions.isNotEmpty()) {
                item {
                    val primarySub = uiState.subscriptions.first()
                    val isSyncing = uiState.isSyncingSubscriptionIds.isNotEmpty()
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Автообновление подписки",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Подписка: ${primarySub.name}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Автообновление: каждые ${formatInterval(primarySub.effectiveIntervalMinutes())} · ${primarySub.lastSyncStatus}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = onSyncAllSubscriptions,
                                enabled = !isSyncing,
                                modifier = Modifier.testTag("home_sync_subs_button")
                            ) {
                                if (isSyncing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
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
            }

            // Collapsible Tunnel Diagnostics Log
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { logsExpanded = !logsExpanded }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Terminal,
                                contentDescription = stringResource(R.string.logs_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "${stringResource(R.string.logs_title)} (${uiState.logs.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            if (uiState.logs.isNotEmpty() && logsExpanded) {
                                IconButton(onClick = onClearLogs) {
                                    Icon(
                                        imageVector = Icons.Filled.DeleteSweep,
                                        contentDescription = stringResource(R.string.action_clear_logs),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Icon(
                                imageVector = if (logsExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = if (logsExpanded) "Свернуть журнал" else "Развернуть журнал",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        AnimatedVisibility(visible = logsExpanded) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (uiState.logs.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.logs_empty),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
                                    uiState.logs.takeLast(14).reversed().forEach { entry ->
                                        val entryColor = when (entry.level) {
                                            LogLevel.SUCCESS -> MaterialTheme.colorScheme.primary
                                            LogLevel.WARN -> MaterialTheme.colorScheme.tertiary
                                            LogLevel.ERROR -> MaterialTheme.colorScheme.error
                                            LogLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                        Text(
                                            text = "[${timeFmt.format(Date(entry.timestampMs))}] ${entry.message}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = entryColor
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (uiState.profiles.isEmpty()) {
                item {
                    OutlinedButton(
                        onClick = onOpenSubscriptions,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("empty_home_add_sub_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text("Добавить подписку или профиль MASQUE")
                    }
                }
            }
        }
    }
}

@Composable
private fun OpticPowerOrb(
    state: VpnConnectionState,
    accentColor: Color,
    onClick: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "orb_transition")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(
            animation = tween(1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )
    val rotationAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbit"
    )

    val actionDesc = if (state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING) {
        stringResource(R.string.action_disconnect)
    } else {
        stringResource(R.string.action_connect)
    }

    val surfaceBg = MaterialTheme.colorScheme.surface
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant

    Box(
        modifier = Modifier
            .size(216.dp)
            .semantics { contentDescription = actionDesc }
            .testTag("vpn_power_orb_button")
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = size.minDimension / 2f

            // Ambient halo
            val haloAlpha = if (state == VpnConnectionState.CONNECTED) 0.24f else 0.12f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accentColor.copy(alpha = haloAlpha), Color.Transparent),
                    center = center,
                    radius = maxRadius * pulseScale
                ),
                radius = maxRadius * pulseScale,
                center = center
            )

            // Outer concentric track
            drawCircle(
                color = accentColor.copy(alpha = 0.22f),
                radius = maxRadius * 0.86f,
                center = center,
                style = Stroke(width = 2.dp.toPx())
            )

            // Active sweeping arc when connecting or connected
            if (state == VpnConnectionState.CONNECTING || state == VpnConnectionState.DISCONNECTING) {
                val arcInset = maxRadius * 0.14f
                drawArc(
                    color = accentColor,
                    startAngle = rotationAngle,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(arcInset, arcInset),
                    size = Size(size.width - arcInset * 2, size.height - arcInset * 2),
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                )
            } else if (state == VpnConnectionState.CONNECTED) {
                val arcInset = maxRadius * 0.14f
                drawArc(
                    color = accentColor,
                    startAngle = rotationAngle,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = Offset(arcInset, arcInset),
                    size = Size(size.width - arcInset * 2, size.height - arcInset * 2),
                    style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // Inner tactile disc
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = listOf(surfaceVariant, surfaceBg)
                ),
                radius = maxRadius * 0.66f,
                center = center
            )
            drawCircle(
                color = accentColor.copy(alpha = if (state == VpnConnectionState.CONNECTED) 0.85f else 0.35f),
                radius = maxRadius * 0.66f,
                center = center,
                style = Stroke(width = 2.dp.toPx())
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Filled.PowerSettingsNew,
                contentDescription = actionDesc,
                tint = if (state == VpnConnectionState.DISCONNECTED) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    accentColor
                },
                modifier = Modifier.size(44.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = when (state) {
                    VpnConnectionState.CONNECTED -> "ОТКЛ"
                    VpnConnectionState.CONNECTING -> "…"
                    VpnConnectionState.DISCONNECTING -> "…"
                    else -> "СТАРТ"
                },
                style = MaterialTheme.typography.labelLarge,
                color = if (state == VpnConnectionState.DISCONNECTED) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    accentColor
                }
            )
        }
    }
}

@Composable
private fun TelemetryCard(
    icon: ImageVector,
    iconTint: Color,
    label: String,
    primaryValue: String,
    secondaryValue: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = MaterialTheme.shapes.medium
    ) {
        val innerModifier = if (onClick != null) {
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(14.dp)
        } else {
            Modifier
                .fillMaxWidth()
                .padding(14.dp)
        }
        Column(modifier = innerModifier) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = primaryValue,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = secondaryValue,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatRateCompact(bytesPerSec: Long): String = when {
    bytesPerSec >= 1_000_000L -> "%.1f МБ/с".format(bytesPerSec / 1_000_000.0)
    bytesPerSec >= 1_000L -> "%.1f КБ/с".format(bytesPerSec / 1_000.0)
    else -> "$bytesPerSec Б/с"
}

private fun formatBytesCompact(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> "%.2f ГБ".format(bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> "%.1f МБ".format(bytes / 1_048_576.0)
    bytes >= 1_024L -> "%.1f КБ".format(bytes / 1_024.0)
    else -> "$bytes Б"
}

private fun formatElapsed(seconds: Long): String {
    val hrs = seconds / 3600
    val mins = (seconds % 3600) / 60
    val secs = seconds % 60
    return "%02d:%02d:%02d".format(hrs, mins, secs)
}
