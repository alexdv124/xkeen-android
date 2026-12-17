package com.xkeen.android.data.remote

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DualSubscriptionTest {
    private val editor = MihomoConfigEditor()
    private val a = "https://a.example/token"
    private val b = "https://b.example/token"
    private val both = editor.enableSubscription(MIHOMO_CONFIG, a, b)
    private fun providers(raw: String) = parseYaml(raw)["proxy-providers"] as Map<*, *>
    private fun entry(raw: String, key: String) = providers(raw)[key] as Map<*, *>

    @Test fun sharedGroupsHaveDistinctNamesAndCaches() {
        val keys = SubscriptionNames.providers(true)
        assertEquals(b, editor.secondSubscriptionUrl(both))
        for (g in entries(parseYaml(both), "proxy-groups").filter { it["name"] in SubscriptionNames.GROUPS }) {
            assertEquals(keys, g["use"])
        }
        keys.forEachIndexed { index, key ->
            val item = entry(both, key)
            assertEquals("DIRECT", item["proxy"])
            assertEquals(mapOf("additional-prefix" to "[${index+1}] "), item["override"])
        }
        assertNotEquals(entry(both, keys.first())["path"], entry(both, keys.last())["path"])
        val filtered = both.replace("name: SUB-BEST", "name: SUB-BEST\n  filter: oldBest")
        val rebuilt = editor.carrySubscription(filtered, MIHOMO_CONFIG)
        assertEquals(b, editor.secondSubscriptionUrl(rebuilt))
        assertTrue("oldBest" in rebuilt)
        assertFalse("oldBest" in editor.enableSubscription(filtered, a, "$b/new"))
        assertEquals(providers(MIHOMO_CONFIG), providers(editor.disableSubscription(both)))
    }

    @Test fun promotionAndReturnToOne() {
        for (link in listOf(a, b)) {
            val one = editor.enableSubscription(both, link)
            assertNull(editor.secondSubscriptionUrl(one))
            assertEquals(link, editor.subscriptionUrl(one))
            assertFalse(SubscriptionNames.SECOND in providers(one))
            assertFalse("override" in entry(one, SubscriptionNames.PROVIDER))
            assertEquals(entry(both, if (link == a) "xk-sub" else "xk-sub-2")["path"], entry(one, "xk-sub")["path"])
        }
    }

    @Test fun rejectsDuplicatesAndUnmanagedNameCollision() {
        for (bad in listOf(a, "$a#x", "https://u:p@host", "https://bad:65536", "file:///tmp/x")) {
            assertThrows(IllegalArgumentException::class.java) { subscriptionUrls(a, bad) }
        }
        val custom = MIHOMO_CONFIG.replace("proxy-providers:", "proxy-providers:\n  xk-sub-2: {type: file, path: custom}")
        assertThrows(IllegalArgumentException::class.java) { editor.enableSubscription(custom, a, b) }
        assertEquals(providers(custom), providers(editor.disableSubscription(editor.enableSubscription(custom, a))))
    }

    @Test fun verificationRollsBackBothWhenSecondEmptyOrMisnamed() {
        val dir = Files.createTempDirectory("dual").toFile()
        try {
            for (name in listOf("", "First", "[2] First")) {
                val cfg = File(dir, "cfg").apply { writeText("old") }
                val next = File(dir, "next").apply { writeText("new") }
                val nodes = if (name.isEmpty()) "[]" else """[{"name":"$name"}]"""
                val mock = """curl() { case "${'$'}*" in
                    */xk-sub-2) echo '{"proxies":$nodes}';;
                    */xk-sub) echo '{"proxies":[{"name":"[1] First"}]}';;
                    *) echo 204;; esac; }"""
                val script = MihomoConfigTransaction.command(cfg.path, "old", next.path,
                    File(dir, "backup").path, MihomoApi.Controller("localhost", ""), true, true)
                val result = runTestShell(mock + "\n" + script, mapOf("XK_CONFIG_LOCK" to File(dir,"lock").path))
                assertEquals(result.second, name.startsWith("[2]"), result.first == 0)
                assertEquals(if (result.first == 0) "new" else "old", cfg.readText())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun dailyTriesBothAndBenchmarksOnceOnPartialFailure() {
        val source = scriptResource("xk-sub.sh")
        val logic = source.substring(source.indexOf("refresh_provider()"), source.indexOf("has_provider()"))
        val nodes = source.substring(source.indexOf("provider_nodes()"), source.indexOf("state_get()"))
        val dir = Files.createTempDirectory("dual").toFile()
        try {
            for (fail in listOf("xk-sub", "xk-sub-2", "both", "none")) {
                val shell = """
                    PROVIDERS="xk-sub xk-sub-2"; XK_DIR='$dir'; SOURCE_FILE=a
                    provider_file() { echo a; }
                    lock() { :; }
                    log() { :; }
                    has_provider() { return 0; }
                    mihomo_up() { return 0; }
                    state_set() { echo "$1=$2"; }
                    refresh_once() { echo "TRY ${'$'}PROVIDER"; reason=offline; status=401; [ "$fail" != both ] && [ "${'$'}PROVIDER" != "$fail" ]; }
                    api() { printf '{"proxies":[{"name":"%s"}]}' "$2"; }
                    bench() { echo BENCH; provider_nodes | jq -e '.proxies | length == 2'; }
                    $nodes
                    $logic
                    cmd_daily
                """.trimIndent()
                val (code, out) = runTestShell(shell)
                assertEquals(out, 2, out.lines().count { it.startsWith("TRY") })
                assertEquals(out, fail != "both", code == 0)
                assertEquals(out, fail != "none", "offline" in out)
                assertEquals(out, if (fail == "both") 0 else 1, out.lines().count { it == "BENCH" })
            }
        } finally { dir.deleteRecursively() }
    }
}
