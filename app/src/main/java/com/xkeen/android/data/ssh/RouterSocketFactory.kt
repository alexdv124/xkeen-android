package com.xkeen.android.data.ssh

import com.jcraft.jsch.SocketFactory
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

// Only explicit router LAN addresses. Leave DNS names and remote hosts to JSch.
internal fun isRouterLanIp(host: String): Boolean {
    val parts = host.split('.').map { it.toIntOrNull() ?: return false }
    return parts.size == 4 && parts.all { it in 0..255 } && parts.joinToString(".") == host &&
        (parts[0] == 10 || parts[0] == 192 && parts[1] == 168 ||
            parts[0] == 172 && parts[1] in 16..31 || host == "127.0.0.1")
}

internal class RouterSocketFactory(private val timeoutMs: Int) : SocketFactory {
    override fun createSocket(host: String, port: Int): Socket {
        val socket = Socket(Proxy.NO_PROXY)
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    override fun getInputStream(socket: Socket) = socket.getInputStream()
    override fun getOutputStream(socket: Socket) = socket.getOutputStream()
}
