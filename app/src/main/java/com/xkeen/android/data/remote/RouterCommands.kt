package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.domain.model.ConfigTestResult
import com.xkeen.android.domain.model.CoreState
import com.xkeen.android.domain.model.CoreSwitchResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.xkeen.android.domain.model.ObservatoryState
import com.xkeen.android.domain.model.ProxyCore
import com.xkeen.android.domain.model.RouterStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Paths {
    const val CONFIGS_DIR = "/opt/etc/xray/configs"
    const val MIHOMO_DIR = "/opt/etc/mihomo"
    const val MIHOMO_CONFIG = "$MIHOMO_DIR/config.yaml"
    const val LOG_DIR = "/opt/var/log/xray"
    const val OUTBOUNDS = "$CONFIGS_DIR/04_outbounds.json"
    const val ROUTING = "$CONFIGS_DIR/05_routing.json"
    const val OBSERVATORY = "$CONFIGS_DIR/07_observatory.json"
}

internal fun dnsAnswers(output: String): List<String> {
    val answers = output.lineSequence().dropWhile { !it.trimStart().startsWith("Name:", true) }
    val address = Regex("""^\s*Address(?:\s+\d+)?:\s+([0-9a-fA-F:.]+)(?:\s|$)""")
    return answers.mapNotNull { address.find(it)?.groupValues?.get(1) }.distinct().toList()
}

class RouterCommands(private val ssh: SshConnection) {

    private companion object {
        const val MIHOMO_BACKUP_NAME = "mihomo-config.yaml"
        val BACKUP_NAME = Regex("""^\d{8}_\d{6}$""")
    }

    private data class ProcessInfo(
        val running: Boolean = false,
        val pid: String = "",
        val mem: String = ""
    )

