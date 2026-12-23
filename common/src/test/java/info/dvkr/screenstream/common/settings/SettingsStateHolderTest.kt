package info.dvkr.screenstream.common.settings

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The whole point of [SettingsStateHolder] is that a reader can tell "these are the compiled-in
 * defaults, DataStore has not answered yet" apart from "this is what is stored". The boot path acts on
 * that distinction: it starts the floating bubble only when the settings are genuinely loaded, and the
 * services stop persisting `floatingButtonEnabled = false` off a not-yet-loaded read.
 *
 * The DataStore-backed implementations need an Android Context and cannot run on the JVM; this is the
 * part of the contract that can, and it is the part the boot path depends on.
 */
class SettingsStateHolderTest {

    private data class Settings(val floatingButtonEnabled: Boolean = false, val token: String = "")

    @Test
    fun startsUnloadedAndHoldsTheDefaults() {
        val holder = SettingsStateHolder(Settings())

        assertFalse(holder.loaded.value, "a holder that has never been published to must not claim to be loaded")
        assertEquals(Settings(), holder.data.value)
    }

    @Test
    fun publishMakesTheValueVisibleBeforeLoadedFlips() = runBlocking {
        val holder = SettingsStateHolder(Settings())
        var seenOnLoaded: Settings? = null

        // Unconfined + UNDISPATCHED: the waiter is resumed INLINE by the write that flips `loaded`,
        // so it observes exactly the interleaving a real reader would. If `publish` flipped the flag
        // before storing the value, this would read the defaults and the assertion below would fail.
        val waiter = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            assertTrue(awaitLoadedOf(holder))
            seenOnLoaded = holder.data.value
        }

        val stored = Settings(floatingButtonEnabled = true, token = "tok")
        holder.publish(stored)
        waiter.join()

        assertEquals(stored, seenOnLoaded, "loaded must not turn true before data carries the stored value")
    }

    @Test
    fun awaitLoadedTimesOutWhileNothingHasBeenPublished() = runBlocking {
        val holder = SettingsStateHolder(Settings())
        val timeout = 50.milliseconds

        val startedAt = TimeSource.Monotonic.markNow()
        assertFalse(
            holder.awaitLoaded(timeout),
            "a store that never loads must report the timeout, not silently hand out the defaults"
        )
        val elapsed = startedAt.elapsedNow()

        // It must WAIT for the whole budget rather than answer from the value it can already see: the boot
        // path hands DataStore several seconds precisely so a slow disk read is still honoured.
        assertTrue(elapsed >= timeout, "awaitLoaded gave up after $elapsed, short of its $timeout budget")
    }

    @Test
    fun awaitLoadedReturnsImmediatelyOnceLoaded() = runBlocking {
        val holder = SettingsStateHolder(Settings())
        holder.publish(Settings(floatingButtonEnabled = true))

        assertTrue(holder.awaitLoaded(50.milliseconds))
    }

    @Test
    fun awaitLoadedIsReleasedByALaterPublish() = runBlocking {
        val holder = SettingsStateHolder(Settings())

        // UNDISPATCHED so the waiter really is suspended inside awaitLoaded when the publish lands.
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { holder.awaitLoaded(10.seconds) }
        holder.publish(Settings(token = "tok"))

        assertTrue(waiter.await(), "a publish that lands while a waiter is suspended must release it")
    }

    @Test
    fun loadedStaysTrueAcrossLaterPublishes() {
        val holder = SettingsStateHolder(Settings())

        holder.publish(Settings(floatingButtonEnabled = true, token = "tok"))
        holder.publish(Settings(floatingButtonEnabled = false, token = "tok"))

        assertTrue(holder.loaded.value, "loaded is a one-way latch: a later value must not un-load the store")
        assertEquals(Settings(floatingButtonEnabled = false, token = "tok"), holder.data.value)
    }

    // Reached through the LoadableSettings interface on purpose: the boot receiver and the overlay
    // service only ever see that type, so the extension must work through it.
    private suspend fun awaitLoadedOf(settings: LoadableSettings): Boolean = settings.awaitLoaded(10.seconds)
}
