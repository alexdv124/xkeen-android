package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.SshResult
import com.xkeen.android.domain.model.ProxyCore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DashboardSetupTest {
    private class Router : SshConnection {
        var requests = 0
        var outbounds = """{"outbounds":[]}"""
        override suspend fun exec(cmd: String, timeout: Int): SshResult {
            requests++
            return when {
                cmd.startsWith("which xkeen") -> SshResult("/opt/bin/xkeen", "", 0)
                cmd.startsWith("ls ") -> SshResult(Paths.OUTBOUNDS, "", 0)
                else -> SshResult("", "", 1)
            }
        }
        override suspend fun readFile(path: String): String {
            requests++
            return outbounds
        }
        override suspend fun writeFileB64(path: String, content: String) = error("Unexpected write")
    }

    @Test fun neverInspectXrayWhenMihomoIsActiveOrCoreIsUnknown() = runBlocking {
        val router = Router()
        val remote = XrayConfigRemote(router)
        assertNull(remote.checkSetupState(ProxyCore.MIHOMO))
        assertNull(remote.checkSetupState(ProxyCore.UNKNOWN))
        assertEquals(0, router.requests)
    }

    @Test fun setupAppliesOnlyToEmptyXrayAndDoesNotFollowCoreSwitch() = runBlocking {
        val router = Router()
        val remote = XrayConfigRemote(router)
        assertTrue(remote.checkSetupState(ProxyCore.XRAY)!!.needsSetup)
        assertNull(remote.checkSetupState(ProxyCore.MIHOMO))
        router.outbounds = """{"outbounds":[{"tag":"proxy-test","protocol":"vless","settings":{"vnext":[{"address":"example.org","port":443}]}}]}"""
        assertFalse(remote.checkSetupState(ProxyCore.XRAY)!!.needsSetup)
    }
}
