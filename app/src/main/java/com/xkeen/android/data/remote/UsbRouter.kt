package com.xkeen.android.data.remote

import com.jcraft.jsch.*
import com.xkeen.android.data.ssh.RouterSocketFactory
import com.xkeen.android.data.ssh.isRouterLanIp
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Uses the firmware's file server, independently of the Entware root account. */
internal class UsbRouter(val host: String, private val port: Int, private val user: String) {
    init {
        require(isRouterLanIp(host)) { "Укажите локальный IPv4 роутера" }
        require(port in 1..65535 && user.isNotBlank() && user.none { it.code < 32 }) { "Проверьте логин и порт SFTP" }
    }

    private class Pin(val approved: String?) : HostKeyRepository by JSch().hostKeyRepository {
        var presented = ""
        override fun check(host: String, key: ByteArray): Int {
            presented = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(key))
            return if (approved == presented) HostKeyRepository.OK else HostKeyRepository.NOT_INCLUDED
        }
    }

    private fun session(pin: Pin, password: String?): Session {
        val jsch = JSch()
        jsch.setHostKeyRepository(pin)
        return jsch.getSession(user,host,port).apply {
            setSocketFactory(RouterSocketFactory(if (password == null) 10000 else 12000))
            setConfig("StrictHostKeyChecking","yes")
            setConfig("PreferredAuthentications","password,keyboard-interactive")
            setServerAliveInterval(15000)
            if (password != null) setPassword(password)
        }
    }

    fun fingerprint(): String {
        val pin = Pin(null)
        val s = session(pin, null)
        try { s.connect(10000) }
        catch (e: JSchException) {
            check(pin.presented.isNotEmpty()) { "Нет ответа SSH. Проверьте адрес, порт и встроенный SFTP роутера." }
        } finally { s.disconnect() }
        return pin.presented
    }

    fun <T> access(key: String, password: String, action: (UsbDisk) -> T): T {
        require(key.isNotEmpty() && password.isNotEmpty())
        val pin = Pin(key)
        val s = session(pin, password)
        try {
            s.connect(12000)
            val channel = s.openChannel("sftp") as ChannelSftp
            channel.connect(10000)
            return action(UsbDisk(channel, s))
        } catch (e: JSchException) {
            error(when {
                pin.presented.isNotEmpty() && pin.presented != key -> "Изменился ключ роутера. Подключение остановлено."
                e.message?.contains("Auth fail") == true -> "Проверьте учётную запись роутера, пароль и доступ SFTP."
                else -> "Не удалось подключиться. Проверьте встроенный SFTP, порт и локальную сеть."
            })
        } catch (e: SftpException) {
            error("Вход выполнен. Ошибка SFTP ${e.id} при работе с USB. Проверьте права на чтение и запись. До успешной проверки не включайте OPKG.")
        } finally { s.disconnect() }
    }
}

internal data class UsbVolume(val path: String, val modified: Int, val free: Long?) {
    val name get() = path.substringAfterLast('/')
}

