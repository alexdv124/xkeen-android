package com.xkeen.android.data.remote

import com.xkeen.android.domain.model.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class MihomoRoutingTest {
    private val editor = MihomoConfigEditor()
    private val dual = editor.setZonaDirect(editor.enableSubscription(
        MIHOMO_CONFIG.replace("DOMAIN-SUFFIX,example.org,DIRECT", "DOMAIN-KEYWORD,example,Work"),
        "https://first.example/token", "https://second.example/token"
    ).replace("name: SUB-BEST", "name: SUB-BEST\n  filter: chosen"), true)
    private fun rules(raw: String) = parseYaml(raw)["rules"] as List<*>
    private fun read(raw: String) = editor.routingConfig(raw, RoutingConfig(quicBlocked = false))
    private fun change(raw: String, modify: RoutingConfig.() -> RoutingConfig): String {
        val before = read(raw)
        return editor.editRouting(raw, before, modify(before))
    }

    @Test fun allPresetsWorkWithoutXray() = runBlocking {
        val router = FakeRouter(dual)
        val remote = MihomoConfigRemote(router)
        val before = read(dual)
        assertEquals(RoutingPreset.ALL_VPN, before.preset)
        assertTrue(before.zonaDirect)
        for (preset in listOf(RoutingPreset.RU_DIRECT, RoutingPreset.ALL_DIRECT, RoutingPreset.ALL_VPN, RoutingPreset.RU_DIRECT)) {
            val current = read(router.runningConfig)
            val (ok, detail) = remote.editRouting(current, current.copy(preset = preset))
            assertTrue(detail, ok)
            val raw = router.runningConfig
            assertEquals(before.copy(preset = preset), read(raw))
            val rules = rules(raw)
            assertEquals(SubscriptionNames.BENCH_RULE, rules.first())
            for (key in listOf("proxy-providers", "proxy-groups","proxies","listeners","dns")) {
                assertEquals(parseYaml(dual)[key], parseYaml(raw)[key])
            }
            if (preset == RoutingPreset.ALL_DIRECT) {
                assertEquals(listOf(SubscriptionNames.BENCH_RULE, "MATCH,DIRECT"), rules)
            } else {
                assertEquals("MATCH,PROXY", rules.last())
                assertTrue(rules.containsAll(SubscriptionNames.GEO_RULES))
                assertTrue("DOMAIN-KEYWORD,example,Work" in rules)
                for (entry in listOf("DOMAIN-SUFFIX,ru,DIRECT","DOMAIN-SUFFIX,xn--p1ai,DIRECT",
                    "GEOSITE,category-ru,DIRECT","GEOIP,RU,DIRECT,no-resolve")) {
                    assertEquals(if (preset == RoutingPreset.RU_DIRECT) 1 else 0, rules.count { it == entry })
                }
                if (preset == RoutingPreset.RU_DIRECT) {
                    assertTrue(rules.indexOf(SubscriptionNames.GEO_RULES.last()) < rules.indexOf("GEOSITE,category-ru,DIRECT"))
                }
            }
        }
        assertEquals(4, router.tests)
        assertEquals(4, router.reloads)
        assertFalse(router.commands.any { "05_routing.json" in it || "xkeen -restart" in it })
    }

    @Test fun subscriptionRefreshAndDirectModeKeepDeviceAndFeatureRules() {
        var raw = change(dual) { copy(preset = RoutingPreset.RU_DIRECT) }
        raw = change(raw) { copy(youtubeUnblock = true) }
        raw = change(raw) { copy(aqaraEnabled = true) }
        val routes = listOf(CustomRoute("192.168.1.110","proxy",routeType="source"),
            CustomRoute("openai.com","direct",routeType="domain"), CustomRoute("203.0.113.0/24","direct"))
        for (route in routes) raw = change(raw) { copy(customRoutes = customRoutes + route) }
        raw = change(raw) { copy(preset = RoutingPreset.ALL_DIRECT) }
        raw = editor.enableSubscription(raw, "https://first.example/token", "https://second.example/token")
        assertEquals(listOf(SubscriptionNames.BENCH_RULE, "MATCH,DIRECT"), rules(raw))
        raw = change(raw) { copy(preset = RoutingPreset.RU_DIRECT) }
        val state = read(raw)
        assertTrue(state.aqaraEnabled && state.youtubeUnblock && state.zonaDirect)
        assertEquals(routes.toSet(), state.customRoutes.toSet())
        val rules = rules(raw)
        assertEquals("SRC-IP-CIDR,192.168.1.110/32,PROXY", rules[1])
        assertTrue(rules.indexOf("DOMAIN-SUFFIX,openai.com,DIRECT") < rules.indexOf("DOMAIN-SUFFIX,openai.com,SUB-GEO"))
        assertTrue(rules.indexOf("DOMAIN-SUFFIX,googlevideo.com,PROXY") < rules.indexOf("GEOIP,RU,DIRECT,no-resolve"))
        raw = change(raw) { copy(aqaraEnabled = false, youtubeUnblock = false, customRoutes = emptyList()) }
        assertEquals(read(dual).copy(preset = RoutingPreset.RU_DIRECT), read(raw))
    }

    @Test fun rejectStaleAndAmbiguousConfig() {
        val old = read(dual)
        val changed = change(dual) { copy(youtubeUnblock = true) }
        assertThrows(IllegalArgumentException::class.java) { editor.editRouting(changed, old, old.copy(preset = RoutingPreset.RU_DIRECT)) }
        assertThrows(IllegalArgumentException::class.java) {
            change(dual.replace("MATCH,PROXY","MATCH,Work")) { copy(preset = RoutingPreset.RU_DIRECT) }
        }
    }

    @Test fun configValidationFailurePreservesLiveFile() = runBlocking {
        val router = FakeRouter(dual).apply { validConfig = false }
        val state = read(dual)
        assertFalse(MihomoConfigRemote(router).editRouting(state, state.copy(preset=RoutingPreset.RU_DIRECT)).first)
        assertEquals(dual,router.runningConfig)
        assertEquals(0,router.reloads)
    }

    @Test fun localGeoFilesSeedOnceAndRespectExistingMode() {
        val dir = Files.createTempDirectory("xkeen-geo").toFile()
        try {
            fun prepare(mode: Boolean?): String {
                val cmd = MihomoGeo.command(dir.path,mode).replace("/opt/etc/xray/dat",dir.path)
                val (code, messages) = runTestShell(cmd,emptyMap())
                assertEquals(messages,0,code)
                return messages.trim()
            }
            val country = dir.resolve("Country.mmdb")
            country.writeText("existing")
            for (kind in listOf("geoip","geosite")) dir.resolve("${kind}_v2fly.dat").writeText(kind)
            assertEquals("",prepare(null))
            assertFalse(dir.resolve("geoip.dat").exists())
            assertEquals("geosite",dir.resolve("geosite.dat").readText())
            country.delete()
            assertEquals("",prepare(false))
            assertEquals("DAT",prepare(null))
            dir.resolve("geoip_v2fly.dat").writeText("changed")
            assertEquals("DAT",prepare(true))
            assertEquals("geoip",dir.resolve("geoip.dat").readText())
        } finally { dir.deleteRecursively() }
    }
}
