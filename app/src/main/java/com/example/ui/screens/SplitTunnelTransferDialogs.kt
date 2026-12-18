package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.subscription.SplitTunnelListCodec

@Composable
internal fun ImportSplitAppsDialog(
    onDismiss: () -> Unit,
    onImportText: (rawText: String, replaceExisting: Boolean) -> Unit,
    onPickFile: (replaceExisting: Boolean) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var rawInput by remember { mutableStateOf("") }
    var replaceExisting by remember { mutableStateOf(false) }

    val preview = remember(rawInput) {
        if (rawInput.isBlank()) null else SplitTunnelListCodec.parseAppList(rawInput)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Импорт списка приложений") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Поддерживаются списки из v2rayNG, Happ, Hiddify, Incy, NekoBox и sing-box (TXT построчно, JSON или YAML).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            clipboard.getText()?.text?.let { rawInput = it }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("split_import_paste_button")
                    ) {
                        Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Из буфера", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onPickFile(replaceExisting)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("split_import_file_button")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Файл…", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                OutlinedTextField(
                    value = rawInput,
                    onValueChange = { rawInput = it },
                    label = { Text("Пакеты или JSON") },
                    placeholder = { Text("com.google.android.youtube\norg.telegram.messenger") },
                    minLines = 4,
                    maxLines = 7,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("split_import_text_input")
                )

                if (preview != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = if (preview.packages.isNotEmpty()) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (preview.packages.isNotEmpty()) {
                                "Распознано пакетов: ${preview.packages.size} · Формат: ${preview.detectedFormat}"
                            } else {
                                "Корректные пакеты Android пока не найдены"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (preview.packages.isNotEmpty()) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Checkbox(
                        checked = replaceExisting,
                        onCheckedChange = { replaceExisting = it }
                    )
                    Text(
                        text = "Заменить текущий список (иначе объединить)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onImportText(rawInput, replaceExisting)
                    onDismiss()
                },
                enabled = preview != null && preview.packages.isNotEmpty(),
                modifier = Modifier.testTag("split_import_confirm_button")
            ) {
                Text("Импортировать")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена")
            }
        }
    )
}

@Composable
internal fun ExportSplitAppsDialog(
    selectedCount: Int,
    exportProvider: (asJson: Boolean) -> String,
    onDismiss: () -> Unit,
    onCopiedMessage: (String) -> Unit,
    onSaveToFile: (asJson: Boolean) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var exportAsJson by remember { mutableStateOf(false) }
    val content = remember(exportAsJson, selectedCount) { exportProvider(exportAsJson) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Экспорт списка ($selectedCount)") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = !exportAsJson,
                        onClick = { exportAsJson = false },
                        shape = SegmentedButtonDefaults.itemShape(0, 2)
                    ) {
                        Text("TXT (v2rayNG)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    SegmentedButton(
                        selected = exportAsJson,
                        onClick = { exportAsJson = true },
                        shape = SegmentedButtonDefaults.itemShape(1, 2)
                    ) {
                        Text("JSON (Happ)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                Text(
                    text = if (!exportAsJson) {
                        "Построчный список пакетов: подходит для v2rayNG, NekoBox, Incy, Exclave и Amnezia."
                    } else {
                        "Структурированный JSON с include_package / exclude_package: подходит для Happ, Hiddify и sing-box."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 84.dp, max = 180.dp)
                ) {
                    Text(
                        text = content.ifBlank { "(список пуст)" },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(10.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            clipboard.setText(AnnotatedString(content))
                            onCopiedMessage("Список скопирован в буфер обмена")
                            onDismiss()
                        },
                        enabled = selectedCount > 0,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("split_export_copy_button")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Копировать", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onSaveToFile(exportAsJson)
                        },
                        enabled = selectedCount > 0,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("split_export_save_button")
                    ) {
                        Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("В файл…", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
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
internal fun SplitTunnelGuideDialog(
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Перенос списков приложений") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Вы можете перенести готовый список приложений из другого VPN-клиента сюда или выгрузить текущий список обратно:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ClientGuideBlock(
                    title = "v2rayNG",
                    steps = "1. Откройте v2rayNG → Настройки → Прокси по приложениям (Per-app proxy).\n" +
                        "2. Нажмите «⋮» (меню в правом верхнем углу) → «Экспорт в буфер обмена».\n" +
                        "3. В MasqueVPN нажмите «Импорт» → «Из буфера» → «Импортировать».\n" +
                        "Для переноса обратно выберите формат «TXT (v2rayNG)» → «Копировать» и в v2rayNG нажмите «Импорт из буфера обмена»."
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                ClientGuideBlock(
                    title = "Happ",
                    steps = "1. В Happ откройте Настройки → Раздельное туннелирование (Split Tunneling) или Маршрутизация.\n" +
                        "2. Экспортируйте список приложений / JSON-конфиг маршрутизации в буфер обмена или файл.\n" +
                        "3. Нажмите «Импорт» в MasqueVPN — парсер автоматически извлечёт package_name, bypass_apps и include_apps.\n" +
                        "Для экспорта в Happ используйте формат «JSON (Happ)» или построчный TXT."
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                ClientGuideBlock(
                    title = "Incy / NekoBox / Exclave",
                    steps = "1. Откройте Настройки маршрута (или Приложения VPN) → включите проксирование по приложениям.\n" +
                        "2. В меню «⋮» выберите «Копировать список» (или «Экспорт») — приложения копируются по одному пакету на строку.\n" +
                        "3. Вставьте скопированный текст в окно «Импорт» в MasqueVPN.\n" +
                        "Обратный экспорт полностью совместим в формате «TXT (v2rayNG)»."
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                ClientGuideBlock(
                    title = "Hiddify / sing-box / Amnezia",
                    steps = "1. Скопируйте список пакетов или JSON-секцию с полями include_package / exclude_package.\n" +
                        "2. Вставьте JSON или выберите файл в «Импорт» — MasqueVPN автоматически определит режим «Обход» или «Только выбранные»."
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Понятно")
            }
        }
    )
}

@Composable
private fun ClientGuideBlock(title: String, steps: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = steps,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
