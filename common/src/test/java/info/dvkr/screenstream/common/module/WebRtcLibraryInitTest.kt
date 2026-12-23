package info.dvkr.screenstream.common.module

import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WebRtcLibraryInitTest {

    @Test
    fun theLibraryIsInitializedOncePerProcess() {
        val init = WebRtcLibraryInit()
        val calls = AtomicInteger()
        (1..8).map { thread { init.ensure { calls.incrementAndGet(); Thread.sleep(20) } } }.forEach { it.join() }
        assertEquals(1, calls.get())
    }

    @Test
    fun aFailedInitializationIsTriedAgain() {
        val init = WebRtcLibraryInit()
        assertFailsWith<IllegalStateException> { init.ensure { error("load") } }
        var ran = false
        init.ensure { ran = true }
        assertTrue(ran)
    }
}
