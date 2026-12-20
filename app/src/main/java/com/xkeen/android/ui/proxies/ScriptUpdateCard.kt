package com.xkeen.android.ui.proxies

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.xkeen.android.data.remote.ScriptState
import com.xkeen.android.data.remote.SubscriptionScripts
import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.domain.model.ProxyCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ScriptUpdateCard(ssh: SshConnection, core: ProxyCore, busy: Boolean) {
    if (core == ProxyCore.UNKNOWN) return
    key(ssh, core) {
        val scripts = remember { SubscriptionScripts(ssh, core) }
        val scope = rememberCoroutineScope()
        var state by remember { mutableStateOf(ScriptState.INACTIVE) }
        var updating by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }
        var retry by remember { mutableIntStateOf(0) }

        LaunchedEffect(retry) {
            state = try { scripts.check() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { ScriptState.ERROR }
        }

        val info = when (state) {
            ScriptState.UPDATE -> if (core == ProxyCore.MIHOMO)
                "При следующем замере в SUB-BEST попадут только серверы, прошедшие проверку Google."
            else "Доступно обновление скрипта подписки Xray."
            ScriptState.UNKNOWN -> "Версия скрипта не распознана. Возможно, она новее или изменена вручную. Файлы сохранены без изменений."
            ScriptState.MISSING -> "Скрипт подписки отсутствует. Проверьте настройки подписки в разделе «Серверы»."
            ScriptState.ERROR -> "Не удалось проверить версию скрипта."
            else -> null
        }
        if (info != null || updating || message != null) {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            )) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Скрипты подписки · ${core.title}", style = MaterialTheme.typography.titleMedium)
                    if (info != null) Text(info)
                    if (updating) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Обновляю скрипты и проверяю файлы…")
                    } else {
                        message?.let { Text(it) }
                        if (state == ScriptState.UPDATE) {
                            Text("Сохраним копию прежнего скрипта. Подписки, расписание и маршруты останутся прежними.",
                                style = MaterialTheme.typography.bodySmall)
                            Button(enabled = !busy, onClick = {
                                if (updating) return@Button
                                updating = true
                                message = null
                                scope.launch {
                                    try {
                                        scripts.update()
                                        state = ScriptState.CURRENT
                                        message = "Скрипты обновлены. Чтобы проверить серверы сейчас, нажмите «Замерить» в разделе «Серверы». Можно дождаться планового замера."
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        message = if (e is IllegalStateException) e.message
                                            else "Не удалось подтвердить обновление. Проверьте подключение."
                                        retry++
                                    } finally { updating = false }
                                }
                            }) { Text("Обновить скрипты роутера") }
                        } else if (state == ScriptState.ERROR) {
                            TextButton(enabled = !busy, onClick = { retry++ }) { Text("Проверить ещё раз") }
                        }
                    }
                }
            }
        }
    }
}
