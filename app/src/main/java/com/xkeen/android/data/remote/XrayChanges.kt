package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.*
import com.xkeen.android.domain.model.ProxyCore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

internal val managedFiles = setOf(
    "01_log.json", "02_dns.json", "03_inbounds.json", "04_outbounds.json",
    "05_routing.json", "06_policy.json", "07_observatory.json", "08_xkeen_subscription.json"
)

private fun validFile(name: String) = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.json").matches(name)

/** In-memory overlay. All existing config editors read their own pending changes. */
internal class XrayDraft(private val source: SshConnection) : SshConnection by source {
    val original = linkedMapOf<String, String?>()
    val changes = linkedMapOf<String, String?>()

    private suspend fun remember(path: String): String? {
        if (path !in original) {
            original[path] = try { source.readFile(path) } catch (e: RemoteFileReadException) {
                if (e.reason != RemoteFileReadFailure.MISSING) throw e
                null
            }
        }
        return original[path]
    }

    override suspend fun readFile(path: String): String =
        (if (path in changes) changes[path] else remember(path))
            ?: throw RemoteFileReadException(path, RemoteFileReadFailure.MISSING)

    override suspend fun writeFileB64(path: String, content: String) = replace(path, content)

    suspend fun replace(path: String, content: String?) {
        val name = path.substringAfterLast('/')
        require(validFile(name) && path == "${Paths.CONFIGS_DIR}/$name")
        require(content != null || name in managedFiles)
        if (remember(path) == content) changes.remove(path) else changes[path] = content
    }

    suspend fun loadSnapshot(files: Map<String, String>) {
        require(files.keys.containsAll(listOf("04_outbounds.json", "05_routing.json"))) {
            "Неполная копия Xray. Нужны 04_outbounds.json и 05_routing.json"
        }
        for (name in managedFiles + files.keys) replace("${Paths.CONFIGS_DIR}/$name", files[name])
    }
}

internal class XrayChanges(private val ssh: SshConnection) {
    private val commands = RouterCommands(ssh)

    suspend fun edit(
        applyMihomo: Boolean = false,
        quic: Boolean? = null,
        update: suspend XrayConfigRemote.() -> Pair<Boolean, String>
    ): Pair<Boolean, String> = mutex.withLock {
        val draft = XrayDraft(ssh)
        val result = XrayConfigRemote(draft).update()
        if (!result.first) return@withLock result
        val core = commands.getCoreState().activeCore
        require(core == ProxyCore.XRAY || (applyMihomo && core == ProxyCore.MIHOMO)) {
            "Активное ядро изменилось. Обновите экран"
        }
        val oldQuic = quic?.let { commands.isQuicRejectEnabled() }
        install(draft, core) {
            try {
                if (quic != null && quic != oldQuic) commands.applyQuicReject(quic).requireSuccess()
                if (core == ProxyCore.MIHOMO) MihomoConfigRemote(ssh).applyRoutingFromXray().requireSuccess()
            } catch (e: Exception) {
                if (oldQuic != null && quic != oldQuic) commands.applyQuicReject(oldQuic).requireSuccess()
                throw e
            }
        }
        result
    }

    suspend fun restore(files: Map<String, String>, core: ProxyCore, after: suspend () -> Unit) =
        mutex.withLock {
            require(core != ProxyCore.UNKNOWN) { "Не удалось определить активное ядро" }
            val draft = XrayDraft(ssh)
            draft.loadSnapshot(files)
            install(draft, core, after)
        }

    private suspend fun install(draft: XrayDraft, core: ProxyCore, after: suspend () -> Unit) {
        val before = draft.original
        val updates = draft.changes
        withContext(NonCancellable) {
            if (updates.isNotEmpty()) deploy(before, updates, core)
            try {
                after()
            } catch (failure: Exception) {
                if (updates.isNotEmpty()) {
                    try {
                        deploy(before + updates, before.filterKeys { it in updates }, core)
                    } catch (rollback: Exception) {
                        error("Откат Xray не подтверждён. ${rollback.message}. ${failure.message}")
                    }
                }
                throw failure
            }
        }
    }

