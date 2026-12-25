package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.domain.model.ProxyCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

internal enum class ScriptState { INACTIVE, CURRENT, UPDATE, UNKNOWN, MISSING, ERROR }

/** Only known earlier releases may be replaced. A different digest may be a newer or edited script. */
internal class SubscriptionScripts(private val ssh: SshConnection, private val core: ProxyCore) {
    private val mihomo = core == ProxyCore.MIHOMO
    private val target = if (mihomo) SubscriptionNames.SCRIPT else XraySubscriptionRemote.SCRIPT
    private val script by lazy { resource(if (mihomo) "xk-sub.sh" else "xk-xray-sub.py") }
    private val helper by lazy { resource("xk-config-lock.sh") }

    private fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/$name"))
        .bufferedReader().use { it.readText() }

    // Read only the cron marker and checksums. Never run the installed script to detect its version.
    private fun probe() = """
        grep -Fq '$target daily' '${SubscriptionNames.CRONTAB}' 2>/dev/null || { echo INACTIVE; exit 0; }
        digest() {
            if [ -L "$1" ]; then echo link
            elif [ ! -e "$1" ]; then echo missing
            elif [ -f "$1" ]; then sha256sum "$1" | cut -d' ' -f1
            else echo invalid; fi
        }
        digest '$target'
        ${if (mihomo) "digest '${SubscriptionNames.DIR}/xk-config-lock.sh'" else ""}
    """.trimIndent()

    private data class Snapshot(val state: ScriptState, val hash: String = "", val lock: String = "")

    private suspend fun inspect(): Snapshot {
        if (core == ProxyCore.UNKNOWN) return Snapshot(ScriptState.INACTIVE)
        val result = ssh.exec(probe())
        if (result.exitCode != 0) return Snapshot(ScriptState.ERROR)
        val lines = result.stdout.trim().lines()
        if (lines == listOf("INACTIVE")) return Snapshot(ScriptState.INACTIVE)
        if (lines.size != (if (mihomo) 2 else 1)) return Snapshot(ScriptState.ERROR)
        val hash = lines.first()
        val lock = lines.getOrNull(1).orEmpty()
        val state = when {
            hash == "missing" -> ScriptState.MISSING
            mihomo && lock != "missing" && lock != sha256Hex(helper) -> ScriptState.UNKNOWN
            hash == sha256Hex(script) -> if (lock == "missing") ScriptState.UPDATE else ScriptState.CURRENT
            hash in (if (mihomo) oldMihomo else oldXray) -> ScriptState.UPDATE
            else -> ScriptState.UNKNOWN
        }
        return Snapshot(state, hash, lock)
    }

    suspend fun check(): ScriptState = withContext(Dispatchers.IO) { inspect().state }

    suspend fun update() = withContext(Dispatchers.IO) {
        val before = inspect()
        check(before.state == ScriptState.UPDATE) { "Состояние скриптов изменилось. Проверьте ещё раз." }
        val staged = "$target.${UUID.randomUUID()}.new"
        try {
            ssh.writeFileB64(staged, script)
            if (before.lock == "missing") ssh.writeFileB64("$staged.lock", helper)
            check(RouterCommands(ssh).getCoreState().activeCore == core) {
                "Ядро изменилось. Обновите экран."
            }
            val commit = """
                target='$target'
                staged='$staged'
                previous='${before.hash}'
                expected='${sha256Hex(script)}'
                cron='${SubscriptionNames.CRONTAB}'
                helper='${SubscriptionNames.DIR}/xk-config-lock.sh'
                old_lock='${before.lock}'
                new_lock='${if (mihomo) sha256Hex(helper) else ""}'
            """.trimIndent() + "\n" + resource("xk-script-update.sh")
            val command = if (mihomo) {
                "XK_CONFIG_LOCK=/tmp/xk-sub.lock\n" + helper +
                    "\nxk_config_lock || { echo BUSY; exit 1; }\n" + commit
            } else {
                // Hold the same flock as subscription.py through the atomic rename.
                val guard = """
                    import fcntl, os, sys
                    fd = os.open('/tmp/xkeen-xray-subscription.lock', os.O_CREAT | os.O_RDWR, 0o600)
                    try: fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError: sys.exit('BUSY')
                    os.set_inheritable(fd, True)
                    os.execl('/bin/sh', 'sh', '-c', sys.argv[1])
                """.trimIndent()
                "/opt/bin/python3 -c ${MihomoConfigTransaction.shellQuote(guard)} ${MihomoConfigTransaction.shellQuote(commit)}"
            }
            val result = ssh.exec(command, timeout = 30000)
            check(result.stdout.trim() != "BUSY" && result.stderr.trim() != "BUSY") {
                "Роутер выполняет задание. Повторите после его завершения."
            }
            check(result.exitCode == 0 && result.stdout.trim() == "UPDATED" && inspect().state == ScriptState.CURRENT) {
                "Обновление скриптов не подтверждено. Проверьте ещё раз."
            }
        } finally {
            withContext(NonCancellable) { runCatching { ssh.exec("rm -f '$staged' '$staged.lock' '$staged.backup'") } }
        }
    }

    private companion object {
        // SHA-256 of the exact resource bytes shipped in previous GitHub versions.
        // Add the outgoing digest here when changing a bundled subscription script.
        val oldMihomo = setOf(
            "d856d1dcef3cbe99e4f7a132de90bf13d3252f1ae1a92f606da53781f62cb81b", // 1.11.13
            "8240f9b732e8920377295a43c59ceb48d138089ee3fc42cd0d7ca49103fd54a8",
            "c82e9a5fe7cc2f6d28f968f5156df8d3bcf6835e5402dab79b7fdfaa842b71ee",
            "5d144dde2008b097283dc35b7f37a310b105c290069b39775b1778ee3d07e1ac",
            "8a3d33c58a1b371ad502fcc095710ed9fd1cabcb639f2b5e1cca5d64dbcb36e9",
            "d255e6608eb6c0f719ec4087ff2014db3c6d4d55325414070c426c91312fdcf9"
        )
        val oldXray = setOf(
            "085a5d733d107677a34396a204c0565e7144a775df7e0f0cdd77028291d31d90", // 1.11.14
            "29ecf33bd3908a460bf5c8a0db0ce7154b3f0496640f0a266bdd09278d6d9679",
            "33dca26bfa629e1ba2577986085c56969b44132de831fe2fb31d24faf5322e27"
        )
    }
}
