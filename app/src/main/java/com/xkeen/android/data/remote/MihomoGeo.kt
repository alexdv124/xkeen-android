package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection

/** Prefer the local XKeen databases on a fresh install. Never overwrite an existing
 * Mihomo database or change an explicitly chosen format. Publish only complete copies. */
internal object MihomoGeo {
    fun command(directory: String, mode: Boolean?): String = """
        set -e
        cd ${MihomoConfigTransaction.shellQuote(directory)}
        seed_geo() {
            src="/opt/etc/xray/dat/${'$'}{1}_v2fly.dat"
            dst="${'$'}1.dat"
            [ -s "${'$'}src" ] || return 0
            [ ! -e "${'$'}dst" ] && [ ! -L "${'$'}dst" ] || return 0
            tmp=$(mktemp "./.xk-geo.XXXXXX")
            trap 'rm -f "${'$'}tmp"' EXIT
            cp "${'$'}src" "${'$'}tmp"
            if ln "${'$'}tmp" "${'$'}dst"; then
                sha256sum "${'$'}dst" | cut -d' ' -f1 > "${'$'}tmp.hash"
                mv -f "${'$'}tmp.hash" ".xkeen-${'$'}dst.sha256"
            else
                test -s "${'$'}dst"
            fi
            rm -f "${'$'}tmp"
            trap - EXIT
        }
        [ -s GeoSite.dat ] || [ -s GeoSite.DAT ] || seed_geo geosite
        mode=${mode ?: "auto"}
        if [ "${'$'}mode" = true ] || { [ "${'$'}mode" = auto ] && [ ! -s Country.mmdb ] && [ ! -s country.mmdb ]; }; then
            [ -s GeoIP.dat ] || seed_geo geoip
            if [ -s geoip.dat ] || [ -s GeoIP.dat ]; then echo DAT; fi
        fi
    """.trimIndent()

    suspend fun prepare(ssh: SshConnection, mode: Boolean?, newPath: String = ""): Boolean {
        val path = RouterCommands(ssh).findMihomoConfigPath().ifBlank { newPath }
        require(path.isNotBlank()) { "Конфиг Mihomo не найден" }
        val result = ssh.exec(command(path.substringBeforeLast('/'), mode), timeout = 60000)
        check(result.exitCode == 0) { "Не удалось подготовить геобазы Mihomo. Проверьте свободное место на флешке" }
        return "DAT" in result.stdout.lines()
    }
}