    private suspend fun deploy(expected: Map<String, String?>, changes: Map<String, String?>, core: ProxyCore) {
        val work = "/opt/etc/xray/.android-${UUID.randomUUID()}"
        check(ssh.exec("umask 077; mkdir '$work' && mkdir '$work/next'").exitCode == 0)
        var clean = true
        try {
            val manifest = expected.entries.joinToString("") { (path, value) ->
                "${value?.let(::sha256Hex) ?: "missing"} ${path.substringAfterLast('/')}\n"
            }
            ssh.writeFileB64("$work/expected", manifest)
            for ((path, value) in changes) if (value != null) {
                ssh.writeFileB64("$work/next/${path.substringAfterLast('/')}", value)
            }
            val payloads = changes.entries.joinToString("") { (path, value) ->
                "${value?.let(::sha256Hex) ?: "missing"} ${path.substringAfterLast('/')}\n"
            }
            ssh.writeFileB64("$work/payloads", payloads)
            val names = changes.keys.map { it.substringAfterLast('/') }
            val script = installScript(work, names, core == ProxyCore.XRAY)
            val command = lockedCommand(script)
            clean = false
            val out = ssh.exec(command, timeout = 180000)
            val markers = out.stdout.lines()
            clean = out.exitCode >= 0 && "XK_ROLLBACK_FAILED" !in markers
            check(out.exitCode == 0 && "XK_APPLIED" in markers) {
                when {
                    "XK_CORE_CHANGED" in markers -> "Изменено активное ядро. Конфиг Xray не применён"
                    "XK_INVALID" in markers -> "Проверка Xray не пройдена. Рабочие файлы сохранены"
                    "XK_ROLLED_BACK" in markers -> "Применить конфиг не удалось. Xray восстановлен"
                    !clean -> "Не удалось подтвердить откат Xray. Проверьте $work"
                    else -> "Конфиг занят, изменён или не прошёл проверку. Обновите экран"
                }
            }
        } finally {
            if (clean) runCatching { ssh.exec("rm -rf '$work'") }
        }
    }

    companion object {
        private val mutex = Mutex()
        internal fun lockedCommand(script: String): String {
            // Keep the subscription lock in the parent only. A daemon launched by the
            // restart script must never inherit the descriptor and block future jobs.
            val lock = "import os,fcntl,sys,subprocess; f=open('/tmp/xkeen-xray-subscription.lock','a'); " +
                "fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB); " +
                "sys.exit(1 if os.path.exists('${XraySubscriptionRemote.DIR}/transaction/pending.json') " +
                "else subprocess.call(['sh','-c',sys.argv[1]],close_fds=True))"
            val quote = MihomoConfigTransaction::shellQuote
            return "if test -f '${XraySubscriptionRemote.SCRIPT}'; then " +
                "exec /opt/bin/python3 -c ${quote(lock)} ${quote(script)}; else exec sh -c ${quote(script)}; fi"
        }

        internal fun installScript(work: String, files: List<String>, restart: Boolean): String {
            require(files.isNotEmpty() && files.all(::validFile))
            fun resource(name: String) = requireNotNull(XrayChanges::class.java.getResourceAsStream("/$name"))
                .bufferedReader().use { it.readText() }
            return "work=${MihomoConfigTransaction.shellQuote(work)}\nlive=${Paths.CONFIGS_DIR}\n" +
                (if (restart) XkeenService.requireXray + " || { echo XK_CORE_CHANGED; exit 1; }\n" else "") +
                "files='${files.joinToString(" ")}'\n" +
                "restart=${if (restart) "yes" else "no"}\nXK_CONFIG_LOCK=/tmp/xkeen-xray-config.lock\n" +
                resource("xk-config-lock.sh") + "\n" + resource("xk-xray-install.sh")
        }
    }
}

internal fun Pair<Boolean, String>.requireSuccess() = check(first) { second }