    /** Parses "PID RSS_KB" — resident memory, not the multi-GB virtual size Go processes show in ps. */
    private fun parseProcessInfo(out: String): ProcessInfo {
        val line = out.lineSequence().firstOrNull { it.isNotBlank() } ?: return ProcessInfo()
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.firstOrNull()?.toIntOrNull()?.let { it > 0 } != true) return ProcessInfo()
        val rssKb = parts.getOrNull(1)?.toLongOrNull()
        return ProcessInfo(
            running = true,
            pid = parts.getOrElse(0) { "" },
            mem = rssKb?.let { "${(it + 512) / 1024} МБ" }.orEmpty()
        )
    }

    private suspend fun getProcessInfo(processName: String): ProcessInfo {
        val out = ssh.exec(
            "pid=\"\$(pidof $processName 2>/dev/null | cut -d' ' -f1)\"; " +
                "if [ -n \"\$pid\" ]; then " +
                "echo \"\$pid \$(awk '/^VmRSS:/{print \$2}' /proc/\$pid/status 2>/dev/null)\"; " +
                "fi"
        ).stdout
        return parseProcessInfo(out)
    }

    private fun cleanTerminalOutput(out: String): String {
        return out
            .replace(Regex("${27.toChar()}\\[[0-?]*[ -/]*[@-~]"), "")
            .replace(Regex("\\[(?:\\d{1,2})?m"), "")
            .replace("[H[J", "")
            .trim()
    }

    internal suspend fun waitForCore(target: ProxyCore, attempts: Int = 10): CoreState {
        var latest = getCoreState(withConfigTests = false)
        repeat(attempts) {
            val running = when (target) {
                ProxyCore.XRAY -> latest.xrayRunning
                ProxyCore.MIHOMO -> latest.mihomoRunning
                ProxyCore.UNKNOWN -> latest.activeRunning
            }
            if (latest.activeCore == target && running) return latest
            delay(2500)
            latest = getCoreState(withConfigTests = false)
        }
        return latest
    }

    private suspend fun selectedService(): ProxyCore {
        val result = ssh.exec(XkeenService.configuredCore)
        return if (result.exitCode == 0) ProxyCore.fromCliName(result.stdout.trim()) else ProxyCore.UNKNOWN
    }

    suspend fun getStatus(): RouterStatus {
        var status = RouterStatus()

        val coreState = getCoreState()
        val activeInfo = when (coreState.activeCore) {
            ProxyCore.XRAY -> ProcessInfo(coreState.xrayRunning, coreState.xrayPid, coreState.xrayMem)
            ProxyCore.MIHOMO -> ProcessInfo(coreState.mihomoRunning, coreState.mihomoPid, coreState.mihomoMem)
            ProxyCore.UNKNOWN -> {
                if (coreState.xrayRunning) ProcessInfo(true, coreState.xrayPid, coreState.xrayMem)
                else ProcessInfo(coreState.mihomoRunning, coreState.mihomoPid, coreState.mihomoMem)
            }
        }
        status = status.copy(
            xrayRunning = coreState.xrayRunning,
            xrayPid = coreState.xrayPid,
            xrayMem = coreState.xrayMem,
            activeCore = coreState.activeCore,
            coreRunning = activeInfo.running,
            corePid = activeInfo.pid,
            coreMem = activeInfo.mem
        )

        // Memory
        val memOut = ssh.exec("free").stdout
        for (line in memOut.lines()) {
            if (line.startsWith("Mem:")) {
                val cols = line.split(Regex("\\s+"))
                status = status.copy(
                    memTotal = cols.getOrElse(1) { "0" }.toLongOrNull() ?: 0,
                    memUsed = cols.getOrElse(2) { "0" }.toLongOrNull() ?: 0,
                    memFree = cols.getOrElse(3) { "0" }.toLongOrNull() ?: 0
                )
                break
            }
        }

        // CPU
        val topOut = ssh.exec("top -bn1 | head -3").stdout
        for (line in topOut.lines()) {
            if ("CPU:" in line) {
                val idleMatch = Regex("""(\d+\.?\d*)%\s*idle""").find(line)
                val idle = idleMatch?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                status = status.copy(cpuUsed = Math.round((100 - idle) * 10.0) / 10.0)
            }
            if ("Load average:" in line) {
                val laMatch = Regex("""Load average:\s*([\d.]+)""").find(line)
                status = status.copy(loadAvg = laMatch?.groupValues?.get(1) ?: "")
            }
        }

        // Uptime
        val uptimeOut = ssh.exec("uptime").stdout.trim()
        status = status.copy(uptime = uptimeOut)

        // xkeen version
        // "XKeen 2.1 Stable (время сборки: …)" plus core lines with ANSI colours: keep the name/version.
        val verOut = cleanTerminalOutput(ssh.exec("xkeen -v 2>/dev/null").stdout)
            .lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?.substringBefore(" (")?.trim().orEmpty()
        status = status.copy(xkeenVersion = verOut)

        return status
    }

    suspend fun getCoreState(withConfigTests: Boolean = false): CoreState {
        val statusText = cleanTerminalOutput(ssh.exec("xkeen -status 2>&1 || true").stdout)
        val configuredCore = selectedService()

        val xrayInstalled = ssh.exec("command -v xray 2>/dev/null || true").stdout.trim().isNotEmpty()
        val mihomoInstalled = ssh.exec("command -v mihomo 2>/dev/null || true").stdout.trim().isNotEmpty()

        val xrayInfo = getProcessInfo("xray")
        val mihomoInfo = getProcessInfo("mihomo")

        // A sole running core is stronger evidence than names mentioned in status output.
        // If both (or neither) run, prefer the configured XKeen client; ambiguous text is unknown.
        val mentionsMihomo = Regex("(?i)\\bmihomo\\b").containsMatchIn(statusText)
        val mentionsXray = Regex("(?i)\\bxray\\b").containsMatchIn(statusText)
        val activeCore = when {
            mihomoInfo.running && !xrayInfo.running -> ProxyCore.MIHOMO
            xrayInfo.running && !mihomoInfo.running -> ProxyCore.XRAY
            configuredCore != ProxyCore.UNKNOWN -> configuredCore
            mentionsMihomo && !mentionsXray -> ProxyCore.MIHOMO
            mentionsXray && !mentionsMihomo -> ProxyCore.XRAY
            else -> ProxyCore.UNKNOWN
        }

        val xrayVersion = if (xrayInstalled) {
            ssh.exec("xray version 2>&1 | head -1 || true").stdout.trim()
        } else ""
        val mihomoVersion = if (mihomoInstalled) {
            ssh.exec("(mihomo -v 2>&1 || mihomo version 2>&1) | head -1 || true").stdout.trim()
        } else ""

        val xrayTest = if (withConfigTests && xrayInstalled) testCoreConfig(ProxyCore.XRAY) else null
        val mihomoTest = if (withConfigTests && mihomoInstalled) testCoreConfig(ProxyCore.MIHOMO) else null

        return CoreState(
            activeCore = activeCore,
            xrayInstalled = xrayInstalled,
            mihomoInstalled = mihomoInstalled,
            xrayRunning = xrayInfo.running,
            mihomoRunning = mihomoInfo.running,
            xrayVersion = xrayVersion,
            mihomoVersion = mihomoVersion,
            xrayPid = xrayInfo.pid,
            mihomoPid = mihomoInfo.pid,
            xrayMem = xrayInfo.mem,
            mihomoMem = mihomoInfo.mem,
            xrayConfigOk = xrayTest?.ok,
            mihomoConfigOk = mihomoTest?.ok,
            xrayConfigDetail = xrayTest?.output?.lines()?.lastOrNull { it.isNotBlank() } ?: "",
            mihomoConfigDetail = mihomoTest?.output?.lines()?.lastOrNull { it.isNotBlank() } ?: "",
            mihomoConfigPath = findMihomoConfigPath(),
            statusText = statusText
        )
    }

    suspend fun findMihomoConfigPath(): String {
        val result = ssh.exec(
            "for f in " +
                "/opt/etc/mihomo/config.yaml /opt/etc/mihomo/config.yml " +
                "/opt/etc/mihomo/*.yaml /opt/etc/mihomo/*.yml " +
                "/opt/etc/xkeen/mihomo.yaml /opt/etc/xkeen/mihomo.yml; do " +
                "[ -f \"\$f\" ] && echo \"\$f\" && break; " +
            "done 2>/dev/null"
        )
        check(result.exitCode in 0..1) { "Не удалось проверить наличие конфига Mihomo" }
        return result.stdout.trim().lineSequence().firstOrNull().orEmpty()
    }

    suspend fun testCoreConfig(core: ProxyCore): ConfigTestResult {
        return when (core) {
            ProxyCore.XRAY -> testConfig()
            ProxyCore.MIHOMO -> {
                val configPath = findMihomoConfigPath()
                if (configPath.isBlank()) {
                    ConfigTestResult(false, "Конфиг Mihomo не найден в /opt/etc/mihomo")
                } else {
                    // -d: relative provider/geodata paths resolve against the config directory,
                    // exactly as for the running core.
                    val result = ssh.exec(
                        "mihomo -t -d ${shellQuote(configPath.substringBeforeLast('/'))} -f ${shellQuote(configPath)} 2>&1",
                        timeout = 30000
                    )
                    val out = result.stdout
                    ConfigTestResult(result.exitCode == 0, out)
                }
            }
            ProxyCore.UNKNOWN -> ConfigTestResult(false, "Активное ядро не определено")
        }
    }

    suspend fun backupCoreConfigs(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backupDir = "/opt/etc/xkeen/android-backups/$timestamp-${java.util.UUID.randomUUID()}"
        val result = ssh.exec(
            "set -e; umask 077; mkdir -p /opt/etc/xkeen/android-backups; mkdir '$backupDir.partial'; " +
                "trap 'rm -rf $backupDir.partial' EXIT; cd '$backupDir.partial'; " +
                "if [ -d ${Paths.CONFIGS_DIR} ]; then mkdir xray; " +
                "for f in ${Paths.CONFIGS_DIR}/*.json; do [ -f \"\$f\" ] || continue; cp -a \"\$f\" xray/; done; fi; " +
                "if [ -d /opt/etc/mihomo ]; then mkdir mihomo; cp -a /opt/etc/mihomo/. mihomo/; fi; " +
                "if [ -f $quicHookPath ]; then mkdir netfilter.d; cp -a $quicHookPath netfilter.d/; fi; " +
                "mv '$backupDir.partial' '$backupDir'; trap - EXIT",
            timeout = 90000
        )
        check(result.exitCode == 0) { "Не удалось сохранить копию перед изменением ядра" }
        return backupDir
    }

    suspend fun installOrUpdateMihomo(): CoreSwitchResult {
        val backupId = backupCoreConfigs()
        // Non-interactive install of the latest release when xkeen supports it.
        val auto = ssh.exec("grep -q 'get_auto_arg' /opt/sbin/xkeen 2>/dev/null && echo yes").stdout.trim() == "yes"
        val command = if (auto) "xkeen -um auto </dev/null 2>&1" else "printf '1\\n' | xkeen -um 2>&1"
        val install = ssh.exec(command, timeout = 600000)
        val out = cleanTerminalOutput(install.stdout + install.stderr)
        if (install.exitCode != 0) return CoreSwitchResult(false,
            "Установка Mihomo не подтверждена (код ${install.exitCode})", backupId, detail = out.takeLast(800))
        delay(1000)
        val state = getCoreState(withConfigTests = false)
        return if (state.mihomoInstalled) {
            val configPath = findMihomoConfigPath()
            if (configPath.isBlank()) {
                val generated = generateMihomoConfigFromXray()
                CoreSwitchResult(
                    ok = generated.ok,
                    message = "Mihomo установлен. ${generated.message}",
                    backupId = generated.backupId.ifBlank { backupId },
                    rolledBack = generated.rolledBack,
                    detail = (out.takeLast(600) + "\n\n" + cleanTerminalOutput(generated.detail).takeLast(800)).trim()
                )
            } else {
                CoreSwitchResult(true, "Mihomo установлен", backupId, detail = out.takeLast(1000))
            }
        } else {
            CoreSwitchResult(false, "Mihomo не найден после установки", backupId, detail = out.takeLast(1000))
        }
    }

    suspend fun generateMihomoConfigFromXray(): CoreSwitchResult {
        val backupId = backupCoreConfigs()
        val generated = try {
            MihomoConfigRemote(ssh).writeFromXrayConfig()
        } catch (e: Exception) {
            return CoreSwitchResult(
                ok = false,
                message = "Не удалось собрать конфиг Mihomo",
                backupId = backupId,
                detail = e.message.orEmpty()
            )
        }

        if (!generated.first) {
            return CoreSwitchResult(false, generated.second, backupId)
        }

        return CoreSwitchResult(true, generated.second, backupId)
    }

    suspend fun switchCore(target: ProxyCore): CoreSwitchResult {
        if (target == ProxyCore.UNKNOWN) {
            return CoreSwitchResult(false, "Целевое ядро не определено")
        }

        val before = getCoreState(withConfigTests = false)
        if (before.activeCore == ProxyCore.UNKNOWN || before.activeCore != selectedService()) {
            return CoreSwitchResult(false, "Не удалось однозначно определить службу XKeen и исходное ядро")
        }
        val backupId = backupCoreConfigs()

        val targetInstalled = when (target) {
            ProxyCore.XRAY -> before.xrayInstalled
            ProxyCore.MIHOMO -> before.mihomoInstalled
            ProxyCore.UNKNOWN -> false
        }
        if (!targetInstalled) {
            return CoreSwitchResult(false, "${target.title} не установлен", backupId)
        }
        if (target == ProxyCore.MIHOMO) {
            val yqInstalled = ssh.exec("command -v yq 2>/dev/null || true").stdout.trim().isNotEmpty()
            if (!yqInstalled) {
                return CoreSwitchResult(false, "Для Mihomo не найден yq. Повторите установку Mihomo", backupId)
            }
        }

        val configTest = testCoreConfig(target)
        if (!configTest.ok) {
            return CoreSwitchResult(
                ok = false,
                message = "Конфиг ${target.title} не прошел проверку",
                backupId = backupId,
                detail = configTest.output.takeLast(1200)
            )
        }

        // Once a switch starts, dismissing the dialog must not interrupt recovery.
        return withContext(NonCancellable) {
            val previous = before.activeCore
            val details = StringBuilder()
            suspend fun command(cmd: String, timeout: Int = 90000): Boolean {
                val result = ssh.exec(cmd, timeout)
                details.appendLine(result.stdout.takeLast(800))
                return result.exitCode == 0
            }
            suspend fun isRestored(): Boolean {
                if (selectedService() != previous) return false
                val state = getCoreState()
                return state.activeCore == previous && state.xrayRunning == before.xrayRunning &&
                    state.mihomoRunning == before.mihomoRunning
            }
            try {
                val switched = command("xkeen -${target.cliName} 2>&1") && selectedService() == target
                val alreadyStarted = switched && getCoreState().let { it.activeCore == target && it.activeRunning }
                if (switched && (alreadyStarted || command(XkeenService.start, 30000))) {
                    val after = waitForCore(target)
                    if (after.activeCore == target && after.activeRunning) {
                        return@withContext CoreSwitchResult(true, "Переключено на ${target.title}", backupId,
                            detail = details.toString().takeLast(1600))
                    }
                }
            } catch (e: Exception) {
                details.appendLine(e.message)
            }

            val restored = try {
                if (isRestored()) true
                else {
                    // A failed command may have already changed the running service.
                    command(XkeenService.stop, 30000)
                    command("xkeen -${previous.cliName} 2>&1")
                    if (selectedService() == previous) {
                        if (before.activeRunning && !isRestored()) {
                            command(XkeenService.start, 30000)
                            waitForCore(previous, attempts = 5)
                        } else if (!before.activeRunning && !isRestored()) {
                            command(XkeenService.stop, 30000)
                        }
                    }
                    isRestored()
                }
            } catch (e: Exception) {
                details.appendLine(e.message)
                false
            }
            CoreSwitchResult(
                ok = false,
                message = if (restored) "Переключение не удалось. Восстановлено исходное состояние ${previous.title}"
                    else "Переключение не удалось. Откат не подтверждён, проверьте состояние XKeen",
                backupId = backupId,
                rolledBack = restored,
                detail = details.toString().takeLast(2200)
            )
        }
    }

    suspend fun getObservatoryState(): ObservatoryState {
        val out = ssh.exec(
            "echo '===ERROR==='; tail -50 ${Paths.LOG_DIR}/error.log 2>/dev/null; " +
            "echo '===ACCESS==='; tail -1000 ${Paths.LOG_DIR}/access.log 2>/dev/null"
        ).stdout

        var errorPart = ""
        var accessPart = ""
        if ("===ACCESS===" in out) {
            val parts = out.split("===ACCESS===", limit = 2)
            errorPart = parts[0].replace("===ERROR===", "")
            accessPart = parts[1]
        } else if ("===ERROR===" in out) {
            errorPart = out.replace("===ERROR===", "")
        }

        // Router time
        val nowOut = ssh.exec("date +%Y/%m/%d\\ %H:%M:%S").stdout.trim()
        val sdf = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
        val now = try { sdf.parse(nowOut) } catch (_: Exception) { null } ?: Date()
        val cutoff = Date(now.time - 5 * 60 * 1000)

        // Failed proxies
        val failed = mutableSetOf<String>()
        val pingRegex = Regex("""with (proxy-\S+):""")
        val tsRegex = Regex("""^(\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2})""")
        for (line in errorPart.lines()) {
            if ("error ping" in line) {
                val match = pingRegex.find(line)
                val tsMatch = tsRegex.find(line)
                if (match != null && tsMatch != null) {
                    val ts = try { sdf.parse(tsMatch.groupValues[1]) } catch (_: Exception) { null }
                    if (ts != null && ts.after(cutoff)) {
                        failed.add(match.groupValues[1])
                    }
                }
            }
        }

        // Usage
        val usage = mutableMapOf<String, Int>()
        val proxyRegex = Regex("""(proxy-[a-z0-9]+)""")
        for (line in accessPart.lines()) {
            val m = proxyRegex.find(line)
            if (m != null) {
                val tag = m.groupValues[1]
                usage[tag] = (usage[tag] ?: 0) + 1
            }
        }

        val selected = usage.maxByOrNull { it.value }?.key

        return ObservatoryState(
            failedProxies = failed.toList(),
            usage = usage,
            selected = selected
        )
    }

    suspend fun readTail(path: String, lines: Int = 200): String =
        ssh.exec("tail -n $lines ${shellQuote(path)} 2>/dev/null").stdout

    /** Live Mihomo connections: client → host:port, chain and matched rule. */
    suspend fun getMihomoConnections(): String {
        val c = MihomoApi(ssh).resolveController()
        val auth = if (c.secret.isNotBlank()) "-H ${shellQuote("Authorization: Bearer ${c.secret}")} " else ""
        val out = ssh.exec(
            "curl -sS -m 10 $auth'http://${c.base}/connections' | jq -r '" +
                ".connections // [] | sort_by(.start) | reverse | .[] | " +
                "\"\\(.metadata.sourceIP) → \\(if (.metadata.host // \"\") != \"\" then .metadata.host else .metadata.destinationIP end):\\(.metadata.destinationPort) " +
                "[\\(.chains | reverse | join(\" → \"))] \\(.rule),\\(.rulePayload)\"' 2>&1",
            timeout = 20000
        ).stdout
        return out.ifBlank { "Нет активных соединений" }
    }

    suspend fun getLog(logType: String, lines: Int = 200): String {
        val path = "${Paths.LOG_DIR}/$logType.log"
        return ssh.exec("tail -$lines $path 2>/dev/null").stdout
    }

    suspend fun testConfig(): ConfigTestResult {
        val result = ssh.exec(
            "XRAY_LOCATION_ASSET=/opt/etc/xray/dat " +
            "XRAY_LOCATION_CONFDIR=/opt/etc/xray/configs " +
            "xray run -test -confdir /opt/etc/xray/configs/ 2>&1",
            timeout = 20000
        )
        return ConfigTestResult(
            ok = result.exitCode == 0 && "Configuration OK" in result.stdout,
            output = result.stdout
        )
    }

    suspend fun autostart(): Boolean? {
        val result = ssh.exec(XkeenService.readAutostart)
        if (result.exitCode != 0) return null
        return when (result.stdout.trim()) {
            "on" -> true
            "off" -> false
            else -> null
        }
    }

    suspend fun setAutostart(enabled: Boolean) {
        val current = checkNotNull(autostart()) { "Не удалось прочитать автозапуск XKeen" }
        if (current == enabled) return
        val result = ssh.exec("xkeen -auto " + if (enabled) "on" else "off")
        val actual = autostart()
        check(result.exitCode == 0 && actual == enabled) {
            "Не удалось подтвердить автозапуск. Обновите статус"
        }
    }

    suspend fun restartXkeen(): Pair<Boolean, String> = restartProxy()

    suspend fun restartProxy(): Pair<Boolean, String> = restartProxy(getCoreState().activeCore)

    private suspend fun restartProxy(target: ProxyCore): Pair<Boolean, String> {
        if (target == ProxyCore.UNKNOWN) return false to "Не удалось определить активное ядро"
        val test = testCoreConfig(target)
        if (!test.ok) return false to "Конфиг ${target.title} не прошёл проверку. Перезапуск отменён"
        val command = XkeenService.resolve +
            "[ \"\$configured\" = '${target.cliName}' ] && \"\$init\" restart 2>&1"
        val result = ssh.exec(command, timeout = 60000)
        if (result.exitCode != 0) return false to when {
            "XK_SERVICE_MISSING" in result.stderr -> "Не найден исполняемый скрипт запуска XKeen"
            "XK_SERVICE_AMBIGUOUS" in result.stderr -> "Найдено несколько скриптов запуска XKeen"
            result.exitCode < 0 -> "Роутер не подтвердил перезапуск ${target.title}"
            else -> "Не удалось перезапустить ${target.title}. Проверьте выбранное ядро и службу XKeen"
        }
        val state = waitForCore(target, attempts = 6)
        val ok = state.activeRunning && state.activeCore == target
        return ok to "${target.title} ${if (ok) "перезапущен" else "не запустился"}"
    }

    // ========== QUIC fast-reject via iptables ==========
    // Replaces xray blackhole (silent drop causing ~7s browser timeout)
    // with ICMP port-unreachable (instant TCP fallback).

    private val quicHookPath = "/opt/etc/ndm/netfilter.d/xkeen-quic-reject.sh"
    private val quicHookScript = """#!/bin/sh
# Fast-reject QUIC (UDP 443) with ICMP port-unreachable.
# Managed by XKeen Android app.
#
# Strategy: ACCEPT in mangle PREROUTING at position 1, BEFORE xkeen sub-chain.
# Packet bypasses xkeen TPROXY, continues to filter FORWARD where REJECT
# sends ICMP port-unreachable -> browser instantly falls back to TCP.
# Both rules live in parent chains, so xkeen -restart does NOT erase them.

if ! iptables -t mangle -C PREROUTING -p udp --dport 443 -j ACCEPT 2>/dev/null; then
    iptables -t mangle -I PREROUTING 1 -p udp --dport 443 -j ACCEPT
fi

if ! iptables -C FORWARD -p udp --dport 443 -j REJECT --reject-with icmp-port-unreachable 2>/dev/null; then
    iptables -I FORWARD 1 -p udp --dport 443 -j REJECT --reject-with icmp-port-unreachable
fi
"""

    suspend fun isQuicRejectEnabled(): Boolean {
        val ruleActive = ssh.exec(
            "iptables -C FORWARD -p udp --dport 443 -j REJECT --reject-with icmp-port-unreachable 2>/dev/null && echo yes"
        ).stdout.trim() == "yes"
        return ruleActive
    }

    suspend fun applyQuicReject(enable: Boolean): Pair<Boolean, String> {
        return try {
            if (enable) {
                ssh.writeFileB64(quicHookPath, quicHookScript)
                check(ssh.exec("chmod +x $quicHookPath && $quicHookPath").exitCode == 0 &&
                    isQuicRejectEnabled()) { "Не удалось включить блокировку QUIC" }
                Pair(true, "QUIC fast-reject enabled")
            } else {
                val result = ssh.exec(
                    "rm -f $quicHookPath || exit 1; " +
                    // Clean up current and any legacy rule placements
                    "iptables -t mangle -D PREROUTING -p udp --dport 443 -j ACCEPT 2>/dev/null; " +
                    "iptables -t mangle -D xkeen -p udp --dport 443 -j RETURN 2>/dev/null; " +
                    "iptables -D FORWARD -p udp --dport 443 -j REJECT --reject-with icmp-port-unreachable 2>/dev/null; " +
                    "echo done"
                )
                check(result.exitCode == 0 && !isQuicRejectEnabled()) { "Не удалось снять блокировку QUIC" }
                Pair(true, "QUIC fast-reject disabled")
            }
        } catch (e: Exception) {
            Pair(false, e.message ?: "iptables error")
        }
    }

    // ========== My IP ==========

    suspend fun getExternalIp(): ExternalIpInfo {
        // Direct IP (through provider)
        val directIp = try {
            ssh.exec("curl -s --max-time 5 http://ifconfig.me 2>/dev/null").stdout.trim()
        } catch (_: Exception) { "?" }

        return ExternalIpInfo(directIp = directIp)
    }

    // ========== Diagnostics ==========

    suspend fun runDiagnostics(): DiagnosticReport {
        val checks = mutableListOf<DiagnosticCheck>()
        val coreState = getCoreState(withConfigTests = false)

        // 1. Active core process
        val activePid = when (coreState.activeCore) {
            ProxyCore.XRAY -> coreState.xrayPid
            ProxyCore.MIHOMO -> coreState.mihomoPid
            ProxyCore.UNKNOWN -> ""
        }
        val ps = if (coreState.activeRunning) activePid else ""
        checks.add(DiagnosticCheck(
            "${coreState.activeTitle} процесс",
            if (ps.isNotEmpty()) DiagStatus.OK else DiagStatus.FAIL,
            if (ps.isNotEmpty()) "PID: ${ps.split(Regex("\\s+")).firstOrNull()}" else "Не запущен"
        ))

        // 2. Config test
        val test = testCoreConfig(coreState.activeCore)
        checks.add(DiagnosticCheck(
            "Конфигурация",
            if (test.ok) DiagStatus.OK else DiagStatus.FAIL,
            if (test.ok) "Configuration OK" else test.output.lines().lastOrNull { it.isNotBlank() } ?: "Error"
        ))

        if (coreState.activeCore == ProxyCore.XRAY) {
            val tags = runCatching {
                XrayJson.parseObject(ssh.readFile(Paths.OUTBOUNDS))["outbounds"]?.jsonArray
                    ?.mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.content }
                    ?.filter { it.startsWith("proxy-") }.orEmpty()
            }.getOrDefault(emptyList())
            val obs = runCatching { getObservatoryState() }.getOrDefault(ObservatoryState())
            val failed = tags.count { it in obs.failedProxies }
            val used = tags.count { (obs.usage[it] ?: 0) > 0 && it !in obs.failedProxies }
            checks.add(DiagnosticCheck("Прокси-серверы", when {
                tags.isEmpty() -> DiagStatus.WARN
                failed == tags.size -> DiagStatus.FAIL
                used == tags.size -> DiagStatus.OK
                else -> DiagStatus.WARN
            }, "Серверов ${tags.size}, с трафиком $used, с ошибками $failed"))
        } else if (coreState.activeCore == ProxyCore.MIHOMO) {
            val delays = runCatching { MihomoApi(ssh).getProxies().values
                .filterNot { it.isGroup || it.type.lowercase() in setOf("direct", "reject", "compatible", "pass") }
                .mapNotNull { it.delayMs } }.getOrDefault(emptyList())
            val ok = delays.count { it > 0 }
            checks.add(DiagnosticCheck("Последние проверки Mihomo", when {
                delays.isEmpty() -> DiagStatus.WARN
                ok == 0 -> DiagStatus.FAIL
                ok < delays.size -> DiagStatus.WARN
                else -> DiagStatus.OK
            }, if (delays.isEmpty()) "Пока нет результатов" else "Ответили $ok из ${delays.size} проверенных серверов"))
        }

        val dns = ssh.exec("nslookup google.com 2>&1")
        val dnsOk = dns.exitCode == 0 && dnsAnswers(dns.stdout).isNotEmpty()
        checks.add(DiagnosticCheck(
            "DNS резолвинг",
            if (dnsOk) DiagStatus.OK else DiagStatus.FAIL,
            if (dnsOk) "google.com → OK" else "DNS не работает"
        ))

        // 5. DNS hijacking check
        val igDns = ssh.exec("nslookup scontent-arn2-1.cdninstagram.com 2>&1").stdout
        val igIps = dnsAnswers(igDns).filter { '.' in it && !it.startsWith("127.") }
        val hijacked = igIps.any { ip ->
            // Known Russian ISP hijack ranges
            ip.startsWith("188.186.") || ip.startsWith("95.167.") || ip.startsWith("212.188.")
        }
        if (igIps.isNotEmpty()) {
            checks.add(DiagnosticCheck(
                "DNS подмена (DPI)",
                if (hijacked) DiagStatus.WARN else DiagStatus.OK,
                if (hijacked) "Instagram CDN → ${igIps.first()} (похоже на подмену провайдером). Рекомендуется DNS-over-TLS"
                else "Instagram CDN → ${igIps.first()} (OK)"
            ))
        }

        // 6. Internet connectivity
        val ping = ssh.exec("ping -c 1 -W 3 8.8.8.8 2>&1").stdout
        val pingOk = ping.contains("1 packets received") || ping.contains("bytes from")
        checks.add(DiagnosticCheck(
            "Интернет",
            if (pingOk) DiagStatus.OK else DiagStatus.FAIL,
            if (pingOk) "8.8.8.8 доступен" else "Нет связи"
        ))

        val geo = runCatching {
            when (coreState.activeCore) {
                ProxyCore.MIHOMO -> {
                    val path = coreState.mihomoConfigPath
                    val files = ssh.exec(MihomoGeo.geoCommand(path, ssh.readFile(path), false), 30000)
                    check(files.exitCode == 0 && files.stdout.isNotBlank())
                    val detail = files.stdout.trim()
                    DiagnosticCheck("Геобазы Mihomo", if ("отсутствует" in detail || "отдельная" in detail)
                        DiagStatus.WARN else DiagStatus.OK, detail)
                }
                ProxyCore.XRAY -> {
                    val result = ssh.exec("cd /opt/etc/xray/dat && for f in *.dat; do [ ! -s \"\$f\" ] || echo \"\$f\"; done")
                    val files = result.stdout.lines().filter { it.endsWith(".dat") }
                    val ok = result.exitCode == 0 && listOf("geoip", "geosite").all { kind -> files.any { it.startsWith(kind) } }
                    DiagnosticCheck("Геобазы Xray", if (ok) DiagStatus.OK else DiagStatus.WARN, files.joinToString().ifEmpty { "Нет данных" })
                }
                else -> error("Ядро не определено")
            }
        }.getOrElse { DiagnosticCheck("Геобазы", DiagStatus.WARN, "Не удалось прочитать базы активного ядра") }
        checks.add(geo)

        return DiagnosticReport(checks)
    }

    // ========== Network devices (for IoT) ==========

    suspend fun getNetworkDevices(): List<NetworkDevice> {
        val arp = ssh.exec("cat /proc/net/arp").stdout
        val devices = mutableListOf<NetworkDevice>()
        for (line in arp.lines().drop(1)) { // skip header
            val cols = line.split(Regex("\\s+"))
            if (cols.size >= 6) {
                val ip = cols[0]
                val mac = cols[3]
                val iface = cols[5]
                if (mac != "00:00:00:00:00:00" && ip != "0.0.0.0") {
                    devices.add(NetworkDevice(ip = ip, mac = mac, iface = iface))
                }
            }
        }
        return devices.sortedBy { it.ip }
    }

    // ========== Geosite update ==========

    suspend fun updateGeoFiles(): Pair<Boolean, String> {
        val state = getCoreState()
        return when (state.activeCore) {
            ProxyCore.MIHOMO -> {
                val path = state.mihomoConfigPath
                if (path.isBlank()) return false to "Конфиг Mihomo не найден"
                val command = MihomoGeo.geoCommand(path, ssh.readFile(path), true)
                MihomoGeo.result(ssh.exec(command, timeout = 180000))
            }
            ProxyCore.XRAY -> if (MihomoGeo.xkeenUpdated(ssh.exec("xkeen -ug 2>&1", timeout = 180000)))
                true to "Базы XKeen обновлены" else false to "Не удалось подтвердить обновление баз XKeen"
            ProxyCore.UNKNOWN -> false to "Не удалось определить активное ядро"
        }
    }

    // ========== Backup / Restore ==========

    suspend fun backupConfigs(): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backupDir = "${Paths.CONFIGS_DIR}/backups/$timestamp"
        val mihomo = findMihomoConfigPath()
        val copyYaml = if (mihomo.isBlank()) ":" else
            "cp ${shellQuote(mihomo)} $MIHOMO_BACKUP_NAME\nsame ${shellQuote(mihomo)} $MIHOMO_BACKUP_NAME"
        val result = ssh.exec(backupCommand(backupDir, copyYaml))
        check(result.exitCode == 0 && "XK_BACKUP_OK" in result.stdout.lines()) {
            "Не удалось создать полную копию. Проверьте место, файлы конфигурации и повторите операцию"
        }
        return timestamp
    }

    internal fun backupCommand(backupDir: String, copyYaml: String): String = """
        set -eu
        umask 077
        live=${Paths.CONFIGS_DIR}
        dst=${shellQuote(backupDir)}
        mkdir -p "${'$'}live/backups"
        test ! -e "${'$'}dst"
        tmp=${'$'}dst.partial-${'$'}${'$'}
        mkdir "${'$'}tmp"
        trap 'rm -rf "${'$'}tmp"' EXIT
        cd "${'$'}tmp"
        for src in "${'$'}live"/*.json; do
            [ -f "${'$'}src" ] || continue
            cp "${'$'}src" .
        done
        same() {
            a=${'$'}(sha256sum "${'$'}1")
            b=${'$'}(sha256sum "${'$'}2")
            test "${'$'}{a%% *}" = "${'$'}{b%% *}"
        }
        $copyYaml
        set -- *.json
        if [ -f "${'$'}1" ]; then
            test -s 04_outbounds.json
            test -s 05_routing.json
            for src in "${'$'}live"/*.json; do same "${'$'}src" "${'$'}{src##*/}"; done
        else
            test -f $MIHOMO_BACKUP_NAME
        fi
        sha256sum * > SHA256SUMS
        sha256sum -c SHA256SUMS >/dev/null
        mv "${'$'}tmp" "${'$'}dst"
        trap - EXIT
        echo XK_BACKUP_OK
    """.trimIndent()

    suspend fun listBackups(): List<String> {
        val out = ssh.exec("ls -1 ${Paths.CONFIGS_DIR}/backups/ 2>/dev/null").stdout.trim()
        if (out.isEmpty()) return emptyList()
        // Only timestamped backups made by "Создать бекап"; delete-<uuid> dirs are internal.
        return out.lines().map { it.trim() }.filter { BACKUP_NAME.matches(it) }.sortedDescending()
    }

    /**
     * Restores a backup made by [backupConfigs] and applies it to the active core.
     * Xray JSON is tested before the running proxy is restarted; a Mihomo config is tested
     * before it replaces the current one and is then hot-reloaded.
     */
    suspend fun restoreBackup(timestamp: String): Pair<Boolean, String> {
        require(BACKUP_NAME.matches(timestamp)) { "Некорректное имя бекапа" }
        val backupDir = "${Paths.CONFIGS_DIR}/backups/$timestamp"
        val listed = ssh.exec("ls $backupDir 2>/dev/null")
        val listing = listed.stdout.lines().map { it.trim() }.filter { it.isNotBlank() }.toSet()
        if (listed.exitCode != 0 || listing.isEmpty()) return false to "Бекап не найден"
        if ("SHA256SUMS" in listing) {
            val manifest = ssh.readFile("$backupDir/SHA256SUMS").lines().filter { it.isNotBlank() }
                .map { it.drop(66) }.toSet()
            check(manifest == listing - "SHA256SUMS" &&
                ssh.exec("cd $backupDir && sha256sum -c SHA256SUMS").exitCode == 0) {
                "Бекап неполный или повреждён"
            }
        }
        val json = listing.filter { it.endsWith(".json") }.associateWith {
            require(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.json").matches(it))
            ssh.readFile("$backupDir/$it")
        }
        val yaml = if (MIHOMO_BACKUP_NAME in listing) ssh.readFile("$backupDir/$MIHOMO_BACKUP_NAME") else null
        if (json.isEmpty() && yaml == null) return false to "Бекап пуст"
        val core = getCoreState().activeCore
        if (core == ProxyCore.UNKNOWN) return false to "Не удалось определить активное ядро"
        suspend fun restoreYaml(): Pair<Boolean, String> =
            if (yaml == null) true to "" else MihomoConfigRemote(ssh).restoreConfig(yaml, apply = core == ProxyCore.MIHOMO)
        if (json.isEmpty()) return restoreYaml()
        val safety = backupConfigs()
        return try {
            XrayChanges(ssh).restore(json, core) { restoreYaml().requireSuccess() }
            true to "Бекап $timestamp восстановлен. Предыдущая копия $safety"
        } catch (e: Exception) {
            false to "Ошибка восстановления. ${e.message}. Страховочная копия $safety"
        }
    }

    suspend fun readAllConfigs(): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (name in managedFiles) {
            try {
                result[name] = ssh.readFile("${Paths.CONFIGS_DIR}/$name")
            } catch (e: com.xkeen.android.data.ssh.RemoteFileReadException) {
                if (e.reason != com.xkeen.android.data.ssh.RemoteFileReadFailure.MISSING) throw e
            }
        }
        require(listOf("04_outbounds.json", "05_routing.json").all { !result[it].isNullOrBlank() }) {
            "Не найдены обязательные конфиги Xray"
        }
        return result
    }

    private fun shellQuote(value: String): String = MihomoConfigTransaction.shellQuote(value)

    suspend fun copyFrom(source: RouterCommands): String {
        val configs = source.readAllConfigs()
        val core = getCoreState().activeCore
        check(core != ProxyCore.UNKNOWN) { "Не удалось определить активное ядро на целевом роутере" }
        val safety = backupConfigs()
        try {
            XrayChanges(ssh).restore(configs, core) {}
        } catch (e: Exception) {
            error("Копирование не завершено. ${e.message}. Страховочная копия $safety")
        }
        return if (core == ProxyCore.XRAY) "Xray проверен и перезапущен" else "Конфиг Xray проверен и сохранён. Активен Mihomo"
    }
}

// ========== Data classes ==========

data class ExternalIpInfo(val directIp: String)

data class DiagnosticCheck(
    val name: String,
    val status: DiagStatus,
    val detail: String
)

enum class DiagStatus { OK, WARN, FAIL }

data class DiagnosticReport(val checks: List<DiagnosticCheck>) {
    val allOk get() = checks.all { it.status == DiagStatus.OK }
    val hasFailures get() = checks.any { it.status == DiagStatus.FAIL }
}

data class NetworkDevice(
    val ip: String,
    val mac: String,
    val iface: String
)
