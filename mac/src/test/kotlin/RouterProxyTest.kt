package com.xkeen.android.data.remote

import java.io.IOException
import java.net.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals

/** Emulate a broken SOCKS setting for the local fixture only. */
internal fun <T> withBrokenSocks(port: Int, block: () -> T): T {
    val old = ProxySelector.getDefault()
    val requests = AtomicInteger()
    ProxySelector.setDefault(object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            if (uri.scheme == "socket" && uri.host == "127.0.0.1" && uri.port == port) {
                requests.incrementAndGet()
                return listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 0)))
            }
            return old?.select(uri) ?: listOf(Proxy.NO_PROXY)
        }
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    })
    try {
        return block().also { assertEquals("Router connection used SOCKS", 0, requests.get()) }
    } finally {
        ProxySelector.setDefault(old)
    }
}
