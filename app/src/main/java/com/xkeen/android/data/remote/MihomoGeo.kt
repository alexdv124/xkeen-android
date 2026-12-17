package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.data.ssh.SshResult
import com.xkeen.android.data.ssh.SshConnection

/** Prefer the local XKeen databases on a fresh install. Never overwrite an existing
 * Mihomo database or change an explicitly chosen format. Publish only complete copies. */
internal object MihomoGeo {
    fun command(directory: String, mode: Boolean?): String = """
        set -e
        cd ${MihomoConfigTransaction.shellQuote(directory)}
        seed_geo() {
            src="/opt/etc/xray/dat/${'$'}{1}_v2fly.dat"
            dst="${'$'}1.dat"
            [ -s "${'$'}src" ] || return 0
            [ ! -e "${'$'}dst" ] && [ ! -L "${'$'}dst" ] || return 0
            tmp=$(mktemp "./.xk-geo.XXXXXX")
            trap 'rm -f "${'$'}tmp"' EXIT
            cp "${'$'}src" "${'$'}tmp"
            if ln "${'$'}tmp" "${'$'}dst"; then
                sha256sum "${'$'}dst" | cut -d' ' -f1 > "${'$'}tmp.hash"
                mv -f "${'$'}tmp.hash" ".xkeen-${'$'}dst.sha256"
            else
                test -s "${'$'}dst"
            fi
            rm -f "${'$'}tmp"
            trap - EXIT
        }
        [ -s GeoSite.dat ] || [ -s GeoSite.DAT ] || seed_geo geosite
        mode=${mode ?: "auto"}
        if [ "${'$'}mode" = true ] || { [ "${'$'}mode" = auto ] && [ ! -s Country.mmdb ] && [ ! -s country.mmdb ]; }; then
            [ -s GeoIP.dat ] || seed_geo geoip
            if [ -s geoip.dat ] || [ -s GeoIP.dat ]; then echo DAT; fi
        fi
    """.trimIndent()

    fun geoCommand(path: String, raw: String, update: Boolean): String {
        fun script(name: String) = requireNotNull(javaClass.getResourceAsStream("/$name.sh"))
            .bufferedReader().use { it.readText() }
        val mode = MihomoConfigEditor().geoMode(raw)
        return script("xk-config-lock") + "\n" +
            "cfg=${MihomoConfigTransaction.shellQuote(path)}\n" +
            "dat_mode=${mode ?: "auto"}\nexpected=${sha256Hex(raw)}\n" +
            "action=${if (update) "update" else "inspect"}\n" + script("xk-geo")
    }

    fun result(r: SshResult): Pair<Boolean, String> {
        val fields = Regex("""XK_GEO ([012]) (yes|no)""").matchEntire(r.stdout.trim())
        if (r.exitCode != 0 || fields == null) return false to when (r.exitCode) {
            21 -> "Идёт другое изменение конфигурации. Повторите позже"
            22, 24 -> "Файлы изменились во время проверки. Обновите статус"
            25 -> "Проверка Mihomo не прошла. Прежние базы Mihomo восстановлены"
            29 -> "Ошибка восстановления баз. Проверьте каталог Mihomo перед запуском"
            else -> "Не удалось подтвердить обновление геобаз. Откройте диагностику"
        }
        val (count, changed) = fields.destructured
        return true to when (count) {
            "2" -> "Обе базы Mihomo совпадают с базами XKeen."
            "1" -> "Одна база Mihomo синхронизирована. Вторая остаётся отдельной."
            else -> "Обновлены базы XKeen. Отдельные базы Mihomo не менялись."
        } + if (changed == "yes") " Для применения нажмите «Рестарт» на вкладке «Роутинг»." else ""
    }

    fun xkeenUpdated(result: SshResult): Boolean {
        val text = result.stdout + result.stderr
        return result.exitCode == 0 &&
            !Regex("ошиб|не удалось|невозможно обновить|не обнаружены|error|failed|not found", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
            Regex("завершено|успешно обнов|updated", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    suspend fun prepare(ssh: SshConnection, mode: Boolean?, newPath: String = ""): Boolean {
        val path = RouterCommands(ssh).findMihomoConfigPath().ifBlank { newPath }
        require(path.isNotBlank()) { "Конфиг Mihomo не найден" }
        val result = ssh.exec(command(path.substringBeforeLast('/'), mode), timeout = 60000)
        check(result.exitCode == 0) { "Не удалось подготовить геобазы Mihomo. Проверьте свободное место на флешке" }
        return "DAT" in result.stdout.lines()
    }
}
