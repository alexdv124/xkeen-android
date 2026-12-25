package com.xkeen.android.data.remote

import com.xkeen.android.domain.model.ProxyCore
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Exercise the shipped shell in a temporary Entware tree. No network or router access. */
class GeoUpdatesTest {
    private val root = Files.createTempDirectory("geo-local").toFile()
    private val cfg = root.resolve("config.yaml").apply { writeText("geodata-mode: true\n") }
    private val site = root.resolve("geosite.dat")
    private val ip = root.resolve("geoip.dat")
    private val lock = root.resolve("lock")
    private val env = mapOf("XK_CONFIG_LOCK" to lock.path, "PATH" to "$root:${System.getenv("PATH")}", "LC_ALL" to "C")
    private val complete = "Обновление установленных баз GeoFile/GeoIPSET завершено"
    private fun stub(name: String, body: String) {
        root.resolve(name).apply { writeText("#!/bin/sh\n$body\n"); check(setExecutable(true)) }
    }
    init {
        root.resolve("dat").mkdir()
        for (f in listOf(ip,site)) {
            f.writeText("old")
            root.resolve("dat/${f.nameWithoutExtension}_v2fly.dat").writeText("old")
        }
        stub("pidof", "exit 0")
        stub("df", "echo 'disk 500000 100 499900 1% /opt'")
        stub("mihomo", "test \"$1\" = -t")
        stub("xray", "test \"$2\" = -test")
        stub("yq", "echo 9090")
        stub("curl", """
            case "$*" in
                */version) echo '{"version":"v1"}' ;;
                */delay*) echo '{"delay":42}' ;;
                */configs*) echo reload >> '$root/reloads'; echo 204 ;;
                *) exit 1 ;;
            esac
        """.trimIndent())
        stub("xkeen", """
            [ "$1" = -ug ] || exit 99
            for f in geoip geosite; do printf newer > "$root/dat/${'$'}{f}_v2fly.dat"; done
            printf '\033[32mКонтрольная сумма SHA-256 файла geosite.dat проверена\033[0m\n'
            echo 'GeoSite Re:filter успешно обновлён'
            echo '$complete'
        """.trimIndent())
    }
    @After fun clean() { root.deleteRecursively() }

    private fun local(s: String) = s.replace("/opt/etc/xray/dat", "$root/dat")
        .replace("/opt/etc/xkeen-android/geo", "$root/job")
        .replace("/opt/etc/xray/configs", "$root/configs")
    private fun shell(s: String): String {
        val (rc,text) = runTestShell(local(s), env)
        assertEquals(text,0,rc)
        return text.trim()
    }
    private fun status() = GeoUpdates.parse(shell(GeoUpdates.statusCommand()))
    private fun inspect() = shell(GeoUpdates.inspect(cfg.path, cfg.readText()))
    private fun worker(action: GeoAction, core: ProxyCore = ProxyCore.MIHOMO): String {
        val file = Files.createTempFile(root.toPath(), "task", ".sh").toFile()
        file.writeText(local(GeoUpdates.worker(action,core,cfg.path,cfg.readText(),file.path)))
        return file.path
    }
    private fun run(action: GeoAction = GeoAction.UPDATE, success: Boolean = true, core: ProxyCore = ProxyCore.MIHOMO, warning: Boolean = false) {
        val (rc, text) = runTestShell("sh '${worker(action,core)}'", env)
        val s = status()
        assertEquals("$text $s", success, rc == 0)
        assertEquals("$text $s", if (success) "done" else if (warning) "warning" else "failed", s.phase)
        assertEquals(action, s.action)
        assertFalse(lock.exists())
    }

    @Test fun retryAfterHealthFailureRemembersOriginalCopy() {
        stub("mihomo","exit 1")
        run(success=false,warning=true)
        assertFalse("доступна" in inspect())
        stub("mihomo","exit 0")
        run()
        assertTrue("доступна" in inspect())
        run(GeoAction.SYNC)
        assertEquals("newer",ip.readText())
    }

    @Test fun separateUserConfirmationAndVerifiedReload() {
        assertEquals("idle",status().phase)
        assertTrue("совпадает" in inspect())
        run()
        assertEquals("old",site.readText())
        assertFalse(root.resolve("reloads").exists())
        assertEquals(2,inspect().lines().count { "доступна синхронизация" in it })
        run(GeoAction.SYNC)
        assertEquals("newer",site.readText())
        assertEquals("newer",ip.readText())
        assertEquals(1,root.resolve("reloads").readLines().size)
        assertEquals(2,status().logs.size)
        assertFalse("доступна" in inspect())
    }

