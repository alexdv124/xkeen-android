package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import java.security.MessageDigest

/** The lock, comparison, install, reload and rollback live in one remote shell.
 * No lock is left dependent on a phone-side coroutine remaining alive. */
internal object MihomoConfigTransaction {
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun command(path: String, original: String?, staged: String, backup: String,
                controller: MihomoApi.Controller?, checkProvider: Boolean = false, dual: Boolean = false, excludeRussia: Boolean = false): String {
        val helpers = requireNotNull(javaClass.getResourceAsStream("/xk-config-lock.sh"))
            .bufferedReader().use { it.readText() }
        val hash = original?.let {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
        }
        val reload = if (controller == null) "return 0" else {
            val body = kotlinx.serialization.json.buildJsonObject {
                put("path", kotlinx.serialization.json.JsonPrimitive(path))
            }.toString()
            val auth = if (controller.secret.isBlank()) "" else
                " -H ${shellQuote("Authorization: Bearer ${controller.secret}")}"
            "code=\$(curl -sS --noproxy '*' -m 20 -o /dev/null -w '%{http_code}' -X PUT$auth " +
                "-H 'Content-Type: application/json' --data ${shellQuote(body)} " +
                "${shellQuote("http://${controller.base}/configs?force=true")}); " +
                "case \"\$code\" in 2??) return 0;; *) return 1;; esac"
        }
        // Verify every configured source. Recovery must work without a provider in the old config.
        val verify = if (!checkProvider || controller == null) ":" else {
            val auth = if (controller.secret.isBlank()) "" else
                " -H ${shellQuote("Authorization: Bearer ${controller.secret}")}"
            SubscriptionNames.providers(dual).mapIndexed { index, provider ->
                val url = shellQuote("http://${controller.base}/providers/proxies/$provider")
                val prefix = if (dual) " and all(.proxies[]; .name | startswith(\"[${index + 1}] \"))" else ""
                val slot = index + 1
                // Entware jq is built --without-oniguruma: use only its JSON primitives.
                // Pass a compact array of names to the same yq v4 required by xk-sub.sh.
                val names = "select((.proxies | type == \"array\") and (.proxies | length > 0) " +
                    "and all(.proxies[]; .name | type == \"string\" and length > 0)$prefix) | [.proxies[].name]"
                val load = "xk_names=\$(curl -fsS --noproxy '*' -m 15$auth $url | jq -ce '$names') || " +
                    "{ echo XK_PROVIDER_$slot; return 1; }"
                if (!excludeRussia) load else {
                    val pattern = shellQuote(RussianNodes.PATTERN)
                    load + "\n" +
                        "xk_match=\$(printf '%s\\n' \"\$xk_names\" | XK_RU=$pattern " +
                        "yq -p=json -r '[.[] | test(strenv(XK_RU))] | any' -) || " +
                        "{ echo XK_FILTER_CHECK; return 1; }\n" +
                        "case \"\$xk_match\" in false) :;; true) echo XK_FILTER_$slot; return 1;; " +
                        "*) echo XK_FILTER_CHECK; return 1;; esac"
                }
            }.joinToString("\n")
        }
        val compare = if (hash == null) "[ ! -e \"\$cfg\" ]" else
            "[ \"\$(sha256sum \"\$cfg\" | cut -d' ' -f1)\" = '$hash' ]"
        val save = if (original == null) ":" else "cp -p \"\$cfg\" \"\$backup\""
        val restore = if (original == null) "rm -f \"\$cfg\"" else
            "cp -p \"\$backup\" \"\$staged.rollback\" && mv \"\$staged.rollback\" \"\$cfg\""
        return "# XK_CONFIG_TRANSACTION\n" + helpers + "\n" + """
            cfg=${shellQuote(path)}
            staged=${shellQuote(staged)}
            backup=${shellQuote(backup)}
            xk_reload() { $reload; }
            xk_verify() { $verify; }
            xk_restore() { $restore && xk_reload; }
            xk_config_lock || { echo XK_BUSY; exit 1; }
            $compare || { echo XK_CONFLICT; exit 1; }
            $save || { echo XK_BACKUP_FAILED; exit 1; }
            # A signal after an uncertain move must restore the previous file too.
            trap 'xk_restore; exit 1' HUP INT TERM
            if mv "${'$'}staged" "${'$'}cfg" && xk_reload && xk_verify; then
                trap 'exit 1' HUP INT TERM
                echo XK_APPLIED
            elif xk_restore; then
                echo XK_ROLLED_BACK
                exit 1
            else
                echo XK_ROLLBACK_FAILED
                exit 1
            fi
        """.trimIndent()
    }

    suspend fun install(ssh: SshConnection, path: String, original: String?, staged: String,
                        backup: String, controller: MihomoApi.Controller?, checkProvider: Boolean = false, dual: Boolean = false, excludeRussia: Boolean = false): Pair<Boolean, String> {
        val result = ssh.exec(command(path, original, staged, backup, controller, checkProvider, dual, excludeRussia), timeout = 120000)
        val markers = result.stdout.lines().map { it.trim() }
        return when {
            result.exitCode == 0 && "XK_APPLIED" in markers -> true to "Применено"
            "XK_BUSY" in markers -> false to "Конфиг занят другой операцией. Повторите действие"
            "XK_CONFLICT" in markers -> false to "Конфиг изменился во время операции. Повторите действие"
            "XK_BACKUP_FAILED" in markers -> false to "Не удалось сохранить резервную копию; конфиг не изменён"
            "XK_ROLLED_BACK" in markers -> {
                val cause = when {
                    "XK_FILTER_CHECK" in markers -> "Не удалось проверить фильтр России. Проверьте yq версии 4 на роутере."
                    "XK_FILTER_1" in markers -> "В подписке №1 остались серверы России."
                    "XK_FILTER_2" in markers -> "В подписке №2 остались серверы России."
                    "XK_PROVIDER_1" in markers -> "Не удалось подтвердить список серверов подписки №1."
                    "XK_PROVIDER_2" in markers -> "Не удалось подтвердить список серверов подписки №2."
                    else -> "Не удалось применить конфиг."
                }
                false to "$cause Прежний конфиг восстановлен"
            }
            else -> false to "Не удалось подтвердить применение или откат. Резервная копия: $backup"
        }
    }
}
