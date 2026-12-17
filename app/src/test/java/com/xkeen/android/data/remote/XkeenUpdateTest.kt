package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.SshConnection
import com.xkeen.android.data.ssh.SshResult
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class XkeenUpdateTest {
    @get:Rule val temp = TemporaryFolder()
    private val remote = UpdatesRemote(object : SshConnection {
        override suspend fun readFile(path: String): String = error("offline")
        override suspend fun writeFileB64(path: String, content: String) = error("offline")
        override suspend fun exec(cmd: String, timeout: Int): SshResult = error("offline")
    })

    @Test fun onlyLegacyXkeenUsesCompatibilityShell() {
        for (v in listOf("2.2", "2.10", "1.9", "")) {
            assertEquals("xkeen -uk auto </dev/null 2>&1", remote.updateCommand("-uk", v))
        }
        assertEquals("xkeen -um auto </dev/null 2>&1", remote.updateCommand("-um", "2.1"))
    }

    // Exercise the full quoted SSH command locally. The fixture uses 2.1's tar
    // arguments and execs the new launcher exactly as in the real -uk branch.
    private fun runUpdate(fault: String = "", legacy: Boolean = false): Pair<Int, String> {
        val root = temp.newFolder()
        val app = File(root, "xkeen")
        val original = """
            #!/bin/sh
            [ "$1" = -uk ] && [ "$2" = auto ] || exit 22
            install_dir=$(dirname "$0")
            tmp_ram=${'$'}install_dir
            archive=${'$'}tmp_ram/xkeen.tar.gz
            stage_dir=${'$'}install_dir/.xkeen.stage.$$
            mkdir "${'$'}stage_dir" || exit 1
            tar -tzf "${'$'}archive" >/dev/null || exit 1
            tar -xzf "${'$'}archive" -C "${'$'}stage_dir" xkeen _xkeen || exit 1
            mv "${'$'}stage_dir/xkeen" "$0" || exit 1
            exec sh "$0" -uk_post_update auto
        """.trimIndent()
        app.writeText(original)
        check(app.setExecutable(true))
        File(root, "tar").apply {
            writeText("""
                #!/bin/sh
                if [ "$1" = -xzf ]; then
                    if [ "$6" = _xkeen ]; then echo "tar: _xkeen: not found in archive" >&2; exit 1; fi
                    if [ "${'$'}FAULT" = extract ]; then exit 1; fi
                fi
                exec /usr/bin/tar "$@"
            """.trimIndent())
            check(setExecutable(true))
        }
        val command = if (legacy) "xkeen -uk auto </dev/null 2>&1"
            else remote.updateCommand("-uk", "2.1").replace("/opt/sbin/xkeen", "./xkeen")
        val setup = """
            set -e
            mkdir -p kit/_xkeen/01_info kit/_xkeen/02_install
            cd kit
            echo '[ "$1" = -uk_post_update ] && [ "$2" = auto ] && echo updated' > xkeen
            echo ok > _xkeen/import.sh
            echo version > _xkeen/01_info/01_info_variable.sh
            echo installer > _xkeen/02_install/03_install_xkeen.sh
            case "${'$'}FAULT" in
                incomplete) rm _xkeen/import.sh ;;
                extra) echo unexpected > other ;;
                link) ln -s import.sh _xkeen/link ;;
            esac
            # List only files, with no directory headers.
            find . ! -type d | sed 's|^./||' > ../members
            /usr/bin/tar -czf ../xkeen.tar.gz -T ../members
            cd ..
            if [ "${'$'}FAULT" = broken ]; then echo bad > xkeen.tar.gz; fi
        """.trimIndent()
        val pb = ProcessBuilder("sh", "-c", setup + "\n" + command).directory(root).redirectErrorStream(true)
        pb.environment().apply {
            put("PATH", "${root.absolutePath}:/usr/bin:/bin")
            put("FAULT", fault)
            put("COPYFILE_DISABLE", "1")
        }
        val process = pb.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        if (legacy || fault.isNotEmpty()) assertEquals(original, app.readText())
        return code to output
    }

    @Test fun archiveWithoutDirectoryEntryInstallsAndRunsPostUpdate() {
        val old = runUpdate(legacy = true)
        assertEquals(1, old.first)
        assertTrue(old.second, old.second.contains("_xkeen: not found in archive"))
        val result = runUpdate()
        assertEquals(result.second, 0, result.first)
        assertEquals("updated", result.second.trim())
    }

    @Test fun failedOrUnexpectedArchiveNeverReplacesLauncher() {
        for (fault in listOf("broken", "extract", "incomplete", "extra", "link")) {
            val result = runUpdate(fault)
            assertEquals("$fault ${result.second}", 1, result.first)
            assertFalse(result.second.contains("updated"))
        }
    }
}
