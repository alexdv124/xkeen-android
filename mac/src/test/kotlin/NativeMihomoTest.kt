package com.xkeen.android.data.remote

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only loopback providers, probes and controller. No SSH, router or public service. */
class NativeMihomoTest {
    @Test fun dualFeedsOnLocalCore() = testFeeds(false)
    @Test fun excludesRussiaOnBothLocalFeeds() = testFeeds(true)

    private fun testFeeds(filter: Boolean) {
        val bin = System.getenv("MIHOMO_TEST_BINARY").orEmpty()
        assumeTrue("Set MIHOMO_TEST_BINARY and add yq and jq to PATH", bin.isNotEmpty())
        val dir = Files.createTempDirectory("dual-core").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path == "/test") exchange.sendResponseHeaders(204, -1)
            else {
                val extra = if (filter) listOf("🇷🇺 1", "Russia 2", "RU03", "РОССИЯ").joinToString("") {
                    "  - {name: '$it', type: direct}\n"
                } else ""
                val bytes = "proxies:\n  - {name: Same, type: direct}\n$extra".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        server.start()
        val ctl = ServerSocket(0).use { "127.0.0.1:${it.localPort}" }
        val bench = ServerSocket(0).use { it.localPort }
        val cfg = File(dir, "config.yaml")
        val raw = """
            find-process-mode: off
            external-controller: $ctl
            proxy-groups:
              - {name: PROXY, type: select, proxies: [DIRECT]}
            rules: [ "MATCH,PROXY" ]
        """.trimIndent()
        cfg.writeText(MihomoConfigEditor().enableSubscription(raw, "$base/one#6M:12345", "$base/two")
            .let { if (filter) MihomoConfigEditor().setRussiaFilter(it, true) else it }
            .replace(SubscriptionNames.TEST_URL, "$base/test").replace("port: 17899", "port: $bench"))
        val log = File(dir, "log")
        val core = ProcessBuilder(bin, "-d", dir.path).redirectErrorStream(true).redirectOutput(log).start()
        try {
            val script = scriptResource("xk-sub.sh")
            val functions = script.substring(script.indexOf("api()"), script.indexOf("state_get()"))
            val dispatch = script.substring(script.indexOf("SOURCE_FILE="), script.lastIndexOf("case \"$1\" in"))
            val check = """
                CFG_DIR='$dir'; CFG='$cfg'; CTRL='$ctl'; XK_DIR='$dir'
                $functions
                $dispatch
                [ "@PROVIDERS" = "xk-sub xk-sub-2" ] || exit 2
                for i in 1 2 3 4 5 6 7 8 9 10; do
                    out="@{dollar}(provider_nodes 2>/dev/null)"
                    echo "@out" | jq -e '[.proxies[].name] == ["[1] Same","[2] Same"]' >/dev/null && break
                    sleep 0.25
                done
                echo "@out" | jq -e '[.proxies[].name] == ["[1] Same","[2] Same"]' || exit 3
                for group in SUB-ALL SUB-GEO SUB-BEST SUB-BENCH; do
                    api GET "/proxies/@group" | jq -e '(.all | sort) == ["[1] Same","[2] Same"]' || exit 4
                done
            """.trimIndent().replace("@{dollar}", "$").replace("@", "$")
            val result = runTestShell(check)
            assertEquals(log.readText().takeLast(1200) + result.second, 0, result.first)
        } finally {
            core.destroy()
            if (!core.waitFor(2, TimeUnit.SECONDS)) core.destroyForcibly()
            server.stop(0)
            dir.deleteRecursively()
        }
    }
}