internal object UsbPaths {
    val mounts = listOf("/tmp/mnt", "/mnt")
    private val leaf = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_ .():-]{0,126}""")
    private val reserved = setOf("opt","lost+found","install","etc","bin","lib","tmp","sbin","var",
        "usr","root","home","sys","proc","mnt","dev","run","boot","media","srv","rom","overlay","lib64")

    fun volume(path: String): Boolean {
        val parent = path.substringBeforeLast('/', "?")
        val name = path.substringAfterLast('/')
        return (parent.isEmpty() || parent in mounts) && name.matches(leaf) && name.lowercase() !in reserved
    }

    fun home(raw: String) = raw.trimEnd('/').ifEmpty { "/" }
}

internal enum class UsbModel(val title: String, val code: String) {
    DSL("Hopper DSL", "NC-3611"),
    LTE("Hopper 4G+", "NC-2312");

    val label get() = "$title $code"

    // An SFTP-only account may not have access to the firmware CLI.
    fun verify(output: String): Boolean {
        val codes = Regex("""(?i)\b(?:NC|KN)-\d+[A-Z0-9_-]*\b""").findAll(output)
            .map { it.value.uppercase() }.toSet()
        if (codes.isEmpty()) return false
        check(codes == setOf(code)) {
            "Роутер сообщил ${codes.joinToString()}. Выбрана модель $label. Проверьте IP и наклейку на корпусе."
        }
        return true
    }
}

internal data class UsbScan(val model: UsbModel, val detected: Boolean, val disks: List<UsbVolume>)

internal class UsbDisk(private val channel: ChannelSftp, private val session: Session) {
    // Some SFTP-only users do not have CLI rights. An explicit model confirmation is then required.
    private fun detect(model: UsbModel): Boolean {
        val output = ByteArrayOutputStream()
        val command = session.openChannel("exec") as ChannelExec
        try {
            command.setCommand("show version")
            command.outputStream = output
            command.connect(3000)
            val start = System.nanoTime()
            while (!command.isClosed && System.nanoTime()-start < TimeUnit.SECONDS.toNanos(3)) Thread.sleep(30)
        } catch (_: JSchException) { return false }
        finally { command.disconnect() }
        return model.verify(output.toString("UTF-8"))
    }

    private fun list(path: String) = channel.ls(path).filter { it.filename != "." && it.filename != ".." }
    private fun free(path: String): Long? = try {
        channel.statVFS(path).let { it.fragmentSize * it.availBlocks }.takeIf { it >= 0 }
    } catch (_: SftpException) { null }

    private fun empty(path: String, except: String? = null) = list(path).all {
        !it.attrs.isLink && it.attrs.isDir && (it.filename == "lost+found" || it.filename == except)
    }

    private fun inspect(path: String): UsbVolume? {
        if (!UsbPaths.volume(path)) return null
        val attr = channel.lstat(path)
        if (attr.isLink || !attr.isDir || !empty(path)) return null
        return UsbVolume(path, attr.mTime, free(path))
    }

    private fun discover(): List<UsbVolume> {
        // NDMS can grant access to a single mount while denying even STAT on its parent.
        val home = try { UsbPaths.home(channel.pwd()) } catch (_: SftpException) { null }
        if (home != null && UsbPaths.volume(home)) return listOfNotNull(inspect(home))
        check(home == null || home == "/" || home in UsbPaths.mounts) {
            "Вход выполнен. Выберите корень флешки в качестве домашнего каталога SFTP и каталога пользователя, без вложенных папок."
        }

        val parents = when (home) {
            in UsbPaths.mounts -> listOfNotNull(home)
            else -> UsbPaths.mounts + "/"
        }
        var failure: SftpException? = null
        for (parent in parents) {
            val entries = try { list(parent) } catch (e: SftpException) {
                if (failure == null || e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) failure = e
                continue
            }
            // A virtual SFTP root can contain volumes. Never offer system folders on a real root.
            if (parent == "/" && entries.any { it.filename in setOf("bin","etc","proc","sys","mnt","tmp","dev","opt") }) {
                error("Вход выполнен. Укажите корень флешки в настройках SFTP и в строке пользователя.")
            }
            var unreadable: SftpException? = null
            val disks = entries.mapNotNull { item ->
                if (!item.attrs.isDir || item.attrs.isLink) return@mapNotNull null
                try { inspect(parent.trimEnd('/') + "/" + item.filename) }
                catch (e: SftpException) { unreadable = e; null }
            }
            if (disks.isEmpty()) unreadable?.let { throw it }
            return disks
        }
        throw checkNotNull(failure)
    }

    fun scan(model: UsbModel): UsbScan {
        val detected = detect(model)
        val disks = try { discover() } catch (e: SftpException) {
            val reason = when (e.id) {
                ChannelSftp.SSH_FX_PERMISSION_DENIED -> "Нет прав на чтение каталога флешки."
                ChannelSftp.SSH_FX_NO_SUCH_FILE -> "Каталог флешки не найден."
                ChannelSftp.SSH_FX_CONNECTION_LOST, ChannelSftp.SSH_FX_NO_CONNECTION -> "Соединение прервано."
                else -> "Не удалось прочитать каталог флешки."
            }
            error("Вход выполнен. $reason SFTP ${e.id}. Проверьте домашний каталог и права пользователя в «Личном облаке».")
        }
        return UsbScan(model, detected, disks)
    }

    fun upload(scan: UsbScan, volume: UsbVolume, bundle: CheckedUsb, progress: (Int) -> Unit) {
        require(volume in scan.disks)
        check(detect(scan.model) || !scan.detected) {
            "Не удалось повторно определить модель. Обновите список разделов."
        }
        require(UsbPaths.volume(volume.path))
        val root = volume.path
        val attr = channel.lstat(root)
        check(attr.isDir && !attr.isLink && attr.mTime == volume.modified && empty(root)) {
            "Раздел изменился или уже содержит файлы. Обновите список."
        }
        val needed = bundle.bytes + bundle.unpacked + 128L*1024*1024
        val space = free(root)
        check(space == null || space >= needed) { "Недостаточно места для архива и установки." }
        val leaf = "xk-upload-" + UUID.randomUUID()
        val stage = "$root/$leaf"
        val file = "$stage/xkeen-usb.tar.gz"
        // Keep OPKG unaware of the upload until the remote bytes have been read back.
        channel.mkdir(stage)
        var published = false
        try {
            val buffer = ByteArray(65536)
            var count = 0L
            var last = -1
            fun update() {
                val value = (count*50 / bundle.bytes).toInt()
                if (last != value) { last = value; progress(value) }
            }
            bundle.source.open().use { src ->
                channel.put(file).use { dst ->
                    while (true) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= bundle.bytes) { "Исходный файл изменился" }
                        dst.write(buffer,0,n)
                        update()
                    }
                }
            }
            check(count == bundle.bytes && channel.lstat(file).size == bundle.bytes) { "Записан неполный архив" }
            val digest = MessageDigest.getInstance("SHA-256")
            channel.get(file).use { remote ->
                while (true) {
                    val n = remote.read(buffer)
                    if (n < 0) break
                    digest.update(buffer,0,n)
                    count += n
                    check(count <= bundle.bytes*2)
                    update()
                }
            }
            check(count == bundle.bytes*2 && digest.digest().usbHex() == bundle.hash) { "Контрольная сумма записи не совпала" }
            check(empty(root,leaf) && list(stage).singleOrNull()?.let {
                !it.attrs.isLink && it.attrs.isReg && it.filename == "xkeen-usb.tar.gz"
            } == true) { "Содержимое флешки изменилось во время записи" }
            channel.rename(stage, "$root/install")
            published = true
        } finally {
            if (!published) {
                runCatching { channel.rm(file) }
                runCatching { channel.rmdir(stage) }
            }
        }
    }

    fun installed(volume: UsbVolume, mode: UsbMode): String {
        require(UsbPaths.volume(volume.path))
        val dir = volume.path
        val paths = when (mode) {
            UsbMode.SIMPLE -> listOf("sbin/zusb","sbin/nfqws2","etc/init.d/rc.unslung")
            else -> listOf("sbin/xkeen","sbin/xray","sbin/mihomo","etc/init.d/rc.unslung")
        }
        if (mode == UsbMode.CLEAN) {
            val result = try {
                channel.get("$dir/xkeen-usb.status").use { stream ->
                    val bytes = ByteArrayOutputStream()
                    while (bytes.size() < 40) {
                        val ch = stream.read()
                        if (ch < 0 || ch == 10) break
                        bytes.write(ch)
                    }
                    bytes.toString("US-ASCII").trim()
                }
            } catch (e: SftpException) {
                if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
                null
            }
            when (result) {
                "READY" -> Unit
                "ENTWARE_INSTALLING" -> return "Запущена установка Entware. Проверьте журнал и повторите проверку через минуту."
                "INSTALLING" -> return "Entware установлен. Запущена установка XKeen и ядер. Повторите проверку через минуту."
                "UNPACK_ERROR" -> error("Entware установлен, но архив XKeen распакован не полностью. Не форматируйте накопитель.")
                "PACKAGES_ERROR" -> error("Не удалось загрузить пакеты Entware. Проверьте интернет и /opt/tmp/xkeen-usb.log.")
                "PASSWORD_ERROR" -> error("Не удалось установить пароль Entware. Проверьте системный журнал XKeenUSB.")
                "INSTALL_ERROR" -> error("Ошибка установки XKeen. Проверьте журнал XKeenUSB и /opt/tmp/xkeen-usb.log.")
                else -> return "Нет отметки о запуске. В «Управление → OPKG» проверьте, что флешка выбрана и настройки сохранены. Если уже выбрана, проверьте журнал роутера."
            }
        }
        check(paths.all { runCatching { channel.stat("$dir/$it").let { a -> a.isReg && a.size > 0 } }.getOrDefault(false) }) {
            "Часть файлов пока не видна. Проверьте OPKG, журнал и права SFTP."
        }
        return "Файлы установлены. Запуск службы и доступ в интернет проверьте по инструкции ниже."
    }
}
