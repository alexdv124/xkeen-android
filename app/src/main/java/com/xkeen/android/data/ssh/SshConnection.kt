package com.xkeen.android.data.ssh

/** Router transport, also used to exercise config deployment without a live router. */
interface SshConnection {
    suspend fun exec(cmd: String, timeout: Int = 15000): SshResult
    suspend fun readFile(path: String): String
    suspend fun writeFileB64(path: String, content: String)
}

/** Receiving an SSH banner alone does not confirm access to the Entware shell. */
suspend fun SshConnection.checkShell() {
    val result = exec("echo xkeen-ok", timeout = 6000)
    check(result.exitCode == 0 && result.stdout.lineSequence().any { it.trim() == "xkeen-ok" }) {
        "Проверьте порт SSH Entware и доступ к командной оболочке."
    }
}

/** Check only while a UI owns this session. A transient failure gets a second attempt. */
suspend fun SshConnection.awaitConnectionLoss(intervalMs: Long = 15000L, retryMs: Long = 3000L) {
    var failed = false
    while (true) {
        kotlinx.coroutines.delay(if (failed) retryMs else intervalMs)
        try {
            checkShell()
            failed = false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            if (failed) return
            failed = true
        }
    }
}

fun Exception.connectionMessage(): String {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(8).toList()
    val detail = causes.joinToString(" ") { it.message.orEmpty() }
    return when {
        "Auth fail" in detail -> "Проверьте логин и пароль Entware."
        "refused" in detail.lowercase() -> "SSH отклонён. Проверьте порт и запуск Entware."
        causes.any { it is java.net.UnknownHostException } -> "Не найден адрес роутера."
        "timeout" in detail.lowercase() || "timed out" in detail.lowercase() ->
            "Роутер не ответил. Проверьте сеть и порт SSH."
        causes.any { it is java.net.SocketException } -> "Нет связи. Проверьте сеть и адрес роутера."
        else -> message ?: "Не удалось подключиться к роутеру."
    }
}
