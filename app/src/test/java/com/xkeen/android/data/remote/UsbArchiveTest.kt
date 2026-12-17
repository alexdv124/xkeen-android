package com.xkeen.android.data.remote

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

class UsbArchiveTest {
    @Test fun bundledInstallerHasParentsInExtractionOrder() {
        val kit = UsbBundle.bundled(UsbMode.CLEAN, false, false, "only-for-tests")
        assertTrue(kit.bytes > 1_000_000)
        // Recreate the original NDMS failure by removing just the _xkeen directory header.
        val raw = GZIPInputStream(kit.source.open()).use { it.readBytes() }
        var offset = 0
        while (offset < raw.size && raw[offset].toInt() != 0) {
            val name = String(raw, offset, 100, Charsets.US_ASCII).trimEnd('\u0000', '/')
            if (name == "sbin/_xkeen") break
            val size = String(raw, offset+124, 12, Charsets.US_ASCII).trim('\u0000', ' ').toInt(8)
            offset += 512 + (size+511)/512*512
        }
        assertTrue(offset < raw.size && raw[offset+156].toInt() == '5'.code)
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use {
            it.write(raw, 0, offset)
            it.write(raw, offset+512, raw.size-offset-512)
        }
        val bad = UsbSource("no-parent") { out.toByteArray().inputStream() }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            UsbBundle.inspect(bad, UsbMode.CLEAN)
        }
        assertTrue(failure.message.orEmpty().contains("папка"))
    }
}
