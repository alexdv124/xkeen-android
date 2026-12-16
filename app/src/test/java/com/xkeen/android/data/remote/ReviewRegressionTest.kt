package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.*
import com.xkeen.android.domain.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ReviewRegressionTest {
    private class FilesRouter : SshConnection {
        val files = XRAY_CONFIGS.toMutableMap()
        val commands = mutableListOf<String>()
        override suspend fun readFile(path: String) = files[path]
            ?: throw RemoteFileReadException(path, RemoteFileReadFailure.MISSING)
        override suspend fun writeFileB64(path: String, content: String) { files[path] = content }
        override suspend fun exec(cmd: String, timeout: Int): SshResult {
            commands += cmd
            return SshResult(if (cmd.endsWith(" launch disable")) "STARTED" else "", "", 0)
        }
    }

    @Test fun xrayDisableOnlyCallsItsOwnWorker() = runBlocking {
        val router = FilesRouter()
        assertTrue(SubscriptionRemote(router, ProxyCore.XRAY).disable().first)
        assertTrue(router.commands.single().contains("subscription.py' launch disable"))
    }

    @Test fun changingProviderClearsBothFiltersAndUsesItsOwnCache() {
        val editor = MihomoConfigEditor()
        val old = editor.enableSubscription(MIHOMO_CONFIG, "https://old.example/feed")
            .replace("name: SUB-BEST", "name: SUB-BEST\n  filter: ^old-only$")
            .replace("name: SUB-GEO", "name: SUB-GEO\n  filter: ^old-geo$")
        val new = editor.enableSubscription(old, "https://new.example/feed")
        assertFalse(new.contains("^old-"))
        assertNotEquals(old.lines().first { "path: ./providers/xk-sub" in it },
            new.lines().first { "path: ./providers/xk-sub" in it })
        assertTrue(editor.enableSubscription(old, "https://old.example/feed").contains("^old-geo"))
    }

    @Test fun providerMustHaveNodesBeforeSwitching() {
        val dir = Files.createTempDirectory("provider").toFile()
        try {
            val cfg = File(dir, "live").apply { writeText("old") }
            val staged = File(dir, "staged")
            val cmd = MihomoConfigTransaction.command(cfg.path, "old", staged.path, File(dir,"backup").path,
                MihomoApi.Controller("127.0.0.1:9090",""), checkProvider = true)
            for (valid in listOf(false, true)) {
                staged.writeText("new")
                val nodes = if (valid) """[{"name":"server"}]""" else "[]"
                val mock = """curl() { case "${'$'}*" in */providers/*) echo '{"proxies":$nodes}';; *) echo 204;; esac; }"""
                val result = runTestShell(mock + "\n" + cmd, mapOf("XK_CONFIG_LOCK" to File(dir,"lock").path))
                assertTrue(result.second, (if (valid) "XK_APPLIED" else "XK_ROLLED_BACK") in result.second)
                assertEquals(if (valid) "new" else "old", cfg.readText())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun dailyWaitsForExistingReservationAndReleasesItsOwnLock() {
        val dir = Files.createTempDirectory("subscription").toFile()
        try {
            File(dir, "xk-config-lock.sh").writeText(scriptResource("xk-config-lock.sh"))
            val lock = File(dir, "job").apply { mkdir() }
            val script = scriptResource("xk-sub.sh").substringAfter("\nlock() {").substringBefore("\njson_name()")
            val cmd = "XK_DIR='$dir'\nLOCK='$lock'\nlock() {\n$script\nlock daily\necho ACQUIRED"
            val busy = runTestShell(cmd)
            assertTrue(busy.second, "busy" in busy.second)
            assertTrue(File(dir, "daily.pending").exists())
            assertTrue(lock.delete())
            val acquired = runTestShell(cmd)
            assertTrue(acquired.second, "ACQUIRED" in acquired.second)
            assertFalse(lock.exists())
        } finally { dir.deleteRecursively() }
    }

    private fun dailyFixture(mock: String): Pair<Int, String> {
        val script = scriptResource("xk-sub.sh").substringAfter("\nrefresh_once() {")
            .substringBefore("has_provider()")
        return runTestShell("""
            SOURCE_FILE=old
            current=old
            provider_file() { echo "${'$'}current"; }
            has_provider() { return 0; }
            lock() { :; }
            mihomo_up() { return 0; }
            log() { echo "${'$'}*"; }
            sleep() { echo "WAIT ${'$'}1"; }
            bench() { echo BENCH; }
            state_set() { echo "${'$'}1=${'$'}2"; }
            XK_DIR=./nonexistent
            $mock
            refresh_once() {
            $script
            cmd_daily
        """.trimIndent())
    }

    @Test fun failedRefreshKeepsOldTimestampAndReportsCache() {
        val (code, output) = dailyFixture("""
            curl() { printf '%s\n503' '{"message":"Get https://secret.invalid/token: TLS handshake timeout"}'; }
        """)
        assertNotEquals(0, code)
        assertTrue(output, "503" in output && "refresh_error" in output && "таймаут TLS" in output)
        assertEquals(listOf("WAIT 30", "WAIT 60", "WAIT 120"), output.lines().filter { it.startsWith("WAIT") })
        assertFalse(output.contains("last_update") || output.contains("BENCH") || output.contains("token"))
    }

    @Test fun successfulRetryClearsErrorAndBenchmarksOnce() {
        val (code, output) = dailyFixture("""
            curl() {
                if [ "${'$'}pause" = 120 ]; then printf '\n204'
                else printf '%s\n503' '{"message":"429 Too Many Requests"}'; fi
            }
        """)
        assertEquals(output, 0, code)
        assertTrue(output, "HTTP 429" in output && "last_update=" in output && "refresh_error=\n" in output)
        assertEquals(1, output.lines().count { it == "BENCH" })
    }

    @Test fun permanentFailureDoesNotRetryOrPrintServerMessage() {
        val (code, output) = dailyFixture("""
            curl() { printf '%s\n503' '{"message":"403 Forbidden https://secret.invalid/token"}'; }
        """)
        assertNotEquals(0, code)
        assertTrue(output, "HTTP 403" in output && "WAIT" !in output && "token" !in output && "BENCH" !in output)
    }

    @Test fun changingSourceDuringRetryDoesNotTouchNewSource() {
        val (code, output) = dailyFixture("""
            curl() { printf '\n503'; }
            sleep() { current=new; }
        """)
        assertNotEquals(0, code)
        assertTrue(output, "subscription changed" in output && "refresh_error" !in output && "BENCH" !in output)
    }

    @Test fun allDirectDoesNotActivateAnySavedVpnException() = runBlocking {
        val router = FilesRouter()
        val editor = XrayConfigRemote(router)
        val custom = listOf(CustomRoute("example.org", "proxy", routeType = "domain"),
            CustomRoute("192.0.2.10", "proxy", routeType = "source"))
        editor.applyPreset(RoutingPreset.ALL_DIRECT, custom, youtubeUnblock = true, aqaraEnabled = true)
        val raw = router.files.getValue(Paths.ROUTING)
        val active = obj(raw).getValue("routing").jsonObject.getValue("rules").jsonArray
        assertTrue(active.all { it.jsonObject["outboundTag"]?.jsonPrimitive?.content in setOf("direct","block") })
        assertFalse(MihomoConfigBuilder().buildRules(raw).any { "PROXY" in it })
        val saved = editor.getRoutingConfig()
        assertTrue(saved.youtubeUnblock && saved.aqaraEnabled)
        assertEquals(custom.map { it.value }.toSet(), saved.customRoutes.map { it.value }.toSet())
    }

    @Test fun combinedRulesNeverTurnIntoIndependentExceptions() = runBlocking {
        val router = FilesRouter()
        val raw = """{"routing":{"rules":[{"source":["192.0.2.10"],"domain":["full:example.com"],"outboundTag":"direct"},{"network":"tcp,udp","outboundTag":"proxy-a"}]}}"""
        router.files[Paths.ROUTING] = raw
        assertEquals(listOf("AND,((SRC-IP-CIDR,192.0.2.10/32),(DOMAIN,example.com)),DIRECT", "MATCH,PROXY"),
            MihomoConfigBuilder().buildRules(raw))
        assertTrue(runCatching { XrayConfigRemote(router).applyPreset(RoutingPreset.ALL_VPN) }.isFailure)
        assertEquals(raw, router.files[Paths.ROUTING])
        router.files[Paths.ROUTING] = raw.replace(""""source":["192.0.2.10"],""", "")
        val editor = XrayConfigRemote(router)
        editor.applyPreset(RoutingPreset.ALL_VPN, editor.getRoutingConfig().customRoutes)
        assertTrue("full:example.com" in router.files.getValue(Paths.ROUTING))
    }

    @Test fun duplicateLastServerAndFailedReadDoNotChangeOriginalFiles() = runBlocking {
        val router = FilesRouter()
        val draft = XrayDraft(router)
        val editor = XrayConfigRemote(draft)
        val batch = listOf("proxy-d", "proxy-a").map { obj("""{"tag":"$it","protocol":"vless"}""") to null }
        assertTrue(runCatching { editor.importServers(batch, false) }.isFailure)
        assertTrue(draft.changes.isEmpty())
        editor.importServers(batch.take(1), false)
        assertTrue("proxy-d" in draft.readFile(Paths.OUTBOUNDS))
        assertTrue("proxy-d" in draft.readFile(Paths.ROUTING))
        assertEquals(XRAY_CONFIGS, router.files)
        val broken = object : SshConnection by router {
            override suspend fun readFile(path: String): String {
                if (path == Paths.OBSERVATORY) throw RemoteFileReadException(path, RemoteFileReadFailure.TIMEOUT)
                return router.readFile(path)
            }
        }
        assertTrue(runCatching { RouterCommands(router).copyFrom(RouterCommands(broken)) }.isFailure)
        assertTrue(router.commands.none { "XK_BACKUP_OK" in it })
    }

    @Test fun snapshotIncludes08AndRemovalOnlyAffectsManagedFiles() = runBlocking {
        val router = FilesRouter()
        router.files[XraySubscriptionRemote.CONFIG] = "{}"
        router.files["${Paths.CONFIGS_DIR}/99_local.json"] = "{}"
        val files = RouterCommands(router).readAllConfigs()
        assertEquals("{}", files["08_xkeen_subscription.json"])
        val draft = XrayDraft(router)
        draft.loadSnapshot(files.filterKeys { !it.startsWith("07") && !it.startsWith("08") })
        assertEquals(setOf(Paths.OBSERVATORY, XraySubscriptionRemote.CONFIG), draft.changes.keys)
        assertTrue(draft.changes.values.all { it == null })
    }

    @Test fun uploadChecksFailedAndSilentlyDroppedBlocksBeforeRename() = runBlocking {
        val dir = Files.createTempDirectory("upload").toFile()
        try {
            val file = File(dir, "config.json").apply { writeText("original") }
            val text = "тест".repeat(1400)
            for (failure in listOf(1, -1, 0, null)) {
                var chunks = 0
                val result = runCatching {
                    uploadVerified(file.path, text) { command ->
                        if ("printf" in command && ++chunks == 2 && failure != null) SshResult("", "", failure)
                        else runTestShell(command).let { SshResult(it.second, "", it.first) }
                    }
                }
                assertEquals(result.toString(), failure == null, result.isSuccess)
                assertEquals(if (failure == null) text else "original", file.readText())
            }
        } finally { dir.deleteRecursively() }
    }
}
