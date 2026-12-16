package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class XrayInstallTest {
    private val noNetwork = object : SshConnection {
        override suspend fun exec(cmd: String, timeout: Int): SshResult = error("offline")
        override suspend fun readFile(path: String): String = error("offline")
        override suspend fun writeFileB64(path: String, content: String) = error("offline")
    }

    @Test fun restartedProcessCannotKeepTheWorkerLock() {
        val dir = Files.createTempDirectory("subscription-lock").toFile()
        try {
            File(dir,"subscription.py").createNewFile()
            val probe = """python3 -c 'import fcntl; f=open("$dir/job.lock","a"); fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)'"""
            fun locked(script: String) = XrayChanges.lockedCommand(script)
                .replace(XraySubscriptionRemote.DIR, dir.path)
                .replace("/tmp/xkeen-xray-subscription.lock", "$dir/job.lock")
                .replace("/opt/bin/python3", "python3")
            val result = runTestShell(locked("if $probe 2>/dev/null; then exit 1; fi\nsleep 3 >/dev/null 2>&1 </dev/null &"))
            assertEquals(result.second, 0, result.first)
            assertEquals(0, runTestShell(probe).first)
            File(dir,"transaction").mkdir()
            File(dir,"transaction/pending.json").createNewFile()
            assertNotEquals(0, runTestShell(locked("exit 0")).first)
        } finally { dir.deleteRecursively() }
    }

    @Test fun backupIsPublishedOnlyAfterEveryCopyHasSucceeded() {
        val live = Files.createTempDirectory("backup").toFile()
        try {
            File(live, "04_outbounds.json").writeText("out")
            File(live, "05_routing.json").writeText("route")
            val dst = File(live, "backups/test")
            val cmd = RouterCommands(noNetwork).backupCommand(dst.path, ":")
                .replace(Paths.CONFIGS_DIR, live.path)
            val failed = runTestShell("cp() { case \"${'$'}1\" in *05_routing.json) return 1;; esac; command cp \"${'$'}@\"; }\n" + cmd)
            assertNotEquals(0, failed.first)
            assertFalse(dst.exists())
            val result = runTestShell(cmd)
            assertEquals(result.second, 0, result.first)
            assertEquals(2, File(dst,"SHA256SUMS").readLines().size)
        } finally { live.deleteRecursively() }
    }

    @Test fun validationConflictRestartFailureAndSuccess() {
        for (mode in listOf("invalid", "conflict", "failed", "ok")) {
            val dir = Files.createTempDirectory("xray-deploy").toFile()
            try {
                val live = File(dir,"live").apply { mkdir() }
                val work = File(dir,"work").apply { mkdir() }
                val files = listOf("05_routing.json", "07_observatory.json", "08_xkeen_subscription.json")
                File(live, files[0]).writeText("old")
                File(live, files[2]).writeText("sub")
                File(live,"99_custom.json").writeText("foreign")
                File(work,"expected").writeText("${sha256Hex("old")} ${files[0]}\nmissing ${files[1]}\n${sha256Hex("sub")} ${files[2]}\n")
                val next = File(work, "next").apply { mkdir() }
                File(next,files[0]).writeText("new")
                File(next,files[1]).writeText("observer")
                File(work,"payloads").writeText("${sha256Hex("new")} ${files[0]}\n${sha256Hex("observer")} ${files[1]}\nmissing ${files[2]}\n")
                File(dir, "S05xkeen").apply { writeText("name_client=xray"); setExecutable(true) }
                val sh = XrayChanges.installScript(work.path, files, true)
                    .replace(Paths.CONFIGS_DIR, live.path)
                    .replace("/tmp/xkeen-xray-config.lock", File(dir,"lock").path)
                    .replace("/opt/etc/init.d/", "$dir/")
                    .replace("\"\$init\" restart", "startup restart")
                val mock = """
                    xray() {
                        test -f candidate/99_custom.json || return 1
                        test ! -f candidate/08_xkeen_subscription.json || return 1
                        test "${'$'}(cat candidate/05_routing.json)" = new || return 1
                        test "${'$'}(cat '$live/05_routing.json')" = old || return 1
                        if [ $mode = conflict ]; then echo edit > '$live/05_routing.json'; fi
                        test $mode != invalid
                    }
                    startup() {
                        echo restart >> '$dir/count'
                        [ $mode != failed ] || [ "${'$'}(cat '$live/05_routing.json')" = old ]
                    }
                    sleep() { :; }
                    pidof() { return 0; }
                """.trimIndent()
                val result = runTestShell(mock + "\n" + sh)
                val expected = when(mode) {
                    "invalid" -> "XK_INVALID"
                    "conflict" -> "XK_CONFLICT"
                    "failed" -> "XK_ROLLED_BACK"
                    else -> "XK_APPLIED"
                }
                assertTrue("$mode $result", expected in result.second)
                assertEquals(mode == "ok", result.first == 0)
                assertEquals(when(mode) { "ok" -> "new"; "conflict" -> "edit"; else -> "old" },
                    File(live,files[0]).readText().trim())
                assertEquals(mode == "ok", File(live,files[1]).exists())
                assertEquals(mode != "ok", File(live,files[2]).exists())
                assertEquals("foreign", File(live,"99_custom.json").readText())
                if (mode == "failed") assertEquals(2, File(dir, "count").readLines().size)
                assertFalse(File(dir, "lock").exists())
            } finally { dir.deleteRecursively() }
        }
    }
}
