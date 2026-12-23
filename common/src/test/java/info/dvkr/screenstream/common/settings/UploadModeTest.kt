package info.dvkr.screenstream.common.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class UploadModeTest {
    @Test fun storedNamesReadBack() = UploadMode.entries.forEach { assertEquals(it, UploadMode.fromStored(it.name)) }

    @Test fun missingOrUnknownIsManual() {
        assertEquals(UploadMode.MANUAL, UploadMode.fromStored(null))
        assertEquals(UploadMode.MANUAL, UploadMode.fromStored("AUTO_SATELLITE"))
    }
}
