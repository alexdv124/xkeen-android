package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.*
import com.xkeen.android.domain.model.*
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalAuditTest {
    private val editor = MihomoConfigEditor()
    private fun read(raw: String) = editor.routingConfig(raw, RoutingConfig())
    private fun change(raw: String, fn: RoutingConfig.() -> RoutingConfig): String {
        val old = read(raw)
        return editor.editRouting(raw, old, fn(old))
    }
    private val first = "https://one.example/feed"
    private val second = "https://two.example/feed"

    @Test fun missingRulesStartInStandardButMalformedJsonIsRejected() {
        val builder = MihomoConfigBuilder()
        assertTrue("GEOSITE,category-ru,DIRECT" in builder.buildRules("{}"))
        assertTrue("GEOIP,RU,DIRECT,no-resolve" in builder.buildRules("""{"routing":{"rules":[]}}"""))
        assertTrue(runCatching { builder.buildRules("{bad") }.isFailure)
    }

    @Test fun firstSubscriptionUsesStandardOnlyWhenRulesAreEmpty() {
        for (raw in listOf("{}", "rules: []", "rules:")) {
            val result = editor.enableSubscription(raw,first,useDat=true)
            assertEquals(RoutingPreset.RU_DIRECT,read(result).preset)
            assertEquals(true,parseYaml(result)["geodata-mode"])
            assertEquals("MATCH,PROXY",(parseYaml(result)["rules"] as List<*>).last())
        }
        for (target in listOf("DIRECT","PROXY")) {
            val raw = editor.enableSubscription("rules: ['MATCH,$target']",first,second)
            assertEquals(if (target == "DIRECT") RoutingPreset.ALL_DIRECT else RoutingPreset.ALL_VPN,read(raw).preset)
        }
        assertThrows(IllegalArgumentException::class.java) { editor.enableSubscription("rules: wrong",first) }
        assertThrows(IllegalArgumentException::class.java) { read("rules: ['MATCH,Work']") }
        assertThrows(IllegalArgumentException::class.java) { read("mode: global\nrules: ['MATCH,PROXY']") }
    }

    @Test fun rebuildKeepsBothSubscriptionsSelectorsAndPausedRules() {
        val dual = editor.enableSubscription(MIHOMO_CONFIG,first,second)
            .replace("name: SUB-BEST","name: SUB-BEST\n  filter: chosen")
        val zona = editor.setZonaDirect(dual,true)
        val standard = change(zona) { copy(preset = RoutingPreset.RU_DIRECT, youtubeUnblock = true) }
        for (raw in listOf(standard,change(standard) { copy(preset=RoutingPreset.ALL_DIRECT) })) {
            val updated = editor.rebuild(raw,MIHOMO_CONFIG.replace("proxy-old","proxy-fresh"))
            val result = parseYaml(updated)
            for (key in listOf("rules",MihomoRouting.PAUSED,"proxy-providers","listeners","dns","secret")) {
                assertEquals(key,parseYaml(raw)[key],result[key])
            }
            assertEquals(read(raw),read(updated))
            assertEquals(setOf("proxy-old","proxy-fresh"),editor.proxyNames(updated))
            assertEquals(second,editor.secondSubscriptionUrl(updated))
            val groups = entries(result,"proxy-groups")
            assertEquals("chosen",groups.single { it["name"] == "SUB-BEST" }["filter"])
            assertTrue("proxy-fresh" in (groups.single { it["name"] == "PROXY" }["proxies"] as List<*>))
        }
        assertThrows(IllegalArgumentException::class.java) { editor.rebuild("rules: wrong",MIHOMO_CONFIG) }
    }

    @Test fun disablingFeaturesKeepsPartialHandwrittenRules() {
        val manual = listOf(XrayConfigRemote.YOUTUBE_DOMAINS.first(), XrayConfigRemote.AQARA_DOMAINS.first())
            .map { "DOMAIN-SUFFIX,${it.removePrefix("domain:")},PROXY" }
        val raw = editor.replaceRules(MIHOMO_CONFIG,manual+"MATCH,PROXY")
        val enabled = change(raw) { copy(youtubeUnblock=true,aqaraEnabled=true) }
        val saved = editor.enableSubscription(enabled, first, second)
        val disabled = change(saved) { copy(youtubeUnblock=false,aqaraEnabled=false) }
        assertEquals(manual+"MATCH,PROXY",parseYaml(editor.disableSubscription(disabled))["rules"])
    }

    @Test fun resolverAddressIsNotAnAnswer() {
        val header = "Server: router\nAddress 1: 192.0.2.1 router\n"
        assertTrue(dnsAnswers(header+"** SERVFAIL").isEmpty())
        assertEquals(listOf("203.0.113.1","2001:db8::1"), dnsAnswers(header+
            "Name: example.org\nAddress 1: 203.0.113.1 example.org\nAddress: 2001:db8::1"))
    }

    private class Service : SshConnection {
        var state = "off"
        var writes = 0
        var apply = true
        var result = SshResult("xkeen-ok\n","",0)
        override suspend fun readFile(path: String): String = error("unexpected")
        override suspend fun writeFileB64(path: String, content: String) = error("unexpected")
        override suspend fun exec(cmd: String, timeout: Int): SshResult = when (cmd) {
            XkeenService.readAutostart -> SshResult(state,"",0)
            "xkeen -auto on", "xkeen -auto off" -> {
                writes++
                if (apply) state = cmd.substringAfterLast(" ")
                SshResult("","",0)
            }
            "echo xkeen-ok" -> result
            else -> error(cmd)
        }
    }

    @Test fun bootStateIsReadWithoutStartingOrSourcingTheService() {
        val dir=Files.createTempDirectory("boot").toFile()
        try {
            val init=dir.resolve("S05xkeen")
            init.writeText("#!/bin/sh\n#start_auto=on\n  start_auto=\"off\" # test\nexit 1\n")
            assertTrue(init.setExecutable(true))
            val result=runTestShell(XkeenService.readAutostart.replace("/opt/etc/init.d",dir.path))
            assertEquals(0,result.first)
            assertEquals("off",result.second.trim())
        } finally { dir.deleteRecursively() }
    }

    @Test fun verifyBootChangeAndDoNotToggleAnUnknownService() = runBlocking {
        val service=Service()
        val cmds=RouterCommands(service)
        cmds.setAutostart(true)
        cmds.setAutostart(true)
        assertEquals(1,service.writes)
        service.apply=false
        assertTrue(runCatching { cmds.setAutostart(false) }.isFailure)
        service.state="on\noff"
        assertNull(cmds.autostart())
        assertTrue(runCatching { cmds.setAutostart(false) }.isFailure)
        assertEquals(2,service.writes)
    }

    @Test fun sshRequiresCompleteMarkerAndSuccessfulExit() = runBlocking {
        val service=Service()
        service.checkShell()
        for (result in listOf(SshResult("xkeen-ok","",-1),SshResult("echo xkeen-ok","",0),SshResult("","",0))) {
            service.result=result
            assertTrue(runCatching { service.checkShell() }.isFailure)
        }
    }

    @Test fun oneLostProbeDoesNotDropConnectionAndSuccessResetsTheCounter() = runBlocking {
        var calls = 0
        val fixture = object : SshConnection by Service() {
            override suspend fun exec(cmd: String, timeout: Int): SshResult {
                calls++
                return if (calls == 2) SshResult("xkeen-ok","",0) else SshResult("","",1)
            }
        }
        kotlinx.coroutines.withTimeout(1500) { fixture.awaitConnectionLoss(1,1) }
        assertEquals(4,calls)
    }

    @Test fun failedInstallCannotPassBecauseAnOlderBinaryExists() = runBlocking {
        val fixture = object : SshConnection by Service() {
            override suspend fun exec(cmd: String, timeout: Int): SshResult = when {
                "xkeen -um" in cmd -> SshResult("","install failed",1)
                "command -v mihomo" in cmd -> SshResult("/opt/bin/mihomo","",0)
                else -> SshResult("","",0)
            }
        }
        val result = RouterCommands(fixture).installOrUpdateMihomo()
        assertFalse(result.ok)
        assertTrue("install failed" in result.detail)
    }

    @Test fun connectionErrorsAreReadableWithoutTheJavaStack() {
        val error = Exception("Session.connect", java.net.ConnectException("Connection refused"))
        assertTrue("Entware" in error.connectionMessage())
        assertFalse("java.net" in error.connectionMessage())
    }

    @Test fun unsuccessfulGeoUpdatesNeverReportSuccess() {
        for (result in listOf(SshResult("updated","",1),SshResult("updated","error",0),
            SshResult("Ошибка. Обновление завершено","",0),SshResult("","",0),SshResult("","not found",127))) {
            assertFalse(MihomoGeo.xkeenUpdated(result))
            assertFalse(MihomoGeo.result(result).first)
        }
        assertTrue(MihomoGeo.xkeenUpdated(SshResult("Обновление установленных баз GeoFile/GeoIPSET завершено","",0)))
    }

    @Test fun geoUpdateRollsBackOnValidationFailureAndProtectsCustomData() {
        val dir=Files.createTempDirectory("xkeen-geo-test").toFile()
        try {
            val cfg=dir.resolve("config.yaml").apply { writeText("geodata-mode: true\n") }
            val ip=dir.resolve("geoip.dat")
            val site=dir.resolve("geosite.dat")
            val src=dir.resolve("sources").apply { mkdir() }
            val env=mapOf("XK_CONFIG_LOCK" to dir.resolve("lock").path)
            fun reset() {
                for (file in listOf(ip,site)) {
                    file.writeText("old")
                    src.resolve(file.nameWithoutExtension+"_v2fly.dat").writeText("old")
                }
            }
            fun update(validation: Int=0, inspect: Boolean=false): Pair<Int,String> {
                val mock = """
                    xkeen() {
                        [ "$1" = -ug ] || return 1
                        echo newer > '$src/geoip_v2fly.dat'
                        echo newer > '$src/geosite_v2fly.dat'
                        echo updated
                    }
                    mihomo() { return $validation; }
                """.trimIndent()
                val code = MihomoGeo.geoCommand(cfg.path,cfg.readText(),!inspect)
                    .replace("/opt/etc/xray/dat",src.path)
                return runTestShell(mock+"\n"+code,env)
            }
            reset()
            assertTrue("совпадает" in update(inspect=true).second)
            val bad = update(1)
            assertEquals(bad.second,25,bad.first)
            assertEquals("old",ip.readText())
            assertEquals("old",site.readText())
            reset()
            val good=update()
            assertEquals(good.second,0,good.first)
            assertEquals("XK_GEO 2 yes",good.second.trim())
            assertEquals("newer",ip.readText().trim())
            ip.writeText("custom")
            assertEquals("XK_GEO 1 no",update().second.trim())
            assertEquals("custom",ip.readText())
            cfg.writeText("geodata-mode: false\n")
            dir.resolve("Country.mmdb").writeText("mmdb")
            assertTrue("Country.mmdb" in update(inspect=true).second)
            assertEquals("XK_GEO 1 no",update().second.trim())
            assertEquals("mmdb",dir.resolve("Country.mmdb").readText())
            assertFalse(dir.resolve("lock").exists())
        } finally { dir.deleteRecursively() }
    }
}
