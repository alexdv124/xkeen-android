package com.xkeen.android.ui.proxies

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xkeen.android.data.remote.RussianNodes
import com.xkeen.android.data.remote.SubscriptionNames
import com.xkeen.android.data.remote.SubscriptionSettings
import com.xkeen.android.data.remote.SubscriptionStatus
import com.xkeen.android.data.remote.isValidSubscriptionUrl
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SubscriptionCard(
    xray: Boolean = false,
    status: SubscriptionStatus?,
    busy: Boolean,
    onConnect: () -> Unit,
    onSettings: () -> Unit,
    onAddSecond: () -> Unit,
    onRefresh: () -> Unit,
    onRebench: () -> Unit,
    onGeo: () -> Unit,
    onRussiaFilter: (SubscriptionStatus) -> Unit,
    onDisable: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CloudSync, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (status?.enabled == true && status.secondUrl.isNotBlank()) "Подписки · 2 из 2" else "Подписка", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (status?.running == true) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                }
            }
            when {
                status == null -> Text("Проверяю…", style = MaterialTheme.typography.bodySmall)
                !status.enabled -> {
                    if (status.running) Text("Первое подключение выполняется на роутере…")
                    if (status.lastError.isNotBlank()) Text(status.lastError, color = MaterialTheme.colorScheme.error)
                    if (xray && status.geoGroup) Text("Автообновление отключено. Последние рабочие серверы сохранены.")
                    Text(
                        "Вставьте ссылку подписки провайдера. Роутер сам будет обновлять её раз в сутки, " +
                            "замерять скорость серверов и работать через ${SubscriptionSettings().topN} самых быстрых. " +
                            "Если провайдер сменит адреса, конфиг обновится автоматически.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = onConnect, enabled = !busy && !status.running) {
                        Icon(Icons.Default.Link, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Подключить подписку")
                    }
                }
                else -> {
                    listOf(status.url, status.secondUrl).filter { it.isNotBlank() }.forEachIndexed { i, url ->
                        Text("[${i+1}] ${maskUrl(url)}", style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (status.secondUrl.isBlank()) {
                        OutlinedButton(onClick = onAddSecond, enabled = !busy && !status.running) {
                            Text("Добавить вторую подписку")
                        }
                    } else {
                        Text("Общий пул серверов · обе ссылки в настройках", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        "Обновление каждый день в ${status.settings.dailyTime} · лучших серверов: ${status.settings.topN}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    RussiaFilter(status, xray, busy, onRussiaFilter)
                    if (!status.cronInstalled || !status.scriptInstalled) {
                        Text(
                            "Автообновление на роутере не настроено. Откройте «Настройки» и сохраните их.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    val updated = formatTs(status.lastUpdate)
                    val benched = formatTs(status.lastBench)
                    if (updated.isNotEmpty() || benched.isNotEmpty()) {
                        Text(
                            listOfNotNull(
                                updated.takeIf { it.isNotEmpty() }?.let { "подписка: $it" },
                                benched.takeIf { it.isNotEmpty() }?.let { "замер: $it" }
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (status.running) {
                        Text("Идёт обновление и замер скорости, это несколько минут…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    } else if (status.lastError.isNotBlank()) {
                        Text("Последняя ошибка: ${status.lastError}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    val chosen = status.chosen
                    if (chosen.isNotEmpty()) {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        val label = if (status.lastError.isBlank()) "Работаю через" else "Последний успешный отбор"
                        Text("$label (${chosen.size}):", style = MaterialTheme.typography.labelLarge)
                        chosen.forEach { s ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(s.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "↓${s.downMbit.toInt()} ↑${s.upMbit.toInt()} Мбит/с",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else if (!status.running && status.lastError.isBlank()) {
                        Text("Замер ещё не выполнялся: пока используются все серверы подписки.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    val services = SubscriptionNames.GEO_SERVICES.joinToString(", ")
                    if (!status.geoGroup) {
                        Text(
                            "Обход геоблока для $services ещё не включён. Откройте «Настройки» и нажмите «Сохранить».",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        Text("Последняя проверка доступа к $services",
                            style = MaterialTheme.typography.labelLarge)
                        val ok = status.geoOk
                        Text(
                            when {
                                ok.isNotEmpty() -> ok.joinToString(", ") { it.name }
                                status.geoServers.isNotEmpty() -> if (xray) "Ни один проверенный сервер не прошёл проверку; обход геоблокировок не подтверждён" else "Ни один проверенный сервер не прошёл проверку, используются прежние"
                                else -> "Проверка ещё не выполнялась"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ok.isEmpty() && status.geoServers.isNotEmpty()) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = onGeo, enabled = !busy && !status.running,
                            contentPadding = PaddingValues(0.dp)) { Text("Проверить заново") }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onRefresh, enabled = !busy && !status.running, modifier = Modifier.weight(1f)) {
                            Text("Обновить")
                        }
                        OutlinedButton(onClick = onRebench, enabled = !busy && !status.running, modifier = Modifier.weight(1f)) {
                            Text("Замерить")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onSettings, enabled = !busy && !status.running, modifier = Modifier.weight(1f)) {
                            Text("Настройки")
                        }
                        TextButton(onClick = onDisable, enabled = !busy && !status.running, modifier = Modifier.weight(1f)) {
                            Text(if (status.secondUrl.isBlank()) "Отключить" else "Отключить обе", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RussiaFilter(status: SubscriptionStatus, xray: Boolean, busy: Boolean, apply: (SubscriptionStatus) -> Unit) {
    var confirm by remember(status.url, status.secondUrl, status.excludeRussia, xray) { mutableStateOf(false) }
    val exclude = !status.excludeRussia
    val label = if (exclude) "Исключить серверы России" else "Разрешить серверы России"
    if (!exclude) Text("Серверы России исключены по названию", color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = { confirm = true }, enabled = !busy && !status.running,
        modifier = Modifier.fillMaxWidth()) { Text(label) }
    if (!confirm) return
    val names = if (xray) (status.servers.map { it.name } + status.geoServers.map { it.name }).distinct()
        else status.providerNames
    val matches = names.filter(RussianNodes::matches)
    val empty = exclude && !xray && names.isNotEmpty() && RussianNodes.emptySource(names, status.secondUrl.isNotBlank())
    AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("$label?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (exclude) "Роутер пропустит узлы с метками 🇷🇺, Россия, Russia, RU и названиями городов России. Страна по IP не проверяется."
                    else "Российские серверы снова смогут участвовать в автоматическом выборе.")
                Text(if (status.secondUrl.isBlank()) "Настройка действует для этой подписки и её обновлений."
                    else "Настройка действует для обеих подписок и их обновлений.")
                if (exclude) {
                    Text(when {
                        xray -> "Совпадений в последних замерах: ${matches.size}. Роутер проверит полный список."
                        names.isEmpty() -> "Список серверов пока недоступен. Обновите экран."
                        else -> "Будет исключено ${matches.size} из ${names.size}"
                    }, fontWeight = FontWeight.SemiBold)
                    matches.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (empty) Text("В подписке не останется серверов. Замените её и повторите попытку.", color = MaterialTheme.colorScheme.error)
                else Text(if (xray) "Роутер при необходимости обновит скрипт Xray и заново проверит серверы. При применении возможен короткий перерыв в работе VPN."
                    else "Mihomo перечитает конфигурацию. Новый замер скорости может израсходовать около 0,5 ГБ трафика. Правила доступа к сайтам сохранятся.")
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && !status.running && !empty && (!exclude || xray || names.isNotEmpty()),
                onClick = { confirm = false; apply(status) }) { Text(if (exclude) "Исключить" else "Разрешить") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionDialog(
    xray: Boolean = false,
    initialUrl: String,
    initialSecond: String,
    addSecond: Boolean,
    initialSettings: SubscriptionSettings,
    editing: Boolean,
    onDismiss: () -> Unit,
    onSave: (url: String, second: String, settings: SubscriptionSettings) -> Unit
) {
    var url by remember { mutableStateOf(initialUrl) }
    var second by remember { mutableStateOf(initialSecond) }
    var two by remember { mutableStateOf(addSecond || initialSecond.isNotEmpty()) }
    val keepFirst = addSecond && initialUrl.isNotBlank() && initialSecond.isBlank()
    val duplicate = two && url.substringBefore('#') == second.substringBefore('#')
    val secondOk = !two || (isValidSubscriptionUrl(second) && !duplicate)
    var topN by remember { mutableStateOf(initialSettings.topN.toString()) }
    var time by remember { mutableStateOf(initialSettings.dailyTime) }
    val urlOk = isValidSubscriptionUrl(url)
    val topOk = topN.toIntOrNull()?.let { it in 1..30 } == true
    val timeOk = SubscriptionSettings.parseTime(time) != null

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.CloudSync, null) },
        title = { Text(if (two) "Две подписки" else if (editing) "Настройки подписки" else "Подключить подписку") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (xray) Text("Xray принимает VLESS или Base64. При необходимости приложение установит Python 3 через Entware. Ручные серверы сохранятся.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = if (keepFirst) maskUrl(initialUrl) else url,
                    readOnly = keepFirst,
                    onValueChange = { url = it.trim() },
                    label = { Text(if (two) "Подписка 1" else "Ссылка подписки") },
                    placeholder = { Text("https://…") },
                    singleLine = true,
                    isError = url.isNotEmpty() && !urlOk,
                    supportingText = {
                        if (keepFirst) Text("Первая подписка сохранится. Вставьте вторую ссылку ниже.")
                        else if (two && url.isBlank()) Text("Укажите первую ссылку или нажмите «Убрать первую»")
                        else if (url.isNotEmpty() && !urlOk) Text("Нужна ссылка http:// или https://")
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                if (two) {
                    OutlinedTextField(
                        value = second, onValueChange = { second = it.trim() },
                        label = { Text("Подписка 2") }, placeholder = { Text("https://…") },
                        singleLine = true, isError = second.isNotEmpty() && !secondOk,
                        supportingText = {
                            if (second.isNotEmpty() && !secondOk)
                                Text(if (duplicate) "Такая ссылка уже есть" else "Нужна HTTP(S)-ссылка")
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Роутер объединит обе подписки и выберет лучшие серверы по скорости и доступу к сервисам. Расписание общее.",
                        style = MaterialTheme.typography.bodySmall)
                    if (!keepFirst) Row {
                        TextButton(onClick = { url = second; second = ""; two = false }, enabled = secondOk) {
                            Text("Убрать первую")
                        }
                        TextButton(onClick = { second = ""; two = false }) { Text("Убрать вторую") }
                    }
                } else {
                    TextButton(onClick = { two = true }) { Text("Добавить вторую подписку") }
                }
                OutlinedTextField(
                    value = topN,
                    onValueChange = { v -> topN = v.filter { it.isDigit() }.take(2) },
                    label = { Text("Лучших серверов") },
                    singleLine = true,
                    isError = !topOk,
                    supportingText = { Text("от 1 до 30, обычно 10") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = time,
                    onValueChange = { v -> time = v.filter { it.isDigit() || it == ':' }.take(5) },
                    label = { Text("Время обновления, ЧЧ:ММ") },
                    singleLine = true,
                    isError = !timeOk,
                    supportingText = { Text("По времени роутера. Ночью замер меньше мешает") },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Раз в сутки роутер обновляет список, проверяет все серверы, " +
                        "замеряет скорость скачивания и отдачи у самых отзывчивых и оставляет лучшие. " +
                        "Каждые 30 минут роутер проверяет доступность выбранных серверов. " +
                        "Один замер расходует около 0,5 ГБ трафика.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(url.trim(), second.trim(), SubscriptionSettings(topN.toInt(), time.trim())) },
                enabled = urlOk && secondOk && topOk && timeOk
            ) { Text(if (editing) "Сохранить" else "Подключить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

private fun maskUrl(url: String): String {
    return runCatching { java.net.URI(url).host }.getOrNull() ?: "Ссылка скрыта"
}

private fun formatTs(seconds: Long): String {
    if (seconds <= 0) return ""
    return SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(seconds * 1000))
}
