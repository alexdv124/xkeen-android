package com.xkeen.mac

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.xkeen.android.data.ssh.awaitConnectionLoss
import com.xkeen.android.data.ssh.connectionMessage
import com.xkeen.android.data.ssh.checkShell
import com.xkeen.android.data.ssh.SshClient
import com.xkeen.android.domain.model.RouterProfile
import com.xkeen.android.ui.dashboard.DashboardScreen
import com.xkeen.android.ui.logs.LogsScreen
import com.xkeen.android.ui.proxies.ProxiesScreen
import com.xkeen.android.ui.routing.RoutingScreen
import com.xkeen.android.ui.settings.*
import kotlinx.coroutines.*
import java.awt.Dimension
import java.io.File

internal enum class Section(val title: String, val icon: ImageVector, val shortcut: Key) {
    Status("Статус", Icons.Default.Dashboard, Key.One),
    Servers("Серверы", Icons.Default.Dns, Key.Two),
    Routing("Роутинг", Icons.AutoMirrored.Filled.AltRoute, Key.Three),
    Logs("Логи", Icons.AutoMirrored.Filled.Article, Key.Four),
    Settings("Настройки", Icons.Default.Settings, Key.Comma)
}

internal class DesktopState(private val scope: CoroutineScope, private val store: Profiles, private val trust: Trust = Trust()) {
    var profiles by mutableStateOf(emptyList<RouterProfile>())
        private set
    var active by mutableStateOf<RouterProfile?>(null)
        private set
    var client by mutableStateOf<SshClient?>(null)
        private set
    var section by mutableStateOf(Section.Status)
    var adding by mutableStateOf(false)
    var removing by mutableStateOf<RouterProfile?>(null)
    var ready by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var connecting by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
    var mismatch by mutableStateOf<KeyMismatch?>(null)
        private set
    private var epoch = 0

    fun newClient(profile: RouterProfile) = SshClient(profile, trust.forProfile(profile, store))
    fun disconnect() {
        epoch++
        mismatch = null
        client?.close()
        client = null
        connecting = false
        active = null
    }

    fun connect(profile: RouterProfile) {
        disconnect()
        val attempt = epoch
        active = profile
        section = Section.Status
        connecting = true
        message = null
        scope.launch {
            val ssh = newClient(profile)
            try {
                ssh.checkShell()
                if (epoch == attempt) client = ssh
            } catch (e: Exception) {
                if (epoch == attempt) {
                    mismatch = generateSequence<Throwable>(e) { it.cause }.take(8)
                        .filterIsInstance<KeyMismatch>().firstOrNull()
                    message = mismatch?.message ?: "Подключение не удалось. " + e.connectionMessage()
                }
            } finally {
                if (client !== ssh) ssh.close()
                if (epoch == attempt) connecting = false
            }
        }
    }

    fun confirmKey(problem: KeyMismatch, proof: String) {
        val profile = active ?: return
        if (busy || connecting || mismatch !== problem || !problem.matches(proof)) return
        val attempt = epoch
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.bindVerified(profile, problem, proof) }
                if (attempt == epoch && mismatch === problem) connect(profile)
            } catch (e: Exception) {
                if (attempt == epoch) message = e.message
            } finally { busy = false }
        }
    }

    suspend fun monitor(ssh: SshClient) {
        ssh.awaitConnectionLoss()
        if (client === ssh) {
            val previous = active
            disconnect()
            active = previous
            message = "Связь с роутером потеряна. Проверьте сеть и подключитесь снова."
        }
    }

    fun read() {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                profiles = withContext(Dispatchers.IO) { store.read() }
                ready = true
            } catch (e: Exception) { message = e.message }
            finally { busy = false }
        }
    }

    fun update(p: RouterProfile, delete: Boolean = false) {
        if (busy || !ready) return
        if (!delete && (p.host.isBlank() || p.host.any { it.isWhitespace() || it in "/@[]" } || p.port !in 1..65535)) {
            message = "Введите IP-адрес или имя хоста без протокола и укажите порт отдельно."
            return
        }
        val saved = if (p.id == 0L) {
            val id = generateSequence { java.util.UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE }
                .first { value -> value != 0L && profiles.none { it.id == value } }
            p.copy(id = id)
        } else p
        val next = when {
            delete -> profiles.filterNot { it.id == p.id }
            p.id == 0L -> profiles + saved
            else -> profiles.map { if (it.id == p.id) saved else it }
        }
        busy = true
        message = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.save(next) }
                profiles = next
                if (delete) {
                    if (active?.id == p.id) disconnect()
                } else if (p.id == 0L || active?.id == saved.id) connect(saved)
            } catch (e: Exception) { message = e.message }
            finally { busy = false }
        }
    }
}

