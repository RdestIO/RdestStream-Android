package info.dvkr.screenstream.auth

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdTokenClaimsTest {

    private fun jwt(payload: String) = "e30." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(payload.encodeToByteArray()) + ".sig"

    @Test fun thePreferredUsernameWins() =
        assertEquals("jan", IdTokenClaims.displayName(jwt("""{"email":"j@example.com","name":"Jan Kowalski","preferred_username":"jan"}""")))

    @Test fun aBlankClaimIsSkipped() = assertEquals("Jan Kowalski", IdTokenClaims.displayName(jwt("""{"preferred_username":" ","name":"Jan Kowalski"}""")))

    @Test fun theEmailIsTheLastResort() = assertEquals("j@example.com", IdTokenClaims.displayName(jwt("""{"email":"j@example.com"}""")))

    @Test fun aNameOutsideAsciiIsKept() = assertEquals("Łukasz Żółw", IdTokenClaims.displayName(jwt("""{"name":"Łukasz Żółw"}""")))

    @Test fun aClaimThatIsNotAStringIsSkipped() = assertEquals("Jan", IdTokenClaims.displayName(jwt("""{"preferred_username":5,"name":"Jan"}""")))

    @Test fun aBadTokenHasNoName() = listOf(null, "", "abc", "a.b.c", jwt("[]"), jwt("{}"), jwt("""{"name":"Jan"}""") + ".x")
        .forEach { assertNull(IdTokenClaims.displayName(it), "$it") }
}
