package com.xkeen.android.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class MihomoHealthTest {
    @Test fun missingHistoryIsNotAZeroDelay() {
        fun delay(raw: String) = lastProbeDelay(Json.parseToJsonElement(raw).jsonObject)
        assertNull(delay("""{"alive":true,"history":[]}"""))
        assertNull(delay("""{"alive":false}"""))
        assertNull(delay("""{"history":[{"delay":85},{}]}"""))
        assertEquals(0, delay("""{"history":[{"delay":85},{"delay":0}]}"""))
        assertEquals(85, delay("""{"history":[{"delay":0},{"delay":85}]}"""))
    }
}