fun main() {
    System.setProperty("apple.awt.application.name", "XKeen")
    System.setProperty("apple.laf.useScreenMenuBar", "true")
    application {
        val scope = rememberCoroutineScope()
        val state = remember { DesktopState(scope, Profiles(Keychain())) }
        DisposableEffect(Unit) { onDispose { state.disconnect() } }
        LaunchedEffect(state.client) { state.client?.let { state.monitor(it) } }
        LaunchedEffect(Unit) { state.read() }
        Window(onCloseRequest = ::exitApplication, title = "XKeen",
            state = rememberWindowState(width = 1080.dp, height = 790.dp)) {
            window.minimumSize = Dimension(890, 640)
            MenuBar {
                Menu("Роутер") {
                    Item("Добавить роутер", enabled = state.ready && !state.busy,
                        shortcut = KeyShortcut(Key.N, meta = true), onClick = { state.adding = true })
                    Item("Переподключиться", enabled = state.active != null,
                        shortcut = KeyShortcut(Key.R, meta = true), onClick = { state.active?.let(state::connect) })
                    Item("Отключиться", enabled = state.active != null, onClick = state::disconnect)
                }
                Menu("Разделы") {
                    Section.entries.forEach { page ->
                        Item(page.title, shortcut = KeyShortcut(page.shortcut, meta = true),
                            enabled = page == Section.Settings || state.client != null,
                            onClick = { state.section = page })
                    }
                }
            }
            Desktop(state)
        }
    }
}

@Composable
internal fun Desktop(state: DesktopState) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) darkColorScheme(primary = Color(0xff9cc7ff), background = Color(0xff13171d),
        surface = Color(0xff191f27), surfaceVariant = Color(0xff29303a), primaryContainer = Color(0xff173e6c),
        onPrimaryContainer = Color(0xffe2eeff), secondaryContainer = Color(0xff244764))
    else lightColorScheme(primary = Color(0xff145eb7), background = Color.White, surface = Color.White,
        surfaceVariant = Color(0xfff1f4f8), primaryContainer = Color(0xffdaebff),
        onPrimaryContainer = Color(0xff123561), secondaryContainer = Color(0xffdeecff))
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Row {
                Sidebar(state, if (dark) Color(0xff1b222d) else Color(0xffeff3f9))
                VerticalDivider()
                Column(Modifier.weight(1f).fillMaxHeight().padding(12.dp)) {
                    if (state.busy || state.connecting) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.message != null) {
                        Surface(color = colors.errorContainer, shape = RoundedCornerShape(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(state.message.orEmpty(), Modifier.weight(1f).padding(12.dp))
                                if (!state.ready) TextButton(onClick = state::read) { Text("Повторить") }
                                else IconButton(onClick = { state.message = null }) { Icon(Icons.Default.Close, "Скрыть") }
                            }
                        }
                    }
                    key(state.client, state.section) {
                        if (state.section == Section.Settings && state.ready) {
                            SettingsScreen(state.profiles, state.active?.id, state.client, state::connect,
                                { state.update(it) }, { state.removing = it }, state::newClient,
                                { state.section = Section.Status })
                        } else if (state.client == null) {
                            Welcome(state)
                        } else {
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(state.section.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.weight(1f))
                                Text(state.active?.alias.orEmpty(), Modifier.widthIn(max = 285.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(onClick = { state.active?.let(state::connect) }) { Icon(Icons.Default.Sync, "Переподключиться") }
                            }
                            Box(Modifier.weight(1f)) {
                                when (state.section) {
                                    Section.Status -> DashboardScreen(state.client)
                                    Section.Servers -> ProxiesScreen(state.client)
                                    Section.Routing -> RoutingScreen(state.client)
                                    Section.Logs -> LogsScreen(state.client)
                                    Section.Settings -> Unit
                                }
                            }
                        }
                    }
                }
            }
        }
        if (state.adding) RouterProfileDialog(null, { state.adding = false; state.update(it) },
            { }, { state.adding = false })
        state.removing?.let { p ->
            AlertDialog(onDismissRequest = { state.removing = null },
                title = { Text("Удалить профиль «${p.alias}»?") },
                text = { Text("Профиль, пароль и привязка SSH-ключа будут удалены с этого Mac. Настройки роутера сохранятся.") },
                confirmButton = { TextButton(onClick = { state.removing = null; state.update(p, true) }) { Text("Удалить") } },
                dismissButton = { TextButton(onClick = { state.removing = null }) { Text("Отмена") } })
        }
    }
}

