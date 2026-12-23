package info.dvkr.screenstream.auth

import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PkceTest {

    @Test fun theChallengeIsTheRfc7636Example() =
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))

    @Test fun aVerifierIs43UnreservedCharacters() = repeat(50) {
        val v = Pkce.verifier(); assertEquals(43, v.length); assertTrue(v.all { it.isLetterOrDigit() || it in "-._~" }, v)
    }

    @Test fun verifiersAndStatesDiffer() { assertNotEquals(Pkce.verifier(), Pkce.verifier()); assertNotEquals(randomState(), randomState()) }

    @Test fun theVerifierAndTheStateAre32BytesOfTheGivenRandom() {
        val zeros = object : SecureRandom() { override fun nextBytes(bytes: ByteArray) = bytes.fill(0) }
        assertEquals("A".repeat(43), Pkce.verifier(zeros)); assertEquals("A".repeat(43), randomState(zeros))
    }
}
