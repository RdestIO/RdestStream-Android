package info.dvkr.screenstream.recording.internal

import android.util.Log
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StallHookTest {

    private var nowMs = 0L
    private val sleeps = mutableListOf<Long>()
    private var reads = 0
    private val levels = mutableMapOf<String, Int>()

    // As Log.isLoggable: a tag set to level L is loggable at L and above; an unset tag only from INFO.
    private val isLoggable: (String, Int) -> Boolean = { tag, level ->
        reads++
        level >= (levels[tag] ?: Log.INFO)
    }

    private fun hook() = StallHook(isLoggable = isLoggable, nowMs = { nowMs }, sleep = { sleeps += it })

    @Test
    fun theProductionHookIsInert() {
        val hook = StallHook(sleep = { sleeps += it })
        repeat(100) { hook.beforeIo() }
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun unsetItNeverSleepsAndReadsThePropertyAtMostOnceASecond() {
        val hook = hook()
        repeat(1_000) {
            hook.beforeIo()
            nowMs += 1
        }
        assertEquals(emptyList<Long>(), sleeps)
        assertTrue(reads <= 2 * 2, "property reads: $reads")
    }

    @Test
    fun debugStallsEveryWriteAndCloseForFiveSeconds() {
        levels[StallHook.TAG] = Log.DEBUG
        val hook = hook()
        repeat(3) { hook.beforeIo() }
        assertEquals(listOf(5_000L, 5_000L, 5_000L), sleeps)
    }

    @Test
    fun verboseStallsForTwentySeconds() {
        levels[StallHook.TAG] = Log.VERBOSE
        hook().beforeIo()
        assertEquals(listOf(20_000L), sleeps)
    }

    @Test
    fun aGlobalLogLevelDoesNotSwitchItOn() {
        levels[StallHook.TAG] = Log.VERBOSE
        levels[StallHook.CONTROL_TAG] = Log.VERBOSE
        hook().beforeIo()
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun clearingThePropertyEndsTheStallWithinASecond() {
        levels[StallHook.TAG] = Log.DEBUG
        val hook = hook()
        hook.beforeIo()
        levels.remove(StallHook.TAG)
        nowMs += StallHook.CHECK_INTERVAL_MS
        hook.beforeIo()
        hook.beforeIo()
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test
    fun aPropertyThatCannotBeReadLeavesItOff() {
        val hook = StallHook(isLoggable = { _, _ -> throw IllegalArgumentException("tag") }, nowMs = { nowMs }, sleep = { sleeps += it })
        hook.beforeIo()
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun theSafFilesStallBeforeEveryWriteAndBeforeTheMuxerStops() {
        val source = listOf("src/main", "recording/src/main").map { File(it, "java/info/dvkr/screenstream/recording/internal/SafSegmentFiles.kt") }
            .first { it.isFile }.readText()
        val write = source.substringAfter("private fun write(").substringBefore("\n    }")
        assertTrue(write.indexOf("stallHook.beforeIo()") in 0 until write.indexOf("muxer.writeSampleData("), write)
        val finish = source.substringAfter("override fun finish(): Boolean").substringBefore("override fun discard()")
        assertTrue(finish.indexOf("stallHook.beforeIo()") in 0 until finish.indexOf("muxer.stop()"), finish)
    }
}
