package com.xkeen.android.data.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.xkeen.android.domain.model.RouterProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.NonCancellable
import java.util.Base64
import java.util.UUID
import java.security.MessageDigest

class SshClient(
    private val profile: RouterProfile,
    private val hostKeys: com.jcraft.jsch.HostKeyRepository? = null
) : SshConnection {
    @Volatile private var session: Session? = null
    @Volatile private var closed = false
    private val mutex = Mutex()
    private val writeMutex = Mutex()

    private fun connect() {
        val s = session
        if (s != null && s.isConnected) {
            try {
                s.sendKeepAliveMsg()
                return
            } catch (_: Exception) {
                runCatching { s.disconnect() }
                session = null
            }
        }

        val jsch = JSch()
        if (hostKeys != null) jsch.setHostKeyRepository(hostKeys)
        val newSession = jsch.getSession(profile.username, profile.host, profile.port).apply {
            if (isRouterLanIp(profile.host)) setSocketFactory(RouterSocketFactory(10000))
            setPassword(profile.password)
            setConfig("StrictHostKeyChecking", if (hostKeys == null) "no" else "yes")
            setConfig("PreferredAuthentications", "password,keyboard-interactive")
            setServerAliveInterval(30000)
            connect(10000)
        }
        if (closed) { newSession.disconnect(); error("SSH-соединение закрыто") }
        session = newSession
        if (closed) { close(); error("SSH-соединение закрыто") }
    }

    /** Opens an exec channel; a session the router silently dropped is replaced once. */
    private fun openExecChannel(): ChannelExec {
        connect()
        return try {
            (session ?: throw IllegalStateException("SSH not connected")).openChannel("exec") as ChannelExec
        } catch (e: JSchException) {
            runCatching { session?.disconnect() }
            session = null
            connect()
            (session ?: throw IllegalStateException("SSH not connected")).openChannel("exec") as ChannelExec
        }
    }

    override suspend fun exec(cmd: String, timeout: Int): SshResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (closed) throw IllegalStateException("SSH-соединение закрыто")
            val channel = openExecChannel()
            try {
                channel.setCommand(cmd)
                channel.inputStream = null

                val stdout = ByteArrayOutputStream()
                val stderr = ByteArrayOutputStream()
                channel.outputStream = stdout
                channel.setErrStream(stderr)

                channel.connect(timeout)

                val startTime = System.currentTimeMillis()
                while (!channel.isClosed && System.currentTimeMillis() - startTime < timeout) {
                    delay(100)
                }

                val out = stdout.toString(Charsets.UTF_8.name())
                val err = stderr.toString(Charsets.UTF_8.name())
                // Capture the exit status before disconnecting. JSch returns -1 until the
                // channel has actually closed, so a command that timed out (loop exited on
                // the deadline, not on close) reports -1 = "unknown" rather than a fake 0.
                val code = if (channel.isClosed) channel.exitStatus else -1

                SshResult(out, err, code)
            } finally { channel.disconnect() }
        }
    }

    override suspend fun readFile(path: String): String {
        return checkedFileContents(path, exec("cat ${shellQuote(path)}"))
    }

    override suspend fun writeFileB64(path: String, content: String): Unit = writeMutex.withLock {
        uploadVerified(path, content) { command -> exec(command) }
    }

    /** Disconnects for good: later calls fail instead of silently reconnecting. */
    fun close() {
        closed = true
        session?.disconnect()
        session = null
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

data class SshResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int = -1
)

internal fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

/** Verify the complete payload before replacing the destination, even after a silent short write. */
internal suspend fun uploadVerified(path: String, content: String, run: suspend (String) -> SshResult) {
    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    val id = UUID.randomUUID()
    val encoded = "/tmp/_panel_$id.b64"
    val staged = quote("$path.$id.tmp")
    val bytes = content.toByteArray()
    suspend fun checked(command: String) {
        check(run(command).exitCode == 0) { "Передача файла прервана или не совпала контрольная сумма" }
    }
    try {
        checked("umask 077; : > $encoded")
        for (chunk in Base64.getEncoder().encodeToString(bytes).chunked(4000)) {
            checked("printf '%s' '$chunk' >> $encoded")
        }
        checked("umask 077; base64 -d < $encoded > $staged && " +
            "[ \"\$(wc -c < $staged)\" -eq ${bytes.size} ] && " +
            "[ \"\$(sha256sum $staged | cut -d' ' -f1)\" = '${sha256Hex(content)}' ] && " +
            "mv $staged ${quote(path)}")
    } finally {
        withContext(NonCancellable) { runCatching { run("rm -f $encoded $staged") } }
    }
}
