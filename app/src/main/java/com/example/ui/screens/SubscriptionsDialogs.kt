package com.example.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.example.data.model.SupportedCoreEntry
import com.example.data.model.TransportMode
import com.example.data.model.VpnProtocol
import com.example.data.subscription.DetectedInput
import com.example.data.subscription.ImportInputMode
import com.example.data.subscription.UnifiedImportDetector
import com.example.ui.formatInterval

@Composable
internal fun UnifiedAddDialog(
    isLoading: Boolean,
    onDismiss: () -> Unit,
    onAddSubscription: (url: String, name: String, fallbackMinutes: Int) -> Unit,
    onImportConfig: (rawConfig: String) -> Unit
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(ImportInputMode.AUTO) }
    var rawInput by remember { mutableStateOf("") }
    var subName by remember { mutableStateOf("") }
    var fallbackMinutesText by remember { mutableStateOf("360") }

    val detected = remember(rawInput) { UnifiedImportDetector.detect(rawInput) }

    val effectiveIsSubscription = when (mode) {
        ImportInputMode.SUBSCRIPTION -> true
        ImportInputMode.CONFIG -> false
        ImportInputMode.AUTO -> detected is DetectedInput.SubscriptionUrl
    }

    val canSubmit = when {
        isLoading || rawInput.isBlank() -> false
        mode == ImportInputMode.SUBSCRIPTION -> true
        mode == ImportInputMode.CONFIG -> true
        else -> detected is DetectedInput.SubscriptionUrl || detected is DetectedInput.DirectConfig
    }

    val confirmLabel = when {
        effectiveIsSubscription -> "Добавить подписку"
        detected is DetectedInput.DirectConfig -> "Импортировать (${detected.nodeCount})"
        else -> stringResource(R.string.action_save)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Добавить подписку или конфиг") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("unified_import_mode_selector")
                ) {
                    ImportInputMode.entries.forEachIndexed { idx, item ->
                        SegmentedButton(
                            selected = mode == item,
                            onClick = { mode = item },
                            shape = SegmentedButtonDefaults.itemShape(idx, ImportInputMode.entries.size),
                            modifier = Modifier.testTag("import_mode_${item.name.lowercase()}")
                        ) {
                            Text(item.labelRu, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                OutlinedTextField(
                    value = rawInput,
                    onValueChange = { rawInput = it },
                    label = {
                        Text(
                            when (mode) {
                                ImportInputMode.SUBSCRIPTION -> "URL подписки (https://…/sub/… или /json/…)"
                                ImportInputMode.CONFIG -> "Ключ, JSON, YAML или WireGuard/AWG INI"
                                ImportInputMode.AUTO -> "Вставьте ссылку подписки или ключ/конфиг"
                            }
                        )
                    },
                    minLines = 3,
                    maxLines = 7,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("unified_add_input")
                )

                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                        if (clip.isNotBlank()) rawInput = clip.trim()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("unified_paste_button")
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.action_paste_clipboard))
                }

                // Live auto-detection feedback banner
                DetectionStatusBanner(
                    mode = mode,
                    detected = detected
                )

                // Extra subscription fields appear automatically when subscription mode is active
                AnimatedVisibility(
                    visible = effectiveIsSubscription,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = subName,
                            onValueChange = { subName = it },
                            label = { Text(stringResource(R.string.subscription_name_label)) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("unified_sub_name_input")
                        )
                        OutlinedTextField(
                            value = fallbackMinutesText,
                            onValueChange = { fallbackMinutesText = it.filter(Char::isDigit) },
                            label = { Text(stringResource(R.string.subscription_fallback_interval_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = rawInput.trim()
                    if (effectiveIsSubscription) {
                        val fallbackMin = (fallbackMinutesText.toIntOrNull() ?: 360).coerceIn(15, 10080)
                        onAddSubscription(trimmed, subName.trim(), fallbackMin)
                    } else {
                        onImportConfig(trimmed)
                    }
                },
                enabled = canSubmit,
                modifier = Modifier.testTag("confirm_unified_add_button")
            ) {
                Text(confirmLabel)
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
private fun DetectionStatusBanner(
    mode: ImportInputMode,
    detected: DetectedInput
) {
    val (bgColor, fgColor, icon, text) = when (detected) {
        DetectedInput.Empty -> Quad(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            MaterialTheme.colorScheme.onSurfaceVariant,
            Icons.Filled.Info,
            "Поддерживаются ссылки подписок (/sub/, /json/), ключи masque://, vless://, vmess://, trojan://, ss://, hy2://, tuic://, wireguard://, AmneziaWG INI, Xray JSON и Clash YAML."
        )
        is DetectedInput.SubscriptionUrl -> Quad(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
            MaterialTheme.colorScheme.onPrimaryContainer,
            Icons.Filled.CloudSync,
            if (detected.is3xuiSubEndpoint) {
                "Определено: подписка 3x-ui (/sub/). Приложение извлечёт все ключи и автоматически подтянет JSON-узлы."
            } else {
                "Определено: URL подписки. Интервал обновления читается из заголовков и параметров ссылки."
            }
        )
        is DetectedInput.DirectConfig -> {
            val protoText = detected.protocols.joinToString(", ") { it.shortBadge }
            Quad(
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                MaterialTheme.colorScheme.onSecondaryContainer,
                Icons.Filled.CheckCircle,
                "Определено: конфиг · узлов: ${detected.nodeCount} ($protoText)"
            )
        }
        DetectedInput.Unknown -> Quad(
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
            MaterialTheme.colorScheme.onErrorContainer,
            Icons.Filled.Info,
            if (mode == ImportInputMode.AUTO) {
                "Формат пока не распознан. Проверьте ссылку/ключ или выберите режим вручную выше."
            } else {
                "Автораспознавание не определило формат — будет применён выбранный режим (${mode.labelRu})."
            }
        )
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = bgColor,
        border = BorderStroke(1.dp, fgColor.copy(alpha = 0.2f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("unified_detection_banner")
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(16.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = fgColor
            )
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
internal fun SubscriptionScheduleDialog(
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
internal fun ProfileDetailsDialog(
    profile: MasqueProfileEntity,
    supportedCores: List<SupportedCoreEntry>,
    onDismiss: () -> Unit
) {
    val matchingCore = supportedCores.firstOrNull { it.isBundled && profile.vpnProtocol in it.protocols }
        ?: supportedCores.firstOrNull { profile.vpnProtocol in it.protocols }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Lock, contentDescription = null) },
        title = { Text(profile.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DetailRow("Протокол", profile.vpnProtocol.displayName)
                DetailRow("Сервер", "${profile.serverHost}:${profile.serverPort}")
                DetailRow("SNI", profile.sni.ifBlank { profile.serverHost })
                if (profile.vpnProtocol == VpnProtocol.MASQUE && profile.connectIpPath.isNotBlank()) {
                    DetailRow("CONNECT-IP путь", profile.connectIpPath)
                    DetailRow("Транспорт", TransportMode.fromCode(profile.transport).labelRu)
                } else {
                    DetailRow("Транспорт / сеть", profile.transport.ifBlank { "auto" })
                }
                if (profile.alpn.isNotBlank()) DetailRow("ALPN", profile.alpn)
                DetailRow("IPv4 туннеля", profile.clientIpv4)
                if (profile.clientIpv6.isNotBlank()) DetailRow("IPv6", profile.clientIpv6)
                DetailRow("MTU", profile.mtu.toString())
                DetailRow("DNS", profile.dnsServers)
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                if (matchingCore != null) {
                    DetailRow(
                        "Ядро",
                        if (matchingCore.isBundled) "${matchingCore.name} (готово)" else "Требуется ${matchingCore.aarFileName ?: matchingCore.name}"
                    )
                }
                if (profile.hasBasicAuth) {
                    DetailRow("Авторизация", "${profile.authUsername} · скрыта")
                } else {
                    DetailRow("Токен / UUID / ключ", if (profile.hasKeyMaterial) "Задан (защищён)" else "Нет")
                }
                if (profile.vpnProtocol == VpnProtocol.MASQUE) {
                    DetailRow("mTLS сертификат", if (profile.hasMtlsCredentials) "Загружен (скрыт)" else "Нет")
                    DetailRow("ECH", if (profile.hasEchConfig) "Настроен" else "Нет")
                }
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
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
