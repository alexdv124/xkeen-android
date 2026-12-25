package com.xkeen.android.ui.routing

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.xkeen.android.data.remote.GeoAction
import com.xkeen.android.data.remote.GeoStatus
import com.xkeen.android.data.remote.GeoUpdates
import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.domain.model.ProxyCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun GeoUpdateCard(ssh: SshConnection, core: ProxyCore, loading: Boolean, busy: (Boolean) -> Unit) {
    val client = remember(ssh) { GeoUpdates(ssh) }
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(GeoStatus()) }
    var checking by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<GeoAction?>(null) }
    var journal by remember { mutableStateOf<GeoAction?>(null) }

    suspend fun monitor(action: GeoAction? = null) {
        checking = true
        error = null
        if (action != null) busy(true)
        try {
            if (action != null) {
                try { client.start(action, core) }
                catch (e: CancellationException) { throw e }
                catch (e: IllegalStateException) { error = e.message }
            }
            do {
                status = client.status(core)
                busy(status.running)
                if (status.running) delay(2000)
            } while (status.running)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Нет подтверждения от роутера. Задача может продолжаться. Проверьте состояние после подключения."
        } finally {
            checking = false
            busy(status.running)
        }
    }
    LaunchedEffect(core) { monitor() }
    val enabled = !loading && !checking && !status.running && core != ProxyCore.UNKNOWN
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Геобазы", style = MaterialTheme.typography.titleMedium)
            Text("XKeen обновляет установленные GeoSite, GeoIP и IPSet. Копии Mihomo применяются отдельно.",
                style = MaterialTheme.typography.bodyMedium)
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            status.action?.let {
                val title = if (it == GeoAction.UPDATE) "Обновление XKeen" else "Синхронизация Mihomo"
                val phase = when (status.phase) {
                    "done" -> if (it == GeoAction.UPDATE) "завершено" else "завершена"
                    "warning" -> "базы обновлены, есть проблема с проверкой ядра"
                    "running" -> if (error == null) "выполняется" else "последний статус — выполняется"
                    "interrupted" -> "задача прервалась. Проверьте диагностику"
                    else -> "ошибка. Откройте журнал"
                }
                Text("$title · $phase", style = MaterialTheme.typography.titleSmall)
                if (status.lastLine.isNotBlank()) Text(status.lastLine, style = MaterialTheme.typography.bodySmall)
            }
            if (status.files.isNotBlank()) Text(status.files, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton({ confirm = GeoAction.UPDATE }, Modifier.fillMaxWidth(), enabled = enabled) {
                Text(GeoAction.UPDATE.title)
            }
            if (core == ProxyCore.MIHOMO && status.canSync) {
                Button({ confirm = GeoAction.SYNC }, Modifier.fillMaxWidth(), enabled = enabled && error == null) {
                    Text(GeoAction.SYNC.title)
                }
            }
            TextButton({ scope.launch { monitor() } }, enabled = !checking && !loading) { Text("Проверить состояние") }
            for (op in status.logs.keys) {
                TextButton({ journal = op }) { Text(if (op == GeoAction.UPDATE) "Журнал XKeen" else "Журнал синхронизации") }
            }
        }
    }
    confirm?.let { op ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${op.title}?") },
            text = { Text(if (op == GeoAction.UPDATE)
                "Роутер выполнит xkeen -ug в фоне. XKeen может ненадолго прервать VPN. Приложение не откатывает штатное обновление. Не отключайте питание и флешку."
                else "Будут заменены только отмеченные копии V2Fly. Mihomo перечитает конфигурацию. При ошибке приложение попробует вернуть прежние файлы. Возможна краткая пауза VPN.") },
            confirmButton = {
                TextButton({
                    confirm = null
                    scope.launch { monitor(op) }
                }, enabled = enabled) { Text(if (op == GeoAction.UPDATE) "Обновить" else "Применить") }
            },
            dismissButton = { TextButton({ confirm = null }) { Text("Отмена") } }
        )
    }
    journal?.let { op ->
        val scroll = rememberScrollState()
        AlertDialog(
            onDismissRequest = { journal = null },
            title = { Text(if (op == GeoAction.UPDATE) "Журнал XKeen" else "Журнал синхронизации") },
            text = { Text(status.logs[op].orEmpty(), Modifier.heightIn(max = 440.dp).verticalScroll(scroll),
                style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton({ journal = null }) { Text("Закрыть") } }
        )
    }
}
