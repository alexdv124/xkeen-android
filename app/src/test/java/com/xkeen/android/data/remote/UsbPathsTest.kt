package com.xkeen.android.data.remote

import org.junit.Assert.*
import org.junit.Test

class UsbPathsTest {
    @Test fun acceptsMountAndVirtualDiskNames() {
        for (path in listOf("/tmp/mnt/EXT4-meTdHKpc:", "/mnt/USB 1", "/ENTWARE", "/tmp/mnt/bca57e1a-1197-4045-80cd-7884c8ae6e95")) {
            assertTrue(path, UsbPaths.volume(UsbPaths.home("$path/")))
        }
    }

    @Test fun rejectsParentSystemAndNestedPaths() {
        for (path in listOf("/", "/etc", "/opt", "/mnt", "/tmp/mnt", "/tmp/mnt/../usb", "/tmp/mnt/usb/sub",
            "/mnt/.", "/tmp/mnt/lost+found", "/usb/*", "/tmp/mnt/a?b", "/mnt/usb\n", "relative", "//tmp/mnt/usb")) {
            assertFalse(path, UsbPaths.volume(path))
        }
    }
}
