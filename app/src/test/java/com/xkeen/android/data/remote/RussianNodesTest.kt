package com.xkeen.android.data.remote

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.File

class RussianNodesTest {
    private val editor = MihomoConfigEditor()
    private val raw = """
        proxy-providers:
          personal: {type: file, path: ./manual.yaml, exclude-filter: Test}
        proxy-groups:
          - {name: PROXY, type: select, proxies: [DIRECT]}
        rules: [ "MATCH,PROXY" ]
    """.trimIndent()
    private val a = "https://one.test/sub"
    private val b = "https://two.test/sub"

    @Test fun labels() {
        listOf("🇷🇺 1", "RU01", "[1] Russia #2", "[2] РОССИЯ", "москва-2", "RU_3", "RUS", "СПБ", "Saint Petersburg").forEach {
            assertTrue(it, RussianNodes.matches(it))
        }
        listOf("Belarus", "Brussels", "Peru", "GruVPN", "Москвач", "🇸🇪 SE #4", "RUssell", "BY-RUby").forEach {
            assertFalse(it, RussianNodes.matches(it))
        }
    }

    @Test fun refusesEmptyProvider() {
        assertTrue(RussianNodes.emptySource(listOf("Russia", "COMPATIBLE"), false))
        assertTrue(RussianNodes.emptySource(listOf("[1] RU", "[2] Berlin"), true))
        assertFalse(RussianNodes.emptySource(listOf("[1] RU", "[1] Sweden", "[2] Berlin"), true))
        assertFalse(RussianNodes.emptySource(listOf("Sweden"), false))
    }

    @Test fun preservesOtherProvidersExistingFiltersAndLinks() {
        val old = editor.enableSubscription(raw, a, b).replace("type: http", "type: http\n    exclude-filter: Trial")
        val enabled = editor.setRussiaFilter(old, true)
        assertTrue(editor.excludesRussia(enabled))
        val providers = parseYaml(enabled)["proxy-providers"] as Map<*, *>
        for (key in SubscriptionNames.providers(true)) {
            assertEquals("Trial|${RussianNodes.PATTERN}", (providers[key] as Map<*, *>)["exclude-filter"])
        }
        assertEquals(parseYaml(enabled), parseYaml(editor.setRussiaFilter(enabled, true)))
        assertTrue(enabled.contains("exclude-filter: Test"))
        assertEquals(a, editor.subscriptionUrl(enabled))
        assertEquals(b, editor.secondSubscriptionUrl(enabled))
        assertEquals(parseYaml(old), parseYaml(editor.setRussiaFilter(enabled, false)))
        assertTrue(editor.excludesRussia(editor.carrySubscription(enabled, raw)))
    }

    @Test fun followsSubscriptionChangesAndStaleGroups() {
        val one = editor.enableSubscription(raw, a)
        assertFalse(editor.excludesRussia(one))
        val both = editor.enableSubscription(editor.setRussiaFilter(one, true), a, b)
        assertTrue(editor.excludesRussia(both))
        assertTrue(editor.excludesRussia(editor.enableSubscription(both, b)))
        val old = both.replace("name: SUB-BEST", "name: SUB-BEST\n  filter: RU01")
            .replace("name: SUB-GEO", "name: SUB-GEO\n  filter: Sweden")
        val result = editor.setRussiaFilter(old, true, setOf(SubscriptionNames.BEST))
        assertFalse(result.contains("filter: RU01"))
        assertTrue(result.contains("filter: Sweden"))
        assertFalse(editor.excludesRussia(editor.setRussiaFilter(result, false)))
    }

    @Test fun dualFilterWithoutJqRegexVerifiesSecondFeedAndRestoresOnFailure() {
        val dir = Files.createTempDirectory("ru-dual").toFile()
        try {
            val cfg = File(dir, "cfg")
            val staged = File(dir, "next")
            val cmd = MihomoConfigTransaction.command(cfg.path, "old", staged.path,
                File(dir, "backup").path, MihomoApi.Controller("127.0.0.1:1", ""), true, true, true)
            for ((name, marker) in listOf("[2] Brussels" to "XK_APPLIED", "[2] Россия" to "XK_FILTER_2",
                "[1] Sweden" to "XK_PROVIDER_2", "[2] Paris" to "XK_FILTER_CHECK")) {
                cfg.writeText("old")
                staged.writeText("new")
                val stub = """
                    jq() {
                        case "$*" in *'test('*|*'match('*) return 5;; esac
                        command jq "$@"
                    }
                    curl() {
                        case "$*" in
                            */xk-sub) echo '{"proxies":[{"name":"[1] Peru"}]}';;
                            */xk-sub-2) echo '{"proxies":[{"name":"$name"}]}';;
                            *) echo 204;;
                        esac
                    }
                    ${if (marker == "XK_FILTER_CHECK") "yq() { return 1; }" else ""}
                """.trimIndent()
                val result = runTestShell(stub + "\n" + cmd, mapOf("XK_CONFIG_LOCK" to File(dir, "lock").path))
                assertTrue(result.second, marker in result.second.lines())
                val ok = marker == "XK_APPLIED"
                assertEquals(ok, result.first == 0)
                if (!ok) assertTrue(result.second, "XK_ROLLED_BACK" in result.second)
                assertEquals(if (ok) "new" else "old", cfg.readText())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun transactionRejectsEmptyAndUnfilteredProvider() {
        val dir = Files.createTempDirectory("ru-provider").toFile()
        try {
            for (name in listOf("Russia", "русский 🇷🇺", "РОССИЯ", "RU01", "", "Brussels")) {
                val cfg = File(dir, "cfg").apply { writeText("old") }
                val staged = File(dir, "staged").apply { writeText("new") }
                val body = if (name.isEmpty()) "[]" else """[{"name":"$name"}]"""
                val fake = """curl() { case "$*" in *providers*) echo '{"proxies":$body}';; *) echo 204;; esac; }"""
                val cmd = MihomoConfigTransaction.command(cfg.path, "old", staged.path,
                    File(dir, "backup").path, MihomoApi.Controller("127.0.0.1:1",""), true, false, true)
                val out = runTestShell(fake + "\n" + cmd, mapOf("XK_CONFIG_LOCK" to File(dir, "lock").path))
                val ok = name == "Brussels"
                assertEquals("$name ${out.second}", ok, out.first == 0)
                assertEquals(if (ok) "new" else "old", cfg.readText())
            }
        } finally { dir.deleteRecursively() }
    }
}
