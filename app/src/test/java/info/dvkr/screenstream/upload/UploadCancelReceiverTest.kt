package info.dvkr.screenstream.upload

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class UploadCancelReceiverTest {

    @Test fun theBroadcastFinishesOnceTheCancelIsDone() = runBlocking {
        val cancel = launch { delay(20) }
        var finished = 0
        assertTrue(finishAfter(cancel, 5.seconds) { finished++ })
        assertTrue(cancel.isCompleted); assertEquals(1, finished)
    }

    @Test fun theBroadcastFinishesAfterTheTimeoutAndTheCancelGoesOn() = runBlocking {
        val cancel = Job()
        var finished = 0
        assertFalse(finishAfter(cancel, 50.milliseconds) { finished++ })
        assertTrue(cancel.isActive); assertEquals(1, finished)
        cancel.cancel()
    }

    @Test fun theBroadcastFinishesWhenTheWaitIsStopped() = runBlocking {
        val cancel = Job()
        var finished = 0
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { finishAfter(cancel, 5.seconds) { finished++ } }
        waiting.cancel(); waiting.join()
        assertTrue(cancel.isActive); assertEquals(1, finished)
        cancel.cancel()
    }
}
