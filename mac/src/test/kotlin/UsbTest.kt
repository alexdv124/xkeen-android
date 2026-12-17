package com.xkeen.android.data.remote

import org.apache.sshd.server.SshServer
import org.apache.sshd.server.command.AbstractCommandSupport
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import java.nio.file.Path
import java.nio.file.AccessDeniedException
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class UsbTest {
    @Test fun bundlesAndPassword() {
        val first = UsbBundle.bundled(UsbMode.CLEAN,false,false,"only-for-tests")
        val second = UsbBundle.bundled(UsbMode.CLEAN,false,false,"only-for-tests")
        assertNotEquals(first.hash,second.hash)
        assertTrue(first.bytes > 1000000)
        assertThrows(IllegalArgumentException::class.java) {
            UsbBundle.bundled(UsbMode.CLEAN,false,false,"too-short")
        }
        val profiles = mutableSetOf<String>()
        for (auto in listOf(true,false)) for (list in listOf(true,false)) {
            val kit = UsbBundle.bundled(UsbMode.SIMPLE, auto,list,"")
            profiles += kit.hash
            assertThrows(IllegalArgumentException::class.java) { UsbBundle.inspect(kit.source,UsbMode.RESTORE) }
        }
        assertEquals(4, profiles.size)
    }

    @Test fun rejectsTraversalCorruptionAndWrongArchitecture() {
        val kit = UsbBundle.bundled(UsbMode.SIMPLE,false,false,"")
        val raw = java.util.zip.GZIPInputStream(kit.source.open()).use { it.readBytes() }
        val unsafe = raw.copyOf()
        "../x/".toByteArray().copyInto(unsafe)
        for (i in 148..155) unsafe[i] = 32
        val sum = (0..511).sumOf { (unsafe[it].toInt() and 255).toLong() }
        (sum.toString(8).padStart(6,'0') + "\u0000 ").toByteArray().copyInto(unsafe,148)
        fun packed(data: ByteArray): UsbSource {
            val out = java.io.ByteArrayOutputStream()
            java.util.zip.GZIPOutputStream(out).use { it.write(data) }
            return UsbSource("test") { out.toByteArray().inputStream() }
        }
        assertThrows(IllegalArgumentException::class.java) { UsbBundle.inspect(packed(unsafe),UsbMode.SIMPLE) }
        val wrong = raw.copyOf()
        for (i in 0 until wrong.size-20 step 512) {
            if (wrong[i].toInt()==127 && wrong[i+1].toInt()==69) wrong[i+18]=62
        }
        assertThrows(IllegalArgumentException::class.java) { UsbBundle.inspect(packed(wrong),UsbMode.SIMPLE) }
        val bad = kit.source.open().readBytes()
        bad[bad.size-8] = (bad[bad.size-8].toInt() xor 1).toByte()
        assertThrows(java.io.IOException::class.java) {
            UsbBundle.inspect(UsbSource("bad") { bad.inputStream() }, UsbMode.SIMPLE)
        }
    }

    @Test fun localArchiveIfRequested() {
        val f = System.getenv("XKEEN_CHECK_ARCHIVE")?.let(::File) ?: return
        val kit = UsbBundle.inspect(UsbSource("backup") { f.inputStream() }, UsbMode.RESTORE)
        assertEquals(f.length(), kit.bytes)
        assertTrue(File(f.path+".sha256").readText().startsWith(kit.hash))
    }

    @Test fun sftpHopperDsl() = sftpStagesVerifiesAndNeverOverwrites(UsbModel.DSL)

    @Test fun sftpHopper4GPlus() = sftpStagesVerifiesAndNeverOverwrites(UsbModel.LTE)

    @Test fun sftpOnlyAssignedMountIsReadable() =
        sftpStagesVerifiesAndNeverOverwrites(UsbModel.LTE, "/tmp/mnt", true)

    @Test fun sftpListsMountsWithoutAccessToRoot() =
        sftpStagesVerifiesAndNeverOverwrites(UsbModel.DSL, "/tmp/mnt")

    private fun sftpStagesVerifiesAndNeverOverwrites(expected: UsbModel, parent: String = "", restricted: Boolean = false) {
        val root = Files.createTempDirectory("usb-test").toFile()
        val folder = if (parent.isEmpty()) root else File(root, parent.drop(1)).apply { mkdirs() }
        val dest = File(folder,"ENTWARE").apply { mkdir() }
        val old = File(folder,"ACTIVE").apply { mkdir() }
        File(old,"old").writeText("keep")
        Files.createSymbolicLink(File(folder,"shortcut").toPath(),dest.toPath())
        val server = SshServer.setUpDefaultServer()
        var model = expected.code
        var auth = 0
        server.host = "127.0.0.1"
        server.port = 0
        server.fileSystemFactory = VirtualFileSystemFactory(root.toPath())
        val fs = object : SftpFileSystemAccessor {
            override fun resolveLocalFilePath(subsystem: SftpSubsystemProxy, base: Path, remote: String): Path {
                if (remote == "." && restricted) return base.resolve("$parent/ENTWARE")
                if (parent.isNotEmpty() && (remote == "/" || (restricted && remote == parent))) {
                    throw AccessDeniedException(remote)
                }
                return super.resolveLocalFilePath(subsystem, base, remote)
            }
        }
        server.subsystemFactories = listOf(SftpSubsystemFactory.Builder().withFileSystemAccessor(fs).build())
        server.keyPairProvider = SimpleGeneratorHostKeyProvider()
        server.setPasswordAuthenticator { user,pass,_ -> auth++; user == "fixture" && pass == "test" }
        server.setCommandFactory { _,cmd -> object: AbstractCommandSupport(cmd,null) {
            override fun run() {
                if (cmd == "show version") outputStream.write("model: $model".toByteArray())
                outputStream.flush()
                onExit(0)
            }
        } }
        try {
            server.start()
            val router = UsbRouter(server.host, server.port, "fixture")
            val key = withBrokenSocks(server.port) { router.fingerprint() }
            assertTrue(key.startsWith("SHA256:"))
            assertEquals(0,auth)
            assertThrows(IllegalStateException::class.java) { router.access("wrong","test") { it.scan(expected) } }
            assertEquals(0,auth)
            val kit = UsbBundle.bundled(UsbMode.SIMPLE,true,false,"")
            router.access(key,"test") { disk ->
                val scan = disk.scan(expected)
                assertTrue(scan.detected)
                val volume = scan.disks.single()
                assertEquals("ENTWARE",volume.name)
                assertEquals("$parent/ENTWARE",volume.path)
                model = "KN-3610"
                assertThrows(IllegalStateException::class.java) { disk.upload(scan,volume,kit) {} }
                assertThrows(IllegalStateException::class.java) { disk.scan(expected) }
                model = UsbModel.entries.single { it != expected }.code
                assertThrows(IllegalStateException::class.java) { disk.upload(scan,volume,kit) {} }
                model = ""
                assertFalse(disk.scan(expected).detected)
                assertThrows(IllegalStateException::class.java) { disk.upload(scan,volume,kit) {} }
                assertTrue(dest.list()!!.isEmpty())
                model = expected.code
                assertThrows(IllegalStateException::class.java) { disk.upload(scan,volume,kit.copy(hash="bad")) {} }
                assertTrue(dest.list()!!.isEmpty())
                assertThrows(IllegalStateException::class.java) {
                    val retry = disk.scan(expected)
                    disk.upload(retry,retry.disks.single(),kit) { if (it > 15) error("interrupted") }
                }
                assertTrue(dest.list()!!.isEmpty())
                val refreshed = disk.scan(expected)
                val target = refreshed.disks.single()
                disk.upload(refreshed,target,kit) {}
                val result = File(dest,"install/xkeen-usb.tar.gz")
                assertEquals(kit.hash,MessageDigest.getInstance("SHA-256").digest(result.readBytes()).usbHex())
                File(dest,"empty-subdirectory").mkdir()
                assertTrue(disk.scan(expected).disks.isEmpty())
                assertThrows(IllegalStateException::class.java) { disk.upload(refreshed,target,kit) {} }
                assertEquals("keep",File(old,"old").readText())
                assertThrows(IllegalStateException::class.java) { disk.installed(target,UsbMode.SIMPLE) }
                for (path in listOf("sbin/zusb","sbin/nfqws2","etc/init.d/rc.unslung")) {
                    File(dest,path).apply { parentFile.mkdirs(); writeText("fixture") }
                }
                assertTrue(disk.installed(target,UsbMode.SIMPLE).contains("установлены"))
                val status = File(dest,"xkeen-usb.status")
                fun cleanStatus() = disk.installed(target, UsbMode.CLEAN)
                assertTrue(cleanStatus().contains("OPKG"))
                status.writeText("ENTWARE_INSTALLING\n")
                assertTrue(cleanStatus().contains("установка Entware"))
                status.writeText("INSTALLING\n")
                assertTrue(cleanStatus().contains("установка XKeen"))
                for (state in listOf("UNPACK_ERROR","PASSWORD_ERROR","PACKAGES_ERROR","INSTALL_ERROR","READY")) {
                    status.writeText(state)
                    assertThrows(IllegalStateException::class.java) { cleanStatus() }
                }
                for (file in listOf("xkeen","mihomo","xray")) File(dest, "sbin/$file").writeText("fixture")
                assertTrue(cleanStatus().contains("установлены"))
            }
        } finally {
            server.stop(true)
            Files.deleteIfExists(File(folder,"shortcut").toPath())
            root.deleteRecursively()
        }
    }
}