    @Test fun protectIndependentFilesAndMmdb() {
        ip.writeText("custom")
        run()
        run(GeoAction.SYNC)
        assertEquals("custom",ip.readText())
        cfg.writeText("geodata-mode: false\n")
        val mmdb = root.resolve("Country.mmdb").apply { writeText("private") }
        run()
        assertTrue("MMDB" in inspect())
        run(GeoAction.SYNC, false)
        assertEquals("private",mmdb.readText())
    }

    @Test fun refuseChangesBetweenStepsAndSymlinks() {
        val script = worker(GeoAction.UPDATE)
        cfg.appendText("# edited\n")
        assertNotEquals(0,runTestShell("sh '$script'",env).first)
        run()
        ip.writeText("private")
        site.delete()
        val custom = root.resolve("private").apply { writeText("old") }
        Files.createSymbolicLink(site.toPath(), custom.toPath())
        run(GeoAction.SYNC, false)
        assertEquals("private",ip.readText())
        assertEquals("old",custom.readText())
    }

    @Test fun failedValidationNeverTouchesFilesOrHashes() {
        val marker = root.resolve(".xkeen-geoip.dat.sha256").apply { writeText("earlier") }
        run()
        stub("mihomo","exit 1")
        run(GeoAction.SYNC,false)
        assertEquals("old",site.readText())
        assertEquals("old",ip.readText())
        assertEquals("earlier",marker.readText())
        assertFalse(root.resolve(".xkeen-geosite.dat.sha256").exists())
        assertFalse(root.resolve("reloads").exists())
        assertTrue("не менялись" in status().lastLine)
    }

    @Test fun failedApiReloadRollsBackAndReloadsAgain() {
        run()
        val curl = root.resolve("curl")
        curl.writeText(curl.readText().replace("echo 204","if [ \"$(cat '$ip')\" = old ]; then echo 204; else echo 500; fi"))
        run(GeoAction.SYNC,false)
        assertEquals("old",ip.readText())
        assertEquals(2,root.resolve("reloads").readLines().size)
        assertTrue("восстановлены" in status().logs.getValue(GeoAction.SYNC))
    }

    @Test fun failedProbeAfterReloadAlsoRollsBack() {
        run()
        stub("sleep","exit 0")
        val curl = root.resolve("curl")
        curl.writeText(curl.readText().replace("*/delay*)", "*/delay*) [ \"$(cat '$ip')\" = old ] || exit 1;"))
        run(GeoAction.SYNC,false)
        assertEquals("old",site.readText())
        assertEquals(2,root.resolve("reloads").readLines().size)
    }

    @Test fun partialDownloadOrErrorIsNotCompletion() {
        for (body in listOf("exit 0","echo 'GeoSite Re:filter успешно обновлён'", "echo '$complete'; exit 1",
            "echo 'Ошибка проверки'; echo '$complete'", "echo 'Размер файла не совпал'; echo '$complete'")) {
            stub("xkeen",body)
            run(success=false)
            assertFalse("доступна" in inspect())
        }
    }

    @Test fun insufficientSpaceStopsBeforeXkeen() {
        stub("df","echo 'disk 10000 9999 1 99% /opt'")
        run(success=false)
        assertTrue("Недостаточно места" in status().lastLine)
        assertEquals("old",root.resolve("dat/geoip_v2fly.dat").readText())
    }

    @Test fun xrayUsesStockUpdaterOnlyAndRequiresHealthyCore() {
        run(core=ProxyCore.XRAY)
        assertEquals("old",site.readText())
        assertTrue("не проверялась" in status().lastLine)
        stub("xray","exit 1")
        run(success=false,core=ProxyCore.XRAY,warning=true)
    }

    @Test fun detachedWorkerSurvivesHangupBlocksSecondAndSupportsReopen() {
        stub("xkeen","echo progress; while [ ! -f '$root/go' ]; do sleep 1; done; echo '$complete'")
        try {
            assertEquals("started",shell(GeoUpdates.launch(worker(GeoAction.UPDATE))))
            assertTrue(status().running)
            shell("kill -HUP $(cat '$lock/pid')")
            assertEquals("busy",shell(GeoUpdates.launch(worker(GeoAction.UPDATE))))
            assertTrue(status().running)
        } finally { root.resolve("go").createNewFile() }
        for (i in 1..60) { if (!status().running) break; Thread.sleep(100) }
        assertEquals("done",status().phase)
        root.resolve("job/state").writeText("update running 12345678 1\n")
        assertEquals("interrupted",status().phase)
    }

    @Test fun logCannotForgeStateOrExposeLinks() {
        val parsed = GeoUpdates.parse("XK_GEO update failed\nupdate XK_GEO sync done\nupdate https://test.invalid/key\nupdate \u001b[32mOK\u001b[0m\nXK_END\n")
        assertEquals("failed",parsed.phase)
        assertEquals("OK",parsed.lastLine)
        assertFalse("key" in parsed.logs.toString())
        assertTrue(runCatching { GeoUpdates.parse("XK_GEO update done") }.isFailure)
    }
}
