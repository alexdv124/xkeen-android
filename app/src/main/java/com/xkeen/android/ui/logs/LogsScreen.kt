package com.xkeen.android.ui.logs

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xkeen.android.data.remote.RouterCommands
import com.xkeen.android.data.remote.SubscriptionRemote
import com.xkeen.android.domain.model.ProxyCore
import com.xkeen.android.data.ssh.SshClient
import kotlinx.coroutines.CancellationException

@Composable
fun LogsScreen(sshClient: SshClient?) {
    var refreshId by remember { mutableIntStateOf(0) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var logText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var core by remember(sshClient) { mutableStateOf(ProxyCore.UNKNOWN) }
    // Mihomo does not write the Xray logs, so show its live connections instead.
    fun titles(active: ProxyCore) = if (active == ProxyCore.MIHOMO) listOf("Трафик", "Подписка", "Xray error")
        else listOf("Access", "Error", "Подписка")
    val tabs = titles(core)

    LaunchedEffect(sshClient, selectedTab, refreshId) {
        if (sshClient != null) {
            loading = true
            logText = ""
            try {
                val cmds = RouterCommands(sshClient)
                val active = cmds.getCoreState().activeCore
                check(active != ProxyCore.UNKNOWN) { "Не удалось определить активное ядро" }
                core = active
                logText = when (titles(active)[selectedTab]) {
                    "Трафик" -> cmds.getMihomoConnections()
                    "Подписка" -> {
                        val status = SubscriptionRemote(sshClient, core).status()
                        listOfNotNull(
                            status.lastError.takeIf { it.isNotBlank() },
                            if (status.running) "Выполняется обновление" else null,
                            status.log.takeIf { it.isNotBlank() },
                            if (core == ProxyCore.XRAY) status.servers.joinToString("\n") {
                                "${it.name} · ${it.delayMs} мс · ↓ ${it.downMbit} ↑ ${it.upMbit} Мбит/с"
                            }.takeIf { it.isNotBlank() } else null
                        ).joinToString("\n").ifBlank { "Подписка не подключена или ещё не обновлялась" }
                    }
                    "Error", "Xray error" -> cmds.getLog("error", 300)
                    else -> cmds.getLog("access", 300)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logText = "Не удалось загрузить журнал. ${e.message}"
            } finally { loading = false }
        }
    }


    if (sshClient == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Выберите роутер")
        }
        return
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TabRow(
                selectedTabIndex = selectedTab,
                modifier = Modifier.weight(1f)
            ) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title) }
                    )
                }
            }
            IconButton(enabled = !loading, onClick = { refreshId++ }) {
                Icon(Icons.Default.Refresh, "Обновить")
            }
        }

        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        Box(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp)
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
        ) {
            Text(
                text = logText.ifEmpty { "Лог пуст" },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                modifier = Modifier.padding(8.dp)
            )
        }
    }
}
