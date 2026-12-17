package com.xkeen.android.data.remote

import java.io.*
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.apache.commons.codec.digest.Sha2Crypt

internal enum class UsbMode(val title: String) {
    CLEAN("Новый XKeen"), RESTORE("Из копии /opt"), SIMPLE("Только Zapret2")
}

internal class UsbSource(val title: String, val open: () -> InputStream)
internal data class CheckedUsb(val source: UsbSource, val hash: String, val bytes: Long, val unpacked: Long)

internal fun ByteArray.usbHex() = joinToString("") { "%02x".format(it.toInt() and 255) }

internal object UsbBundle {
    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/usb/$name")) {
        "Не найден комплект. Установите полную сборку приложения."
    }

    fun bundled(mode: UsbMode, auto: Boolean, list: Boolean, password: String): CheckedUsb {
        require(mode != UsbMode.RESTORE)
        val name = if (mode == UsbMode.CLEAN) "clean.tar.gz"
            else (if (auto) "auto" else "v2") + (if (list) "-list" else "-youtube") + ".tar.gz"
        val expected = resource("SHA256SUMS").bufferedReader().useLines { lines ->
            lines.single { it.endsWith("  $name") }.substringBefore(' ')
        }
        val data = resource(name).use { it.readBytes() }
        check(MessageDigest.getInstance("SHA-256").digest(data).usbHex() == expected) { "Повреждён комплект $name" }
        val bytes = if (mode == UsbMode.CLEAN) personalize(data, password) else data
        return inspect(UsbSource(name) { bytes.inputStream() }, mode)
    }

    // The first tar entry is a fixed-size password hash. Its header and size stay unchanged.
    private fun personalize(data: ByteArray, password: String): ByteArray {
        require(password.length in 12..72 && password.all { it.code in 33..126 }) {
            "Новый пароль Entware должен содержать от 12 до 72 печатных символов ASCII без пробелов."
        }
        val random = java.security.SecureRandom()
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789./"
        val salt = (1..16).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        val hash = Sha2Crypt.sha512Crypt(password.toByteArray(), "\$6\$" + salt).toByteArray()
        check(hash.size == 106)
        val output = ByteArrayOutputStream()
        DataInputStream(GZIPInputStream(data.inputStream())).use { input ->
            val header = ByteArray(512).also { input.readFully(it) }
            check(String(header, 0, 10, Charsets.US_ASCII) == "xkeen.seed")
            check(ByteArray(hash.size).also { input.readFully(it) }.all { it == '!'.code.toByte() })
            GZIPOutputStream(output).use { it.write(header); it.write(hash); input.copyTo(it) }
        }
        return output.toByteArray()
    }

    private fun checkArchive(input: DataInputStream, mode: UsbMode): Long {
        val error = if (mode == UsbMode.RESTORE)
            "Нужна полная копия /opt в tar.gz с этого роутера Netcraze (ARM64)."
        else "Комплект повреждён или не подходит для ARM64. Установите полную сборку приложения."
        val entries = mutableMapOf<String, Char>()
        val executables = mutableSetOf<String>()
        val arm = mutableSetOf<String>()
        val header = ByteArray(512)
        val buffer = ByteArray(65536)
        var total = 0L
        var records = 0
        fun field(pos: Int, size: Int): String {
            val end = (pos until pos+size).firstOrNull { header[it].toInt() == 0 } ?: pos+size
            return String(header, pos, end-pos, Charsets.UTF_8)
        }
        fun octal(pos: Int, size: Int) = field(pos, size).trim().toLongOrNull(8)
            ?.takeIf { it >= 0 } ?: throw IllegalArgumentException(error)
        while (true) {
            input.readFully(header)
            if (header.all { it.toInt() == 0 }) break
            val sum = header.indices.sumOf { if (it in 148..155) 32L else header[it].toLong() and 255L }
            require(sum == octal(148, 8) && ++records <= 80000) { error }
            val prefix = if (field(257, 6) == "ustar") field(345, 155) else ""
            val raw = (if (prefix.isEmpty()) "" else "$prefix/") + field(0,100)
            val kind = when (val c = header[156].toInt().toChar()) { '\u0000' -> '0'; else -> c }
            val path = raw.removePrefix("./").trimEnd('/')
            val size = octal(124,12)
            // PAX timestamps are common on Entware. Reject all path, size and link overrides.
            if (kind == 'x') {
                require(size in 1..4096) { error }
                input.readFully(buffer,0,((size+511)/512*512).toInt())
                val data = String(buffer,0,size.toInt(),Charsets.US_ASCII)
                require(data.endsWith("\n")) { error }
                for (row in data.dropLast(1).split('\n')) {
                    require(row.matches(Regex("""[0-9]+ [acm]time=-?[0-9]+([.][0-9]+)?""")) &&
                        row.substringBefore(' ').toIntOrNull() == row.length+1) { error }
                }
                continue
            }
            if (raw == "./" || raw == ".") { require(kind == '5' && size == 0L) { error }; continue }
            require(kind in "025" && (kind == '0' || size == 0L) &&
                path.split('/').none { it in setOf("", ".", "..") } && !path.startsWith('/') &&
                path.none { it.code < 32 || it == '\\' } && path.substringBefore('/') != "install" &&
                entries.put(path, kind) == null) { error }
            if ('/' in path) {
                require(entries[path.substringBeforeLast('/')] == '5') {
                    "Архив не подходит для OPKG. Каждая папка должна идти перед своими файлами."
                }
            }
            if (kind == '2') {
                val target = field(157,100)
                require(target.isNotBlank() && (!target.startsWith("/") || target.startsWith("/opt/"))) { error }
                var depth = if (target.startsWith("/")) 0 else path.count { it == '/' }
                for (piece in target.removePrefix("/opt/").split('/')) {
                    depth += when (piece) { "", "." -> 0; ".." -> -1; else -> 1 }
                    require(depth >= 0) { error }
                }
            }
            require(size <= 1024L*1024*1024) { error }
            total += 512 + ((size+511)/512)*512
            require(total <= 2048L*1024*1024) { "Распакованные данные превышают 2 ГиБ" }
            if (kind == '0' && (octal(100,8) and 73L) != 0L) executables += path
            var left = (size+511)/512*512
            var first = true
            while (left > 0) {
                val n = minOf(buffer.size.toLong(), left).toInt()
                input.readFully(buffer,0,n)
                if (first && size >= 20 && buffer[0].toInt() == 127 && buffer[1].toInt() == 69 &&
                    buffer[2].toInt() == 76 && buffer[3].toInt() == 70 && buffer[4].toInt() == 2 &&
                    buffer[5].toInt() == 1 && buffer[18].toInt() and 255 == 183 && buffer[19].toInt() == 0) arm += path
                first = false
                left -= n
            }
        }
        // Reject concatenated payloads and read through the gzip CRC.
        var padding = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            padding += n
            require(padding <= 1048576 && (0 until n).all { buffer[it].toInt() == 0 }) { error }
        }
        require(padding >= 512) { error }
        fun binaries(vararg paths: String) = paths.all { it in arm && it in executables }
        val rc = "etc/init.d/rc.unslung" in executables
        val valid = when (mode) {
            UsbMode.CLEAN -> binaries("bin/busybox","bin/opkg") && "etc/init.d/doinstall" in executables &&
                "sbin/xkeen" in executables &&
                entries["sbin/_xkeen/04_tools/07_tools_downloaders/01_downloaders_mihomo.sh"] == '0' &&
                entries["xkeen.seed"] == '0'
            UsbMode.RESTORE -> rc && binaries("sbin/mihomo","sbin/xray","bin/opkg") &&
                "sbin/xkeen" in executables && entries["lib/opkg/status"] == '0' &&
                entries["etc/mihomo/config.yaml"] == '0' && executables.any { it.matches(Regex("etc/init.d/S[0-9]{2}xkeen")) }
            UsbMode.SIMPLE -> rc && binaries("sbin/zusb","sbin/nfqws2","bin/busybox") &&
                "etc/passwd" !in entries && "sbin/xkeen" !in entries
        }
        require(valid) { "Не хватает обязательных файлов или не совпадает архитектура ARM64." }
        return total
    }

    fun inspect(source: UsbSource, mode: UsbMode): CheckedUsb {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val unpacked = source.open().use { stream ->
            val counted = object : FilterInputStream(stream) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b,off,len).also {
                    if (it > 0) count += it
                    require(count <= 2147483648L) { "Архив больше 2 ГиБ" }
                }
            }
            DigestInputStream(counted, digest).buffered().use { raw ->
                val tar = DataInputStream(GZIPInputStream(raw, 65536))
                val size = checkArchive(tar, mode)
                check(raw.read() < 0) { "Лишние данные в архиве" }
                size
            }
        }
        return CheckedUsb(source, digest.digest().usbHex(), count, unpacked)
    }
}
