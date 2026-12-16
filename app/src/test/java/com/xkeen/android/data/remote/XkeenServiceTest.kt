package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.SshResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class XkeenServiceTest {
    @Test fun detectsServiceWithoutExecutingItAndRejectsAmbiguity() {
        val dir = Files.createTempDirectory("xkeen-service").toFile()
        try {
            fun shell(command: String) = runTestShell(command.replace("/opt/etc/init.d/", "$dir/"))
            fun service(name: String, line: String) = File(dir, name).apply {
                writeText("#!/bin/sh\n$line\necho \"\$1\" >> '$dir/actions'\n")
                assertTrue(setExecutable(true))
            }
            assertNotEquals(0, shell(XkeenService.restartXray).first)
            service("S99xkeen.bak", "name_client=mihomo")
            for (name in listOf("S05xkeen", "S99xkeen")) {
                val init = service(name, "name_client='xray' # selected")
                assertEquals("xray", shell(XkeenService.configuredCore).second.trim())
                assertFalse(File(dir, "actions").exists())
                assertEquals(0, shell(XkeenService.restartXray).first)
                assertEquals("restart", File(dir, "actions").readText().trim())
                File(dir, "actions").delete()
                init.delete()
            }
            service("S05xkeen", " name_client = \"mihomo\"")
            assertEquals("mihomo", shell(XkeenService.configuredCore).second.trim())
            assertNotEquals(0, shell(XkeenService.restartXray).first)
            service("S99xkeen", "name_client=xray")
            assertTrue("XK_SERVICE_AMBIGUOUS" in shell(XkeenService.restartXray).second)
            assertFalse(File(dir,"actions").exists())
        } finally { dir.deleteRecursively() }
    }

    private class Router(val validation: Int, val restart: Int) : SshConnection {
        var restarts = 0
        override suspend fun readFile(path: String): String = error("unexpected read")
        override suspend fun writeFileB64(path: String, content: String) = error("unexpected write")
        override suspend fun exec(cmd: String, timeout: Int): SshResult = when {
            "pidof xray" in cmd -> SshResult("42 100", "", 0)
            "xray run -test" in cmd -> SshResult("Configuration OK", "", validation)
            "restart 2>&1" in cmd -> { restarts++; SshResult("", "", restart) }
            else -> SshResult("", "", 0)
        }
    }

    @Test fun aStillRunningProcessCannotHideACommandFailure() = runBlocking {
        for (code in listOf(-1, 1)) {
            val badTest = Router(code, 0)
            assertFalse(RouterCommands(badTest).restartProxy().first)
            assertEquals(0, badTest.restarts)
            val failed = Router(0, code)
            assertFalse(RouterCommands(failed).restartProxy().first)
            assertEquals(1, failed.restarts)
        }
        assertTrue(RouterCommands(Router(0, 0)).restartProxy().first)
    }

    private class SwitchingRouter(val failSwitch: Boolean, val failRollback: Boolean = false) : SshConnection {
        var selected = "mihomo"
        var running = "mihomo"
        var starts = 0
        override suspend fun readFile(path: String): String = error("unexpected read")
        override suspend fun writeFileB64(path: String, content: String) = error("unexpected write")
        override suspend fun exec(cmd: String, timeout: Int): SshResult {
            fun ok(text: String = "") = SshResult(text, "", 0)
            return when {
                cmd == XkeenService.configuredCore -> ok(selected)
                cmd.startsWith("xkeen -status") -> ok(selected)
                cmd.startsWith("command -v ") -> ok("installed")
                cmd.startsWith("for f in ") -> ok()
                cmd.startsWith("set -e; umask 077;") -> ok()
                "pidof " in cmd -> ok(if (running.isNotEmpty() && "pidof $running " in cmd) "10 2048" else "")
                "xray run -test" in cmd -> ok("Configuration OK")
                cmd == "xkeen -xray 2>&1" -> {
                    selected = "xray"
                    running = ""
                    if (failSwitch) SshResult("", "", 1) else ok()
                }
                cmd == XkeenService.stop -> { running = ""; ok() }
                cmd == "xkeen -mihomo 2>&1" -> {
                    if (failRollback) SshResult("", "", 1)
                    else { selected = "mihomo"; ok() }
                }
                cmd == XkeenService.start -> { starts++; running = selected; ok() }
                else -> ok()
            }
        }
    }

    @Test fun switchOnlyReportsRollbackWhenThePreviousServiceIsBack() = runBlocking {
        val target = com.xkeen.android.domain.model.ProxyCore.XRAY
        val working = SwitchingRouter(false)
        assertTrue(RouterCommands(working).switchCore(target).ok)
        assertEquals("xray", working.running)
        val recoverable = SwitchingRouter(true)
        val recovered = RouterCommands(recoverable).switchCore(target)
        assertFalse(recovered.ok)
        assertTrue(recovered.rolledBack)
        assertEquals("mihomo", recoverable.running)
        assertEquals(1, recoverable.starts)
        val broken = SwitchingRouter(true, true)
        val failed = RouterCommands(broken).switchCore(target)
        assertFalse(failed.ok)
        assertFalse(failed.rolledBack)
        assertEquals(0, broken.starts)
    }
}
