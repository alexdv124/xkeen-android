package com.xkeen.mac

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.xkeen.android.data.remote.SubscriptionNames
import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.SshResult
import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.domain.model.ProxyCore
import com.xkeen.android.ui.proxies.ScriptUpdateCard
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ScriptUpdateCardTest {
    @get:Rule val ui = createComposeRule()

    @Test fun onlyClickInstallsAndSuccessfulUpdateRemovesOffer() {
        val ssh = object : SshConnection {
            var uploads = 0
            var updated = false
            var digest = "d856d1dcef3cbe99e4f7a132de90bf13d3252f1ae1a92f606da53781f62cb81b"
            val helper = sha256Hex(javaClass.getResourceAsStream("/xk-config-lock.sh")!!.bufferedReader().use { it.readText() })
            override suspend fun readFile(path: String) = error("Unexpected read")
            override suspend fun writeFileB64(path: String, content: String) {
                assertTrue(path.startsWith(SubscriptionNames.SCRIPT + "."))
                assertTrue("www.google.com/generate_204" in content)
                uploads++
                digest = sha256Hex(content)
            }
            override suspend fun exec(cmd: String, timeout: Int) = SshResult(when {
                cmd.startsWith("grep -Fq") -> "$digest\n$helper"
                cmd.startsWith("xkeen -status") -> "mihomo"
                cmd.startsWith("XK_CONFIG_LOCK=") -> { updated = true; "UPDATED" }
                else -> ""
            }, "", 0)
        }
        ui.setContent { ScriptUpdateCard(ssh, ProxyCore.MIHOMO, busy = false) }
        val label = "Обновить скрипты роутера"
        ui.waitUntil(5000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, ssh.uploads)
        assertFalse(ssh.updated)
        ui.onNodeWithText(label).performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Скрипты обновлены.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(label).assertDoesNotExist()
        assertEquals(1, ssh.uploads)
        assertTrue(ssh.updated)
    }
}
