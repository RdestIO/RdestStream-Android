package info.dvkr.screenstream

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The notification icons and the quick-settings tile show the Rdest mark instead of upstream ScreenStream's glyph. The mark
 * is the path of the Rdest logo SVG, unchanged, whose box is 172..852 in a 1024 viewBox; a group scales it into the icon.
 */
class RdestMarkIconsContractTest {

    private val drawable: File = listOf("src/main/res/drawable", "app/src/main/res/drawable").map(::File).firstOrNull { it.isDirectory }
        ?: error("app/src/main/res/drawable not found from ${File("").absolutePath}")
    private val frames = (0..3).map { "ic_notification_small_anim${it}_24dp.xml" }
    private val static = "ic_notification_small_24dp.xml"
    private val tile = "ic_tile_24dp.xml"
    private val vectors = frames + static + tile

    private fun xml(name: String): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(drawable, name)).documentElement
    private fun Element.children(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    private fun Element.attr(name: String): String = getAttribute("android:$name")

    /** The mark's group and path, then the paths drawn next to it. */
    private class Icon(val group: Element, val mark: String, val cue: List<String>)

    private fun icon(name: String): Icon {
        val vector = xml(name)
        assertEquals(listOf("24dp", "24dp", "24", "24"), listOf("width", "height", "viewportWidth", "viewportHeight").map { vector.attr(it) }, name)
        val children = vector.children()
        val group = children.first()
        assertEquals("group", group.tagName, name)
        val markPath = group.children().single()
        assertTrue(children.drop(1).all { it.tagName == "path" }, name)
        (children.drop(1) + markPath).forEach { assertEquals("#FFF", it.attr("fillColor"), name) }
        return Icon(group, markPath.attr("pathData"), children.drop(1).map { it.attr("pathData") })
    }

    /** Where the group puts the mark's 172..852 box: left, top, right, bottom. */
    private fun box(group: Element): List<Double> {
        fun d(name: String) = group.attr(name).toDouble()
        assertEquals(d("scaleX"), d("scaleY"))
        return listOf(172 * d("scaleX") + d("translateX"), 172 * d("scaleY") + d("translateY"), 852 * d("scaleX") + d("translateX"), 852 * d("scaleY") + d("translateY"))
    }

    private fun assertBox(expected: List<Double>, actual: List<Double>, name: String) =
        assertTrue(expected.zip(actual).all { (e, a) -> abs(e - a) < 0.001 }, "$name: $actual")

    @Test fun everyIconCarriesTheMarkAndNoUpstreamGlyph() {
        val icons = vectors.associateWith(::icon)
        val mark = icons.getValue(static).mark
        assertTrue(mark.startsWith("M768.527,172H255.424C209.426,172,172,209.431,172,255.439v513.145"), mark.take(80))
        assertTrue(mark.endsWith("C655.493,520.859,660.946,535.475,660.946,554.027z"), mark.takeLast(80))
        assertEquals(3, mark.count { it == 'M' }, "the frame, the inner outline and the counter of the d")
        icons.forEach { (name, icon) ->
            assertEquals(mark, icon.mark, name)
            // Upstream's "HTTP" wordmark, in all six of its glyphs.
            assertFalse(File(drawable, name).readText().contains("M1.4,21.914"), name)
        }
    }

    @Test fun theFramesAddTheBroadcastCueOneStepAtATimeAndTheStaticIconIsTheLastFrame() {
        val last = icon(frames.last())
        assertEquals(3, last.cue.size, "a dot and two arcs")
        frames.forEachIndexed { i, name -> assertEquals(last.cue.take(i), icon(name).cue, name) }
        assertEquals(File(drawable, frames.last()).readText(), File(drawable, static).readText())
        // The mark stays where it is in every frame, inside the 1 dp margin, and leaves the top right corner to the cue.
        (frames + static).forEach { assertBox(listOf(1.0, 9.0, 15.0, 23.0), box(icon(it).group), it) }
        val list = File(drawable, "ic_notification_small_anim_24dp.xml").readText()
        val items = Regex("""android:drawable="@drawable/([a-z0-9_]+)"""").findAll(list).map { "${it.groupValues[1]}.xml" }.toList()
        assertEquals(listOf(3, 0, 1, 2).map { frames[it] }, items)
    }

    @Test fun theTileIsTheMarkAloneInTheTwentyDpLiveArea() {
        val icon = icon(tile)
        assertEquals(emptyList(), icon.cue)
        assertBox(listOf(2.0, 2.0, 22.0, 22.0), box(icon.group), tile)
    }
}
