package info.dvkr.screenstream.auth

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AuthRedirectActivityTest {

    private val redirect = "pl.rdest.screenstream.dev:/auth/callback/stream.example.com?code=c1&state=s1"
    private val completed = mutableListOf<String?>()
    private var opened = 0

    private fun handle(expected: Boolean) = runBlocking {
        AuthReturn.handle(redirect, expects = { assertEquals(redirect, it); expected }, complete = { completed += it }, openApp = { opened++ })
    }

    @Test fun aReturnTheSessionExpectsIsCompletedAndBringsTheAppBack() {
        handle(expected = true)
        assertEquals(listOf<String?>(redirect), completed); assertEquals(1, opened)
    }

    @Test fun aReturnTheSessionDidNotAskForIsDropped() {
        handle(expected = false)
        assertEquals(emptyList(), completed); assertEquals(0, opened)
    }

    @Test fun theActivityNeitherLogsTheAddressNorPassesItOn() {
        val source = listOf("src/main/java/info/dvkr/screenstream/auth/AuthRedirectActivity.kt", "app/src/main/java/info/dvkr/screenstream/auth/AuthRedirectActivity.kt")
            .map(::File).firstOrNull { it.isFile }?.readText() ?: error("AuthRedirectActivity.kt not found from ${File("").absolutePath}")
        listOf("XLog", "Log.", "println", "Toast", "setData", ".data =", "putExtras(intent").forEach { assertFalse(it in source, it) }
        assertEquals(1, Regex("""\bdataString\b""").findAll(source).count())
    }
}
