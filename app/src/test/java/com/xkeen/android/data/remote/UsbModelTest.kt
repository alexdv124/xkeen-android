package com.xkeen.android.data.remote

import org.junit.Assert.*
import org.junit.Test

class UsbModelTest {
    @Test fun bothHoppersMatchExactIndex() {
        assertTrue(UsbModel.LTE.verify("model: Netcraze Hopper 4G+ (NC-2312)\r\nhw_id: nc-2312"))
        assertTrue(UsbModel.DSL.verify("hw_id: NC-3611"))
    }

    @Test fun missingIndexRequiresManualConfirmation() {
        assertFalse(UsbModel.LTE.verify("Hopper 4G+"))
        assertFalse(UsbModel.DSL.verify(""))
    }

    @Test fun wrongModelAndAmbiguousFirmwareAreRejected() {
        for (output in listOf("KN-2312", "NC-2311", "NC-2312A", "NC-23123", "NC-3611", "NC-2312\nNC-3611")) {
            assertThrows(IllegalStateException::class.java) { UsbModel.LTE.verify(output) }
        }
        assertThrows(IllegalStateException::class.java) { UsbModel.DSL.verify("NC-2312") }
        assertThrows(IllegalStateException::class.java) { UsbModel.DSL.verify("KN-3610") }
    }
}
