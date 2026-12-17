package com.xkeen.android.data.remote

import com.xkeen.android.domain.model.RoutingConfig
import com.xkeen.android.domain.model.RoutingPreset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MihomoZonaTest {
    private val editor = MihomoConfigEditor()
    private val dual = editor.enableSubscription(
        MIHOMO_CONFIG.replace("example.org,DIRECT", "zona.pub,DIRECT"),
        "https://first.example/token", "https://second.example/token"
    ).replace("name: SUB-BEST", "name: SUB-BEST\n  filter: chosen")

    @Test fun zonaRoundTripWithTwoSubscriptionsWithoutXray() = runBlocking {
        val router = FakeRouter(dual)
        val remote = MihomoConfigRemote(router)
        val base = RoutingConfig()
        val before = parseYaml(dual)
        val initial = remote.routingConfig(base)
        assertFalse(initial.zonaDirect)
        assertEquals(RoutingPreset.ALL_VPN, initial.preset)
        val (ok, message) = remote.setZonaDirect(true)
        assertTrue(message, ok)
        assertEquals(1, router.tests)
        assertEquals(1, router.reloads)
        assertTrue(remote.routingConfig(base).zonaDirect)
        val after = parseYaml(router.runningConfig)
        assertEquals(before - "rules", after - "rules")
        val rules = after["rules"] as List<*>
        assertEquals(SubscriptionNames.BENCH_RULE, rules.first())
        val zona = rules.filterIsInstance<String>().single { it.startsWith("OR,") }
        assertTrue(zona.endsWith(",DIRECT"))
        for (domain in XrayConfigRemote.ZONA_DOMAINS) {
            assertTrue("(DOMAIN-SUFFIX,${domain.removePrefix("domain:")})" in zona)
        }
        assertTrue("(IP-CIDR,5.35.170.0/24,no-resolve)" in zona)
        assertEquals(before["rules"], rules - zona)
        assertEquals(router.runningConfig, editor.setZonaDirect(router.runningConfig, true))
        assertTrue(remote.setZonaDirect(false).first)
        assertEquals(before, parseYaml(router.runningConfig))
        assertFalse(remote.routingConfig(base.copy(zonaDirect = true)).zonaDirect)
        assertFalse(router.commands.any { "xray" in it || "xkeen -restart" in it })
    }

    @Test fun zonaFailureRollsBackBothSubscriptions() = runBlocking {
        val router = FakeRouter(dual).apply { failFirstReload = true }
        assertFalse(MihomoConfigRemote(router).setZonaDirect(true).first)
        assertEquals(dual, router.files[router.path])
        assertEquals(dual, router.runningConfig)
    }

    @Test fun existingZonaPresetAndAllDirectAreRecognized() {
        val legacy = XrayConfigRemote.ZONA_DOMAINS.map { "DOMAIN-SUFFIX,${it.removePrefix("domain:")},DIRECT" } +
            "IP-CIDR,5.35.170.0/24,DIRECT,no-resolve"
        val raw = editor.replaceRules(MIHOMO_CONFIG, legacy + "MATCH,PROXY")
        assertTrue(editor.routingConfig(raw, RoutingConfig()).zonaDirect)
        assertEquals(listOf("MATCH,PROXY"), parseYaml(editor.setZonaDirect(raw, false))["rules"])
        val direct = editor.replaceRules(dual, listOf("MATCH,DIRECT"))
        assertEquals(RoutingPreset.ALL_DIRECT, editor.routingConfig(direct, RoutingConfig()).preset)
        assertThrows(IllegalArgumentException::class.java) { editor.setZonaDirect(direct, true) }
    }
}
