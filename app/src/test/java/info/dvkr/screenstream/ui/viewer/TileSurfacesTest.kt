package info.dvkr.screenstream.ui.viewer

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One tile view's surfaces, as `TileTextureListener` drives them: textures and surfaces are plain values here, so a release can be seen,
 * and the controller is a fake that keeps each `released` callback until the test runs it (or never does).
 */
class TileSurfacesTest {

    private data class Texture(val n: Int)
    private data class Surface(val n: Int, val texture: Texture)

    private class Detach(val key: Long, val surface: Surface, val released: () -> Unit)

    private val log = mutableListOf<String>()
    private val held = mutableMapOf<Surface, Long>()
    private val detaches = mutableListOf<Detach>()
    private val releasedSurfaces = mutableListOf<Surface>()
    private val releasedTextures = mutableListOf<Texture>()
    private val shown = mutableListOf<Surface?>()
    private val created = mutableListOf<Surface>()
    private val surfaces: Int get() = created.size

    private fun holder(key: Long = 7) = TileSurfaces<Texture, Surface>(
        key = key,
        attach = { k, s ->
            assertFalse(s in held, "$s attached twice")
            // One native window per texture: no second surface of a texture while the controller still has the first.
            assertFalse(held.keys.any { it.texture == s.texture }, "$s beside a surface of its texture")
            held[s] = k
            log += "attach $k ${s.n}"
        },
        detach = { k, s, released ->
            assertEquals(held[s], k, "$s detached under another tile")
            log += "detach $k ${s.n}"
            detaches += Detach(k, s, released)
        },
        newSurface = { t -> Surface(created.size + 1, t).also { created += it } },
        releaseSurface = { s ->
            assertFalse(s in releasedSurfaces, "$s released twice")
            releasedSurfaces += s
            log += "release ${s.n}"
        },
        releaseTexture = { t ->
            assertFalse(t in releasedTextures, "$t released twice")
            assertTrue(created.filter { it.texture == t }.all { it in releasedSurfaces }, "$t released before its surfaces")
            releasedTextures += t
            log += "texture ${t.n}"
        },
        onSurface = { shown += it }
    )

    /** The controller lets go of [d]'s surface. */
    private fun call(d: Detach) {
        held.remove(d.surface)
        detaches -= d
        d.released()
    }

    @Test fun eachTextureGetsANewSurfaceAttachedUnderItsTile() {
        val tile = holder()
        tile.available(Texture(1))
        assertFalse(tile.destroyed())
        tile.available(Texture(2))
        assertEquals(listOf("attach 7 1", "detach 7 1", "attach 7 2"), log)
        assertEquals(listOf(Surface(1, Texture(1)), null, Surface(2, Texture(2))), shown)
    }

    @Test fun nothingIsReleasedBeforeItsCallbackAndALateOneStillReleases() {
        val tile = holder()
        tile.available(Texture(1))
        tile.destroyed()
        tile.available(Texture(2))
        tile.destroyed()
        tile.available(Texture(3))
        assertTrue(releasedSurfaces.isEmpty() && releasedTextures.isEmpty())
        call(detaches[1])
        call(detaches[0])
        assertEquals(listOf(2, 1), releasedSurfaces.map { it.n })
        assertEquals(listOf(Texture(2), Texture(1)), releasedTextures)
        assertEquals(mapOf(Surface(3, Texture(3)) to 7L), held)
    }

    // A release that hangs: the screen goes on, nothing waits for it, and only that surface and texture stay unreleased.
    @Test fun aCallbackThatNeverComesHoldsNothingElseBack() {
        val tile = holder()
        tile.available(Texture(1))
        tile.destroyed()
        tile.available(Texture(2))
        tile.destroyed()
        call(detaches.last())
        assertEquals(listOf(Surface(2, Texture(2))), releasedSurfaces)
        assertEquals(listOf(Texture(2)), releasedTextures)
        assertEquals(1, detaches.size)
    }

    // A view released after its texture was destroyed (AndroidView's onRelease after onSurfaceTextureDestroyed) detaches once.
    @Test fun aSecondDestroyIsNoDetach() {
        val tile = holder()
        tile.available(Texture(1))
        tile.destroyed()
        tile.destroyed()
        assertEquals(1, detaches.size)
        holder().destroyed()
        assertEquals(1, detaches.size)
    }

    // Reused for another tile, a view's surface leaves the old tile first; the new tile gets a new surface of the same texture only once
    // the controller has let go of the old one (else the engine would draw the old tile into it).
    @Test fun aSurfaceLeavesItsOldTileBeforeItServesAnother() {
        val tile = holder(7)
        tile.available(Texture(1))
        tile.bind(8)
        assertEquals(listOf("attach 7 1", "detach 7 1"), log)
        tile.bind(9)
        call(detaches.single())
        assertEquals(listOf("attach 7 1", "detach 7 1", "release 1", "attach 9 2"), log)
        assertTrue(releasedTextures.isEmpty())
        tile.bind(9)
        assertEquals(4, log.size)
    }

    // A tile that changes place on its page keeps its view (one keyed layout): the view is bound again to the same tile, and nothing is
    // detached or attached.
    @Test fun aTileThatChangesPlaceKeepsItsSurface() {
        val tile = holder(7)
        tile.available(Texture(1))
        repeat(3) { tile.bind(7) }
        assertEquals(listOf("attach 7 1"), log)
        assertEquals(mapOf(Surface(1, Texture(1)) to 7L), held)
        assertTrue(detaches.isEmpty())
    }

    @Test fun aTextureDestroyedWhileItsSurfaceMovesIsReleasedAfterThatSurface() {
        val tile = holder(7)
        tile.available(Texture(1))
        tile.bind(8)
        tile.destroyed()
        call(detaches.single())
        assertEquals(listOf("attach 7 1", "detach 7 1", "release 1", "texture 1"), log)
        tile.bind(7)
        assertEquals(4, log.size)
    }

    @Test fun aHundredCyclesLeaveNothingBehind() {
        val random = Random(20_261_215)
        var key = 7L
        val tile = holder(key)
        var textures = 0
        var live = false
        val never = mutableListOf<Detach>()
        repeat(100) {
            if (!live) {
                tile.available(Texture(++textures))
                live = true
            }
            when (random.nextInt(4)) {
                0 -> tile.bind(++key)
                else -> {
                    tile.destroyed()
                    live = false
                }
            }
            // Callbacks come late, out of order, or (rarely) never.
            while (detaches.isNotEmpty() && random.nextInt(3) != 0) {
                val d = detaches[random.nextInt(detaches.size)]
                if (random.nextInt(25) == 0) {
                    detaches -= d
                    never += d
                } else {
                    call(d)
                }
            }
        }
        if (live) tile.destroyed()
        while (detaches.isNotEmpty()) call(detaches.first())

        val stuck = never.map { it.surface }
        assertEquals(surfaces, releasedSurfaces.size + stuck.size)
        assertEquals((1..surfaces).toSet(), (releasedSurfaces + stuck).map { it.n }.toSet())
        assertEquals((1..textures).map { Texture(it) }.toSet(), (releasedTextures + stuck.map { it.texture }).toSet())
        assertTrue(stuck.none { it.texture in releasedTextures })
        assertEquals(stuck.toSet(), held.keys)
        assertEquals(null, shown.last())
        assertEquals(surfaces, log.count { it.startsWith("attach") })
        assertTrue(log.count { it.startsWith("detach") } >= 50)
    }
}
