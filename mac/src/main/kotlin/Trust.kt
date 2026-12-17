package com.xkeen.mac

import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.domain.model.RouterProfile

/** A failed handshake. Only an independently supplied fingerprint can authorise a new binding. */
internal class KeyMismatch(
    val profileId: Long,
    val expected: String,
    val received: String,
    val legacy: Boolean,
    val algorithm: String,
    label: String
) : IllegalStateException("SSH-ключ для $label не совпадает. Подключение остановлено до отправки пароля.") {
    fun matches(input: String): Boolean = input.trim().removePrefix("SHA256:").removeSuffix("=") ==
        received.removePrefix("SHA256:")
}

internal class Trust(
    private val folder: Path = Path.of(System.getProperty("user.home"), "Library/Application Support/XKeen/Hosts"),
    private val approve: (String, String) -> Boolean = ::ask
) {
    fun forProfile(profile: RouterProfile, profiles: Profiles): HostKeyRepository =
        object : HostKeyRepository by JSch().hostKeyRepository {
            override fun check(host: String, key: ByteArray): Int {
                val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(key))
                val label = "«${profile.alias}» (${profile.host}:${profile.port})"
                val saved = profiles.fingerprint(profile)
                val expected = if (saved == null) {
                    val legacy = folder.resolve(sha256Hex(host))
                    if (Files.notExists(legacy)) null else Files.readString(legacy).trim()
                } else saved.ifEmpty { null }
                if (expected != null) {
                    if (expected != fingerprint) {
                        val algorithm = runCatching { com.jcraft.jsch.HostKey(host, key).type }.getOrDefault("SSH")
                        throw KeyMismatch(profile.id, expected, fingerprint, saved == null, algorithm, label)
                    }
                } else {
                    check(approve(label, fingerprint)) { "Подключение отменено" }
                }
                if (saved != fingerprint) profiles.bind(profile, fingerprint)
                return HostKeyRepository.OK
            }
        }

    companion object {
        private fun ask(host: String, fingerprint: String): Boolean {
            var approved = false
            SwingUtilities.invokeAndWait {
                val options = arrayOf("Отмена", "Доверять")
                approved = JOptionPane.showOptionDialog(null,
                    "Первое подключение к $host\nСверьте отпечаток SSH-ключа роутера.\n\n$fingerprint",
                    "XKeen · Проверка роутера", JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE,
                    null, options, options.first()) == 1
            }
            return approved
        }
    }
}
