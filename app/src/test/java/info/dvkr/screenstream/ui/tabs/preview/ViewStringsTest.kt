package info.dvkr.screenstream.ui.tabs.preview

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The views' texts: both languages, the spec's words verbatim, states and labels without a full stop. */
class ViewStringsTest {

    private val prefixes = listOf("app_views_", "app_view_", "app_preview_segment_", "app_grid_", "app_preview_filter_", "app_preview_empty")

    private fun document(dir: String): Element {
        val path = "src/main/res/$dir/strings.xml"
        val file = listOf(path, "app/$path").map(::File).firstOrNull { it.isFile } ?: error("$path not found from ${File("").absolutePath}")
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }

    private fun Element.children(tag: String): List<Element> =
        getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
            .filter { element -> prefixes.any { element.getAttribute("name").startsWith(it) } }

    private fun strings(dir: String): Map<String, String> = document(dir).children("string").associate { it.getAttribute("name") to it.textContent }

    /** Each plural by name, its items by quantity. */
    private fun plurals(dir: String): Map<String, Map<String, String>> = document(dir).children("plurals").associate { plural ->
        plural.getAttribute("name") to plural.getElementsByTagName("item").let { items ->
            (0 until items.length).map { items.item(it) as Element }.associate { it.getAttribute("quantity") to it.textContent }
        }
    }

    private val english = strings("values")
    private val polish = strings("values-pl")

    /** `translatable="false"` in values/: the one text serves both languages, and values-pl has no copy. */
    private val untranslatable = document("values").children("string").filter { it.getAttribute("translatable") == "false" }
        .map { it.getAttribute("name") }.toSet()

    @Test fun everyTextIsInBothLanguagesWithoutAFullStop() {
        assertEquals(english.keys - untranslatable, polish.keys)
        assertEquals(plurals("values").keys, plurals("values-pl").keys)
        (english.mapKeys { "values/${it.key}" } + polish.mapKeys { "values-pl/${it.key}" }).forEach { (name, text) ->
            assertFalse(text.trimEnd().endsWith("."), "$name: $text")
        }
        (plurals("values").values + plurals("values-pl").values).flatMap { it.values }.forEach { assertFalse(it.trimEnd().endsWith("."), it) }
    }

