package com.xkeen.android.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.xkeen.android.data.remote.*
import kotlinx.coroutines.*

@Composable
internal fun UsbWizard(initialHost: String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var step by remember { mutableStateOf(0) }
    val scroll = rememberScrollState()
    LaunchedEffect(step) { scroll.scrollTo(0) }
    var mode by remember { mutableStateOf(UsbMode.CLEAN) }
    var auto by remember { mutableStateOf(true) }
    var list by remember { mutableStateOf(false) }
    var backup by remember { mutableStateOf<UsbSource?>(null) }
    val pick = usbPicker { backup = it }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var host by remember { mutableStateOf(initialHost.ifBlank { "192.168.1.1" }) }
    var port by remember { mutableStateOf("22") }
    var user by remember { mutableStateOf("admin") }
    var secret by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf("") }
    var bundle by remember { mutableStateOf<CheckedUsb?>(null) }
    var model by remember { mutableStateOf<UsbModel?>(null) }
    var manualConfirmation by remember { mutableStateOf(false) }
    var scan by remember { mutableStateOf<UsbScan?>(null) }
    var volume by remember { mutableStateOf<UsbVolume?>(null) }
    var typed by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var percent by remember { mutableIntStateOf(-1) }
    var problem by remember { mutableStateOf("") }
    var checkMessage by remember { mutableStateOf("") }

    fun router() = UsbRouter(host,port.toIntOrNull() ?: 0,user)
    fun runJob(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                problem = when (e) {
                    is IllegalArgumentException, is IllegalStateException -> e.message.orEmpty().ifBlank { "Проверьте параметры и повторите." }
                    else -> "Не удалось прочитать данные. Проверьте файл, сеть и права доступа к накопителю."
                }
            } finally { busy = false; percent = -1 }
        }
    }
    fun web() {
        runCatching { uri.openUri("http://${router().host}/") }
            .onFailure { problem = "Проверьте IP. Панель управления можно открыть вручную в браузере." }
    }
    fun proceed() = runJob {
        when (step) {
            0 -> {
                val source = backup
                val checked = withContext(Dispatchers.IO) {
                    if (mode == UsbMode.RESTORE) UsbBundle.inspect(requireNotNull(source),mode)
                    else UsbBundle.bundled(mode,auto,list,password)
                }
                bundle = checked
                step = 1
            }
            1 -> { router(); step = 2 }
            2 -> {
                val endpoint = router()
                if (fingerprint.isBlank()) {
                    fingerprint = withContext(Dispatchers.IO) { endpoint.fingerprint() }
                } else {
                    val selected = checkNotNull(model)
                    val result = withContext(Dispatchers.IO) { endpoint.access(fingerprint,secret) { it.scan(selected) } }
                    check(result.disks.isNotEmpty()) {
                        "Нет доступных пустых разделов. Проверьте SFTP, права на корень флешки и что OPKG ещё не подключён."
                    }
                    scan = result
                    manualConfirmation = false
                    volume = null
                    typed = ""
                    step = 3
                }
            }
            3 -> {
                val endpoint = router()
                val target = checkNotNull(volume)
                val checked = checkNotNull(scan)
                check(typed == target.name && ready && checked.model == model && (checked.detected || manualConfirmation))
                val kit = checkNotNull(bundle)
                percent = 0
                withContext(Dispatchers.IO) {
                    endpoint.access(fingerprint,secret) { disk ->
                        disk.upload(checked,target,kit) { p ->
                            ensureActive()
                            scope.launch { percent = p }
                        }
                    }
                }
                password = ""; repeat = ""
                step = 4
            }
            4 -> {
                val endpoint = router()
                checkMessage = ""
                checkMessage = withContext(Dispatchers.IO) {
                    endpoint.access(fingerprint,secret) { it.installed(checkNotNull(volume),mode) }
                }
            }
        }
    }
    val allowed = when (step) {
        0 -> when (mode) {
            UsbMode.CLEAN -> password.length >= 12 && password == repeat
            UsbMode.RESTORE -> backup != null
            else -> true
        }
        1 -> ready && model != null
        2 -> fingerprint.isEmpty() || secret.isNotEmpty()
        3 -> typed.isNotBlank() && typed == volume?.name && (scan?.detected == true || manualConfirmation)
        else -> true
    }
    val label = when (step) {
        0 -> "Проверить комплект"
        1 -> "К подключению"
        2 -> if (fingerprint.isEmpty()) "Получить ключ" else "Доверяю, найти флешку"
        3 -> "Записать на USB"
        else -> "Проверить файлы"
    }
    AlertDialog(onDismissRequest = { if (!busy) close() },
        title = { Text("${step+1}/5 · " + listOf("Комплект", "Подготовка USB", "Вход по SFTP", "Запись", "Запуск OPKG")[step]) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f,fill=false).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (step) {
                        0 -> {
                            Text("Netcraze Hopper DSL (NC-3611) и Hopper 4G+ (NC-2312). Нужны NDMS 5.1 или новее и пустая флешка от 1 ГБ.")
                            UsbMode.entries.forEach { option ->
                                FilterChip(selected = option == mode, enabled = !busy,
                                    onClick = { mode = option; problem = "" }, label = { Text(option.title) })
                            }
                            when (mode) {
                                UsbMode.CLEAN -> {
                                    Text("Entware и XKeen 2.2 загрузят Xray и Mihomo через интернет. Запишите новый пароль root. Он нужен для входа в Entware после установки.")
                                    UsbField("Новый пароль Entware",password,!busy,true) { password = it }
                                    UsbField("Повторите пароль",repeat,!busy,true) { repeat = it }
                                    Text("12–72 знака. Латинские буквы, цифры и символы без пробелов.",style=MaterialTheme.typography.bodySmall)
                                    if (repeat.isNotEmpty() && password != repeat) Text("Пароли не совпадают")
                                }
                                UsbMode.RESTORE -> {
                                    Text("Выберите свою полную копию /opt в tar.gz для этого роутера. В ней есть ключи и подписки. Используйте только доверенный архив.")
                                    OutlinedButton(pick,enabled=!busy) { Text(backup?.title ?: "Выбрать архив") }
                                }
                                UsbMode.SIMPLE -> {
                                    Text("Без VPN. Работает в основной сети IPv4. Для начала лучше ограничиться YouTube.")
                                    UsbToggle("Автоподбор стратегии", auto, !busy) { auto = it }
                                    if (!auto) Text("Выбрана наша стратегия V2.")
                                    UsbToggle("YouTube и расширенный список",list,!busy) { list = it }
                                    if (!list) Text("Только YouTube")
                                }
                            }
                            Text("Проверка проходит на этом устройстве без подключения к роутеру.",style=MaterialTheme.typography.bodySmall)
                        }
                        1 -> {
                            Text("Комплект проверен · ${bundle!!.bytes / 1048576} МБ",fontWeight=FontWeight.SemiBold)
                            if (mode == UsbMode.RESTORE) SelectionContainer { Text("Сверьте SHA-256 с файлом .sha256\n${bundle!!.hash}") }
                            Text("Выберите модель по индексу на наклейке снизу. Если индекс другой, остановитесь.")
                            UsbModel.entries.forEach { option ->
                                FilterChip(selected = model == option, enabled = !busy,
                                    onClick = { model = option; ready = false; problem = "" },
                                    label = { Text(option.label) })
                            }
                            if (model == UsbModel.LTE) {
                                Text("Подключитесь к Wi-Fi нового Hopper 4G+. Проверьте, что интернет через SIM-карту или кабель уже работает. Для проверки выключите мобильные данные на телефоне.")
                            }
                            UsbField("IP роутера",host,!busy) { host = it.trim(); ready = false; fingerprint = "" }
                            OutlinedButton(::web,enabled=!busy) { Text("Открыть панель роутера") }
                            Text("1. Сохраните настройки роутера и сфотографируйте страницу OPKG. Если меняете флешку, выключите роутер, замените её и включите питание. Для новой установки подключите только пустую флешку.")
                            Text("2. В «Управление → Настройки системы → Изменить набор компонентов» включите USB, Ext и утилиты EXT4, поддержку открытых пакетов и SFTP-сервер. Дождитесь перезагрузки.")
                            if (mode == UsbMode.SIMPLE) Text("Проверьте наличие NFQUEUE и IPset в Netfilter.")
                            Text("3. В «Накопители и устройства» сверьте размер и модель новой флешки. Форматирование удалит все данные выбранного раздела.",color=MaterialTheme.colorScheme.error)
                            Text("Выберите EXT4. Если разделов нет, инициализируйте только пустой диск с EXT4. Пока не выбирайте накопитель в OPKG.")
                            Text("4. В «Приложения → Личное облако» включите SFTP только для домашней сети. В «Домашнем каталоге» и в строке своего пользователя выберите корень новой флешки. Разрешите чтение и запись. Отключите гостевой доступ и общий доступ к диску для других пользователей.")
                            UsbToggle("Сверил модель и IP. Подключена только новая пустая флешка EXT4, она не выбрана в OPKG",ready,!busy && model != null) { ready = it }
                        }
                        2 -> {
                            Text("Встроенный SFTP · $host",fontWeight=FontWeight.SemiBold)
                            Text("Здесь нужны логин и пароль веб-интерфейса роутера с доступом SFTP. Для Entware будет другой вход.")
                            UsbField("Порт SSH роутера",port,!busy) { port=it.trim(); fingerprint="" }
                            UsbField("Пользователь",user,!busy) { user=it.trim(); fingerprint="" }
                            if (fingerprint.isNotEmpty()) {
                                Text("Сверьте отпечаток ключа роутера перед отправкой пароля.")
                                SelectionContainer { Text(fingerprint) }
                                UsbField("Пароль роутера",secret,!busy,true) { secret=it }
                            }
                        }
                        3 -> {
                            Text("$host · ${mode.title}", fontWeight=FontWeight.SemiBold)
                            val result = checkNotNull(scan)
                            if (result.detected) Text("Роутер подтвердил модель ${result.model.label}.")
                            else {
                                Text("Модель не определилась. Ещё раз проверьте IP и наклейку на корпусе.")
                                UsbToggle("На наклейке указано ${result.model.label}", manualConfirmation, !busy) {
                                    manualConfirmation = it
                                }
                            }
                            Text("Выберите пустой раздел. SFTP может показать UUID вместо метки. Сверьте раздел с панелью роутера. Если сомневаетесь, остановитесь.")
                            result.disks.forEach { disk ->
                                FilterChip(selected=disk == volume,enabled=!busy,
                                    onClick={ volume=disk; typed="" },label={ Text(disk.name + (disk.free?.let { " · свободно ${it/1048576} МБ" } ?: "")) })
                            }
                            volume?.let {
                                Text("Путь SFTP · ${it.path}")
                                SelectionContainer { Text(it.name) }
                                UsbField("Введите имя или UUID выше",typed,!busy) { typed=it }
                            }
                            Text("После обратного чтения и сверки SHA-256 появится папка install. Не включайте OPKG до окончания записи.")
                        }
                        4 -> {
                            Text("Запись проверена · ${volume!!.name}",fontWeight=FontWeight.SemiBold)
                            Text("После сохранения настроек OPKG начнётся установка. Не выключайте роутер и не извлекайте флешку.")
                            OutlinedButton(::web) { Text("Открыть панель роутера") }
                            if (mode == UsbMode.CLEAN) {
                                Text("Откройте «Интернет → Приоритеты подключений → Политики доступа в интернет». Создайте политику XKeen. Устройства пока оставьте в прежней политике.")
                                Text(if (model == UsbModel.LTE)
                                    "Для SIM-карты отметьте подключение встроенного модема 4G/LTE. Для кабеля выберите подключение проводного провайдера. Оставьте только нужный канал, чтобы избежать лишних расходов на мобильный трафик."
                                else "Отметьте действующее подключение провайдера по DSL или кабелю.")
                                Text("Сохраните политику. Проверьте «Интернет-фильтры → Настройка DNS». Мастер не меняет политики и DNS.")
                            }
                            Text("В «Управление → OPKG» выберите проверенную флешку. Проверьте доступ для вашей учётной записи. " +
                                if (mode == UsbMode.CLEAN) "Оставьте initrc пустым для первого запуска и сохраните. Дождитесь XKeenUSB READY в системном журнале. Установка может занять несколько минут."
                                else "Укажите /opt/etc/init.d/rc.unslung в поле initrc. Сохраните настройки и дождитесь распаковки.")
                            Text(when(mode) {
                                UsbMode.CLEAN -> "Добавьте роутер в приложении с логином root и новым паролем. Порт Entware указан в журнале, обычно 222. Настройте серверы, запустите нужное ядро и на вкладке «Применение политик» переведите в XKeen одно тестовое устройство. После проверки откройте «Статус», включите «Автозапуск XKeen» и обновите статус. Проверьте, что переключатель остался включён."
                                UsbMode.RESTORE -> "Используйте данные SSH из резервной копии. На том же роутере оставьте прежние политики и DNS. Проверьте статус и работу VPN."
                                UsbMode.SIMPLE -> "В журнале найдите XKeenUSB ready. Оставьте обычную политику доступа без VPN и проверьте YouTube."
                            })
                            Text("Проверьте файлы и закройте временный доступ SFTP. Для отката верните прежнюю политику и отключите новый раздел в OPKG. Если была старая флешка, выключите роутер, верните её и проверьте выбор раздела и initrc в OPKG.")
                        }
                    }
                }
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (percent >= 0) (if (percent < 50) "Запись" else "Сверка") + " · $percent%" else "Подождите…")
                }
                if (checkMessage.isNotEmpty()) Text(checkMessage, color=MaterialTheme.colorScheme.primary)
                if (problem.isNotBlank()) Text(problem,color=MaterialTheme.colorScheme.error)
                if (!busy && step in 1..3) TextButton(onClick = {
                    problem = ""; step--; fingerprint=""; secret=""; typed=""
                    if (step == 0) { bundle=null; ready=false }
                }) { Text("← Назад") }
            }
        },
        confirmButton = { Button(onClick={ proceed() }, enabled=allowed && !busy) { Text(label) } },
        dismissButton = { TextButton(onClick=close,enabled=!busy) { Text("Закрыть") } })
}

@Composable
private fun UsbField(title: String, value: String, enabled: Boolean, hide: Boolean=false, update: (String) -> Unit) {
    OutlinedTextField(value,update,Modifier.fillMaxWidth(),label={Text(title)},singleLine=true,
        enabled=enabled,visualTransformation=if (hide) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
private fun UsbToggle(title: String, value: Boolean, enabled: Boolean, update: (Boolean) -> Unit) {
    Row(verticalAlignment=Alignment.CenterVertically) {
        Checkbox(value,update,enabled=enabled)
        Text(title)
    }
}
