package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.domain.model.ProxyCore
import java.util.UUID
import kotlinx.coroutines.CancellationException

internal enum class GeoAction(val id: String, val title: String) {
    UPDATE("update", "Обновить базы XKeen"),
    SYNC("sync", "Синхронизировать базы Mihomo")
}

internal data class GeoStatus(
    val action: GeoAction? = null,
    val phase: String = "idle",
    val logs: Map<GeoAction, String> = emptyMap(),
    val files: String = ""
) {
    val running get() = phase == "running"
    val canSync get() = (phase == "done" || action == GeoAction.SYNC && phase == "failed") && "доступна синхронизация" in files
    val lastLine get() = logs[action]?.lineSequence()?.lastOrNull().orEmpty()
}

internal class GeoUpdates(private val ssh: SshConnection) {
    companion object {
        private const val BASE = "base=/opt/etc/xkeen-android/geo\n"
        private fun script(name: String) = requireNotNull(javaClass.getResourceAsStream("/xk-$name.sh"))
            .bufferedReader().use { it.readText() } + "\n"

        private fun settings(path: String, raw: String): String {
            val mode = if (path.isBlank()) null else MihomoConfigEditor().geoMode(raw)
            return BASE + "cfg=${MihomoConfigTransaction.shellQuote(path)}\ndat_mode=${mode ?: "auto"}\n" +
                "expected=${sha256Hex(raw)}\n"
        }

        fun inspect(path: String, raw: String) =
            settings(path, raw) + script("geo") + "set -e\ninspect_geo"

        fun worker(action: GeoAction, core: ProxyCore, path: String, raw: String, file: String): String {
            require(core != ProxyCore.UNKNOWN && (core == ProxyCore.MIHOMO || action == GeoAction.UPDATE))
            require(core != ProxyCore.MIHOMO || path.startsWith('/'))
            return settings(path, raw) + "core=${core.cliName}\naction=${action.id}\n" +
                "ack=${MihomoConfigTransaction.shellQuote("$file.ack")}\n" +
                script("config-lock") + script("geo") + script("geo-worker")
        }

        fun launch(file: String) = "worker=${MihomoConfigTransaction.shellQuote(file)}\n" + script("geo-start")
        fun statusCommand() = BASE + script("config-lock") + script("geo-status")

        private val ansi = Regex("""\u001B\[[0-?]*[ -/]*[@-~]""")
        private val sensitive = Regex("""(?i)(authorization|secret|password|token|bearer|пароль|://)""")
        fun parse(output: String): GeoStatus {
            val lines = output.lines()
            val header = Regex("XK_GEO (none|sync|update) (idle|running|failed|warning|done|interrupted)")
                .matchEntire(lines.first())
            check(header != null && lines.lastOrNull { it.isNotBlank() } == "XK_END")
            val (id, phase) = header.destructured
            val logs = GeoAction.entries.associateWith { op ->
                lines.filter { it.startsWith(op.id + " ") }.map {
                    it.substringAfter(' ').replace(ansi, "").filterNot(Char::isISOControl).trim()
                }.filter { it.isNotBlank() && !sensitive.containsMatchIn(it) }
                    .takeLast(200).joinToString("\n") { it.take(350) }
            }.filterValues { it.isNotBlank() }
            return GeoStatus(GeoAction.entries.find { it.id == id }, phase, logs)
        }
    }

    suspend fun status(core: ProxyCore): GeoStatus {
        val r = ssh.exec(statusCommand())
        check(r.exitCode == 0)
        val status = parse(r.stdout)
        if (status.running || core != ProxyCore.MIHOMO) return status
        // A damaged or unavailable YAML file must not hide the last job log.
        return try {
            val path = RouterCommands(ssh).findMihomoConfigPath()
            if (path.isBlank()) return status.copy(files = "Конфиг Mihomo не найден")
            val files = ssh.exec(inspect(path, ssh.readFile(path)), 30000)
            check(files.exitCode == 0)
            status.copy(files = files.stdout.trim())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            status.copy(files = "Не удалось сравнить базы Mihomo. Проверьте подключение и конфигурацию.")
        }
    }

    suspend fun start(action: GeoAction, core: ProxyCore) {
        val state = RouterCommands(ssh).getCoreState()
        check(state.activeRunning && state.activeCore == core) { "Проверьте, какое ядро запущено, и откройте роутинг заново." }
        val path = if (core == ProxyCore.MIHOMO) state.mihomoConfigPath else ""
        val raw = if (path.isNotBlank()) ssh.readFile(path) else ""
        val file = "/tmp/xk-geo-${UUID.randomUUID()}.sh"
        ssh.writeFileB64(file, worker(action, core, path, raw, file))
        val result = ssh.exec(launch(file))
        check(result.stdout.trim() != "busy") { "Уже идёт изменение конфигурации. Повторите позже." }
        check(result.exitCode == 0 && result.stdout.trim() == "started") {
            "Запуск не подтверждён. Проверьте состояние перед повтором."
        }
    }
}
