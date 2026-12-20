package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.SshResult
import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.domain.model.ProxyCore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SubscriptionScriptsTest {
    @get:Rule val tmp = TemporaryFolder()

    // Execute the actual probe/commit in a private filesystem. Only stub core detection
    // and (on CI without archived release files) the digest of the previous release.
    private inner class Fixture(val core: ProxyCore = ProxyCore.MIHOMO) : SshConnection {
        val dir = tmp.newFolder()
        val remote = SubscriptionScripts(this, core)
        val main = if (core == ProxyCore.MIHOMO) SubscriptionNames.SCRIPT else XraySubscriptionRemote.SCRIPT
        val resource = if (core == ProxyCore.MIHOMO) "xk-sub.sh" else "xk-xray-sub.py"
        val legacy = if (core == ProxyCore.MIHOMO)
            "d856d1dcef3cbe99e4f7a132de90bf13d3252f1ae1a92f606da53781f62cb81b"
        else "29ecf33bd3908a460bf5c8a0db0ce7154b3f0496640f0a266bdd09278d6d9679"
        val old = System.getenv("XK_TEST_PREVIOUS_SCRIPTS")?.let { File(it, resource).readText() }
            ?: "# previous release\n"
        val script = file(main).apply { writeText(old) }
        val helper = file("${SubscriptionNames.DIR}/xk-config-lock.sh")
        val cron = file(SubscriptionNames.CRONTAB).apply { writeText("0 9 * * * $dir$main daily >/dev/null\n") }
        var uploads = 0
        var active = core
        var onWrite: (File) -> Unit = {}
        fun file(path: String) = File(dir, path.removePrefix("/")).apply { checkNotNull(parentFile).mkdirs() }
        override suspend fun readFile(path: String): String = error("Unexpected read")
        override suspend fun writeFileB64(path: String, content: String) {
            uploads++
            file(path).apply { writeText(content); onWrite(this) }
        }

        override suspend fun exec(cmd: String, timeout: Int): SshResult {
            if (cmd.startsWith("xkeen -status")) return SshResult(active.cliName, "", 0)
            if (!cmd.startsWith("grep -Fq") && !cmd.startsWith("XK_CONFIG_LOCK=") &&
                !cmd.startsWith("/opt/bin/python3 -c") && !cmd.startsWith("rm -f")) return SshResult("", "", 0)
            val mapped = cmd.replace("/opt/bin/python3", "python3")
                .replace("/tmp/xk", "$dir/tmp/xk").replace("/opt/", "$dir/opt/")
            val fakeHash = if (old == "# previous release\n") """
                sha256sum() { command sha256sum "$1" | sed 's/${sha256Hex(old)}/$legacy/'; }
            """.trimIndent() else ""
            File(dir, "tmp").mkdirs()
            // Xray execs a second shell, which also needs the synthetic legacy digest.
            val run = if (core == ProxyCore.XRAY && fakeHash.isNotBlank() && mapped.startsWith("python3 -c"))
                mapped.replace(legacy, sha256Hex(old)) else mapped
            val (exit, output) = runTestShell("$fakeHash\n$run")
            return SshResult(output, "", exit)
        }
    }

    @Test fun oldScriptsUpgradeOnceAndPreserveSettings() = runBlocking {
        for (core in listOf(ProxyCore.MIHOMO, ProxyCore.XRAY)) {
            val f = Fixture(core)
            val cron = f.cron.readText()
            val conf = f.file(SubscriptionNames.CONF).apply { writeText("TOP_N=6\n") }
            assertEquals(ScriptState.UPDATE, f.remote.check())
            assertEquals(0, f.uploads)
            assertEquals(f.old, f.script.readText())
            f.remote.update()
            assertEquals(ScriptState.CURRENT, f.remote.check())
            assertEquals(scriptResource(f.resource), f.script.readText())
            assertEquals(f.old, File(f.script.path + ".previous").readText())
            assertEquals(0, f.dir.walk().count { it.name.endsWith(".new") })
            if (core == ProxyCore.MIHOMO) {
                assertTrue(f.script.canExecute())
                assertEquals(scriptResource("xk-config-lock.sh"), f.helper.readText())
            } else assertFalse(f.helper.exists())
            assertEquals(cron, f.cron.readText())
            assertEquals("TOP_N=6\n", conf.readText())
            val count = f.uploads
            assertTrue(runCatching { f.remote.update() }.isFailure)
            assertEquals(count, f.uploads)
        }
    }

    @Test fun inactiveMissingAndUnrecognizedFilesAreNotReplaced() = runBlocking {
        val f = Fixture()
        f.script.writeText("future release")
        assertEquals(ScriptState.UNKNOWN, f.remote.check())
        assertTrue(runCatching { f.remote.update() }.isFailure)
        f.script.writeText(f.old)
        f.helper.writeText("manual edit")
        assertEquals(ScriptState.UNKNOWN, f.remote.check())
        f.script.delete()
        assertEquals(ScriptState.MISSING, f.remote.check())
        f.cron.delete()
        assertEquals(ScriptState.INACTIVE, f.remote.check())
        assertEquals(0, f.uploads)
    }

    @Test fun concurrentEditsBusyJobsAndTruncatedUploadsKeepWorkingFiles() = runBlocking {
        for (reason in listOf("changed", "busy", "partial", "lost", "core", "disabled")) {
            val f = Fixture()
            f.helper.writeText(scriptResource("xk-config-lock.sh"))
            val owner = runTestShell("echo \$PPID").second.trim()
            val lock = f.file("/tmp/xk-sub.lock/pid")
            f.onWrite = { file ->
                when (reason) {
                    "changed" -> f.script.writeText("other version")
                    "busy" -> lock.writeText(owner)
                    "partial" -> file.writeText("short")
                    "lost" -> error("disconnect")
                    "core" -> f.active = ProxyCore.XRAY
                    "disabled" -> f.cron.delete()
                    else -> Unit
                }
            }
            assertTrue(reason, runCatching { f.remote.update() }.isFailure)
            assertEquals(reason, if (reason == "changed") "other version" else f.old, f.script.readText())
            assertEquals(reason, 0, f.dir.walk().count { it.name.endsWith(".new") })
            if (reason == "busy") assertEquals(owner, lock.readText())
        }
    }
}
