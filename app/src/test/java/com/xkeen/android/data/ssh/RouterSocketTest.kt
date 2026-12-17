package com.xkeen.android.data.ssh

import org.junit.Assert.*
import org.junit.Test

class RouterSocketTest {
    @Test fun onlyLocalIPv4LiteralsUseDirectSockets() {
        for (host in listOf("192.168.1.1", "192.168.90.1", "10.1.2.3", "172.16.0.1", "172.31.255.254", "127.0.0.1"))
            assertTrue(host, isRouterLanIp(host))
        for (host in listOf("172.15.0.1", "172.32.0.1", "192.169.1.1", "10.0.0.256", "10.0.0.1.example", "10.0.0.01", "router.local", "203.0.113.1", "::1", ""))
            assertFalse(host, isRouterLanIp(host))
    }
}