    @Test fun theSpecsWordsAreKept() {
        // Digits and separators only: nothing to translate.
        assertEquals(setOf("app_view_editor_count", "app_grid_page"), untranslatable)
        mapOf(
            "app_preview_segment_streams" to ("Streams" to "Streamy"),
            "app_preview_segment_views" to ("Views" to "Widoki"),
            "app_views_shared" to ("Shared" to "Udostępnione"),
            "app_views_empty" to ("No views" to "Brak widoków"),
            "app_views_edit" to ("Edit" to "Zmień"),
            "app_views_delete" to ("Delete" to "Usuń"),
            "app_views_new" to ("New view" to "Nowy widok"),
            "app_views_gone" to ("View unavailable" to "Widok niedostępny"),
            "app_views_delete_title" to ("Delete the view “%1\$s”?" to "Usunąć widok „%1\$s”?"),
            "app_views_delete_teams" to ("It is shared with: %1\$s" to "Jest udostępniony zespołom: %1\$s"),
            "app_views_delete_public" to ("Its public link will stop working" to "Jego link publiczny przestanie działać"),
            "app_views_sharing_unknown" to ("Could not check the view's sharing" to "Nie udało się sprawdzić udostępnienia widoku"),
            "app_views_list_error" to ("Could not load the views" to "Nie udało się pobrać widoków"),
            "app_views_delete_failed" to ("Could not delete the view" to "Nie udało się usunąć widoku"),
            "app_view_editor_new" to ("New view" to "Nowy widok"),
            "app_view_editor_edit" to ("Edit view" to "Zmień widok"),
            "app_view_editor_name" to ("Name" to "Nazwa"),
            "app_view_editor_count" to ("%1\$d / 16" to "%1\$d / 16"),
            "app_view_editor_save" to ("Save" to "Zapisz"),
            "app_view_editor_order" to ("Order" to "Kolejność"),
            "app_view_editor_move_up" to ("Move up" to "Przesuń wyżej"),
            "app_view_editor_move_down" to ("Move down" to "Przesuń niżej"),
            "app_view_editor_unavailable" to ("unavailable" to "niedostępny"),
            "app_view_editor_recipients" to ("The change applies to everyone the view is shared with" to "Zmiana dotyczy wszystkich odbiorców widoku"),
            "app_view_error_name" to ("Invalid view name" to "Nieprawidłowa nazwa widoku"),
            "app_view_error_streams" to ("Invalid list of streams" to "Nieprawidłowa lista streamów"),
            "app_view_error_not_visible" to ("Unavailable, unchecked: %1\$s" to "Niedostępne, odznaczone: %1\$s"),
            "app_views_menu" to ("Options: %1\$s" to "Opcje: %1\$s"),
            "app_view_editor_save_title" to ("Save the view “%1\$s”?" to "Zapisać widok „%1\$s”?"),
            "app_view_editor_public" to ("It has a public link" to "Ma link publiczny"),
            "app_view_editor_position" to ("%1\$d of %2\$d" to "%1\$d z %2\$d"),
            "app_view_load_error" to ("Could not load the view" to "Nie udało się pobrać widoku"),
            "app_grid_page" to ("%1\$d/%2\$d" to "%1\$d/%2\$d"),
            "app_grid_no_access" to ("No access" to "Brak dostępu"),
            "app_grid_paused" to ("Paused" to "Wstrzymany"),
            "app_grid_play" to ("Play" to "Odtwórz"),
            "app_grid_in_window" to ("In the window" to "W okienku"),
            "app_grid_empty" to ("This view has no streams" to "Ten widok nie ma streamów"),
            "app_grid_previous" to ("Previous page" to "Poprzednia strona"),
            "app_grid_next" to ("Next page" to "Następna strona"),
            "app_grid_page_description" to ("Page %1\$d of %2\$d" to "Strona %1\$d z %2\$d"),
            "app_view_error_save" to ("Could not save the view" to "Nie udało się zapisać widoku"),
            "app_view_editor_next" to ("Next" to "Dalej"),
            "app_view_editor_back" to ("Back" to "Wstecz"),
            "app_preview_filter_search" to ("Search" to "Szukaj"),
            "app_preview_filter_all_teams" to ("All teams" to "Wszystkie zespoły"),
            "app_preview_filter_no_team" to ("No team" to "Bez zespołu"),
            "app_preview_filter_online_only" to ("Online only" to "Tylko online"),
            "app_preview_empty" to ("No streams" to "Brak streamów")
        ).forEach { (name, texts) ->
            assertEquals(texts.first, english[name]?.replace("\\'", "'"), name)
            assertEquals(texts.second.takeUnless { name in untranslatable }, polish[name], name)
        }
    }

    @Test fun aCountOfStreamsHasEveryPolishForm() {
        assertEquals(mapOf("one" to "%d stream", "other" to "%d streams"), plurals("values")["app_views_streams"])
        assertEquals(
            mapOf("one" to "%d stream", "few" to "%d streamy", "many" to "%d streamów", "other" to "%d streamów"),
            plurals("values-pl")["app_views_streams"]
        )
        assertEquals(mapOf("one" to "%d stream will leave the view", "other" to "%d streams will leave the view"), plurals("values")["app_view_editor_drops"])
        assertEquals(
            mapOf(
                "one" to "%d stream zniknie z widoku",
                "few" to "%d streamy znikną z widoku",
                "many" to "%d streamów zniknie z widoku",
                "other" to "%d streamów zniknie z widoku"
            ),
            plurals("values-pl")["app_view_editor_drops"]
        )
    }

    // The owner's rule: states and actions, no instruction sentences. The paused tile's former words are gone from the app.
    @Test fun noTileTellsTheUserWhatToDo() {
        (english.values + polish.values).forEach { assertFalse("Stuknij" in it || "Tap to" in it, it) }
        listOf("app_grid_load_error", "app_view_editor_load_error").forEach { assertFalse(it in english || it in polish, it) }
    }

    @Test fun theNewAndTheEditorsNameOfANewViewAreTheSame() {
        assertEquals(english["app_views_new"], english["app_view_editor_new"])
        assertEquals(polish["app_views_new"], polish["app_view_editor_new"])
    }
}