@Composable
private fun Sidebar(s: DesktopState, color: Color) {
    Column(Modifier.width(235.dp).fillMaxHeight().background(color).padding(horizontal = 14.dp, vertical = 20.dp)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Shield, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(9.dp))
            Text("XKeen", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(24.dp))
        Section.entries.forEach { page ->
            val available = s.client != null || page == Section.Settings
            if (available) {
                NavigationDrawerItem(label = { Text(page.title) }, icon = { Icon(page.icon, null, Modifier.size(21.dp)) },
                    selected = page == s.section, onClick = { s.section = page }, modifier = Modifier.height(44.dp),
                    shape = RoundedCornerShape(10.dp))
            } else {
                Row(Modifier.height(44.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.48f)
                    Icon(page.icon, null, Modifier.size(21.dp), tint = muted)
                    Spacer(Modifier.width(12.dp))
                    Text(page.title, color = muted, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 17.dp))
        Row(Modifier.fillMaxWidth().padding(start = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Роутеры", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            IconButton(enabled = s.ready && !s.busy, onClick = { s.adding = true }) { Icon(Icons.Default.Add, "Новый профиль") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            s.profiles.forEach { p ->
                val chosen = p.id == s.active?.id
                NavigationDrawerItem(selected = chosen, onClick = { s.connect(p) }, shape = RoundedCornerShape(10.dp),
                    icon = { Box(Modifier.size(9.dp).background(if (!chosen) Color.Gray else if (s.client != null)
                        Color(0xff259764) else Color(0xffea9f32), CircleShape)) },
                    label = { Text(p.alias, maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
        }
        if (s.client != null || s.connecting) OutlinedButton(s::disconnect, Modifier.fillMaxWidth()) { Text("Отключиться") }
        val usb = remember { File(System.getProperty("user.home"), "Applications/XKeen USB.app") }
        if (usb.isDirectory) TextButton(onClick = {
            runCatching { ProcessBuilder("/usr/bin/open", usb.path).start() }.onFailure { s.message = "Не удалось открыть XKeen USB" }
        }) { Icon(Icons.Default.Usb, null); Text("  XKeen USB") }
    }
}

@Composable
private fun Welcome(s: DesktopState) {
    val problem = s.mismatch
    val profile = s.active
    if (problem != null && profile != null) {
        KeyReview(profile, problem, s.busy,
            onCancel = { s.disconnect(); s.message = null },
            onConfirm = { s.confirmKey(problem, it) })
        return
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 450.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(Icons.Default.Router, null, Modifier.padding(20.dp).size(52.dp), tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(25.dp))
            Text(when {
                s.connecting -> "Подключение…"
                s.active != null -> "Нет соединения"
                s.profiles.isEmpty() -> "Подключите роутер"
                else -> "Выберите роутер"
            }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(when {
                s.active != null -> s.active!!.alias
                s.profiles.isNotEmpty() -> "Нажмите на имя роутера в боковом меню."
                else -> "Для управления XKeen нужен доступ по SSH к Entware на роутере. Пароль сохранится в Связке ключей macOS."
            }, textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(24.dp))
            if (!s.connecting && s.ready) {
                val active = s.active
                Button(onClick = { if (active == null) s.adding = true else s.connect(active) }, enabled = !s.busy) {
                    Text(if (active != null) "Повторить подключение" else "Добавить роутер")
                }
            }
        }
    }
}

@Composable
internal fun KeyReview(profile: RouterProfile, problem: KeyMismatch, busy: Boolean,
                       onCancel: () -> Unit, onConfirm: (String) -> Unit) {
    var proof by remember(problem) { mutableStateOf("") }
    val verified = problem.matches(proof)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Проверка SSH-ключа", style = MaterialTheme.typography.headlineSmall)
        Text("«${profile.alias}» · ${profile.host}:${profile.port}", fontWeight = FontWeight.SemiBold)
        Text(if (problem.legacy)
            "Старая версия запомнила ключ по адресу и порту. В другой сети этот адрес мог принадлежать другому роутеру."
        else "Ключ отличается от сохранённого в профиле. Проверьте свою сеть, устройство и порт SSH Entware.")
        Text(if (problem.legacy) "Раньше для этого адреса" else "В этом профиле", style = MaterialTheme.typography.labelLarge)
        Text(problem.expected, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
        Text("Получен сейчас · ${problem.algorithm}", style = MaterialTheme.typography.labelLarge)
        Text(problem.received, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
        Text("Вставьте ранее проверенный отпечаток этого роутера из журнала или своей записи. Не копируйте ключ с этого экрана. Если не уверены, нажмите «Отмена».")
        OutlinedTextField(value = proof, onValueChange = { proof = it.trim() }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("Доверенный отпечаток SHA256") },
            isError = proof.isNotBlank() && !verified,
            supportingText = {
                Text(when {
                    proof.isBlank() -> "Пароль здесь не нужен"
                    verified -> "Отпечаток совпал. Изменится только профиль «${profile.alias}»."
                    else -> "Не совпадает. Проверьте профиль, порт и тип ключа."
                })
            })
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onCancel, enabled = !busy) { Text("Отмена") }
            Button(onClick = { onConfirm(proof) }, enabled = verified && !busy) {
                Text("Привязать и подключиться")
            }
        }
    }
}
