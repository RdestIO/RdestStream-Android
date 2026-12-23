package info.dvkr.screenstream.pairing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PairedServerTest {

    @Test fun aFreshInstallKnowsNoServer() = assertEquals("", PairingSettings.Data().serverBaseUrl)

    @Test fun anUnpairedDeviceHasNoPairedServerWhateverWasTypedLast() {
        assertNull(PairingSettings.Data().pairedServer())
        assertNull(PairingSettings.Data(serverBaseUrl = "https://typo.example", deviceToken = "").pairedServer())
    }

    @Test fun aTokenWithoutAnAddressIsNoPairedServer() = assertNull(PairingSettings.Data(serverBaseUrl = " ", deviceToken = "t").pairedServer())

    @Test fun aPairedDeviceHasItsServer() =
        assertEquals("https://dev.example", PairingSettings.Data(serverBaseUrl = "https://dev.example", deviceToken = "t").pairedServer())
}
