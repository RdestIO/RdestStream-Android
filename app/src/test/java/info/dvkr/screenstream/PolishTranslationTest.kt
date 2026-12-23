package info.dvkr.screenstream

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every translatable string, plural and string array in `values/` of every module has a `values-pl/` entry with the same
 * format placeholders, and `values-pl/` holds nothing else (AGENTS.md, "Language"). English and Polish are the only languages:
 * no other locale folder, and the app's locale config lists the two.
 */
class PolishTranslationTest {

    /** A resource of one kind and name; [texts] by "" for a string, by index for an array, by quantity for a plural. */
    internal data class Resource(val kind: String, val name: String, val translatable: Boolean, val texts: Map<String, String>)

    internal companion object {
        private val KINDS = listOf("string", "plurals", "string-array")
        private val POLISH_QUANTITIES = listOf("one", "few", "many", "other")

        /** The modules that have strings today; a module found without strings, or not found, fails the test. */
        private val KNOWN_MODULES = setOf("app", "common", "rtsp", "usbgrabber", "webrtc")

        // A java.util.Formatter conversion; %% and %n take no argument and are removed first. The space flag is left out, so
        // a "%" before a word ("50% szybciej") is not read as "% s".
        private val SPECIFIER = Regex("""%(\d+\$)?([-#+0,(<]*)(\d+)?(\.\d+)?([bBhHsScCdoxXeEfgGaA]|[tT][a-zA-Z])""")

        // A resource folder qualified by a language, with or without a region: values-de, values-zh-rTW, values-b+sr+Latn.
        private val LOCALE_FOLDER = Regex("""values-(?:[a-z]{2,3}(?:-r[A-Z]{2})?|b\+[A-Za-z0-9+]+)(?:-.+)?""")

        fun parse(xml: String): List<Resource> = parse(xml.byteInputStream().use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }.documentElement)

        private fun parse(root: Element): List<Resource> = KINDS.flatMap { kind ->
            root.childElements().filter { it.tagName == kind }.map { element ->
                val texts = when (kind) {
                    "string" -> mapOf("" to element.textContent)
                    "plurals" -> element.childElements().filter { it.tagName == "item" }.associate { it.getAttribute("quantity") to it.textContent }
                    else -> element.childElements().filter { it.tagName == "item" }.mapIndexed { index, item -> "$index" to item.textContent }.toMap()
                }
                Resource(kind, element.getAttribute("name"), element.getAttribute("translatable") != "false", texts)
            }
        }

        private fun Element.childElements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

        /** The arguments [text] formats, each as `<index>$<flags><width><precision><conversion>`, sorted: Polish may reorder them. */
        fun placeholders(text: String): List<String> {
            var next = 0
            return SPECIFIER.findAll(text.replace("%%", "").replace("%n", "")).map { match ->
                val (index, flags, width, precision, conversion) = match.destructured
                val position = if (index.isEmpty()) ++next else index.dropLast(1).toInt()
                "$position\$$flags$width$precision$conversion"
            }.sorted().toList()
        }

        /** What is wrong with [polish] against [english] for one module; null [polish] means the module has no `values-pl/`. */
        fun problems(module: String, english: List<Resource>, polish: List<Resource>?): List<String> {
            val translatable = english.filter { it.translatable }.associateBy { it.kind to it.name }
            val translations = polish.orEmpty().associateBy { it.kind to it.name }
            val missing = translatable.keys.filter { it !in translations }.map { (kind, name) -> "$module: $kind $name has no values-pl entry" }
            val extra = translations.keys.filter { it !in translatable }.map { (kind, name) -> "$module: values-pl $kind $name has no translatable values entry" }
            val mismatched = translatable.mapNotNull { (key, source) -> translations[key]?.let { placeholderProblem(module, source, it) } }
            val quantities = translatable.filterKeys { (kind, _) -> kind == "plurals" }.mapNotNull { (key, source) ->
                val absent = translations[key]?.let { POLISH_QUANTITIES - it.texts.keys }.orEmpty()
                if (absent.isEmpty()) null else "$module: plurals ${source.name} lacks Polish quantities (${absent.joinToString()})"
            }
            return missing + extra + mismatched + quantities
        }

        private fun placeholderProblem(module: String, english: Resource, polish: Resource): String? {
            val wrong = when (english.kind) {
                // Each Polish quantity (one, few, many, other) formats what one of the English quantities formats.
                "plurals" -> english.texts.values.map(::placeholders).toSet().let { allowed ->
                    polish.texts.filterValues { placeholders(it) !in allowed }.keys.toList()
                }

                "string-array" -> if (english.texts.keys != polish.texts.keys) listOf("item count")
                else english.texts.keys.filter { placeholders(english.texts.getValue(it)) != placeholders(polish.texts.getValue(it)) }

                else -> if (placeholders(english.texts.getValue("")) != placeholders(polish.texts.getValue(""))) listOf("text") else emptyList()
            }
            return if (wrong.isEmpty()) null
            else "${module}: ${english.kind} ${english.name} placeholders differ (${wrong.joinToString()}): ${english.texts} vs ${polish.texts}"
        }
    }

    private val root: File = listOf(File("."), File("..")).firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("repository root not found from ${File("").absolutePath}")

    private fun resources(module: File, dir: String): List<Resource>? {
        val files = File(module, "src/main/res/$dir").listFiles { file -> file.extension == "xml" }?.sortedBy { it.name } ?: return null
        return files.flatMap { parse(it.readText()) }
    }

    /** Each module with strings in `values/`, by name, with its English and Polish resources. */
    private val modules: Map<String, Pair<List<Resource>, List<Resource>?>> by lazy {
        root.listFiles { file -> file.isDirectory }.orEmpty().sortedBy { it.name }.mapNotNull { module ->
            val english = resources(module, "values")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            module.name to (english to resources(module, "values-pl"))
        }.toMap()
    }

    @Test
    fun everyModuleWithStringsIsChecked() = assertEquals(KNOWN_MODULES, modules.keys, "a module that gains strings is added to KNOWN_MODULES")

    @Test
    fun everyTranslatableTextHasAPolishEntryWithTheSamePlaceholders() {
        val problems = modules.flatMap { (module, resources) -> problems(module, resources.first, resources.second) }
        assertTrue(problems.isEmpty(), "${problems.size} problems:\n" + problems.joinToString("\n"))
    }

    // The language picker and the system's per-app language list read the locale config, so it names exactly the shipped languages.
    @Test
    fun englishAndPolishAreTheOnlyLanguages() {
        val localeFolders = root.listFiles { file -> file.isDirectory }.orEmpty().flatMap { module ->
            File(module, "src").listFiles { file -> file.isDirectory }.orEmpty().flatMap { sourceSet ->
                File(sourceSet, "res").listFiles { file -> file.isDirectory && LOCALE_FOLDER.matches(file.name) }.orEmpty().toList()
            }
        }
        assertEquals(emptyList(), localeFolders.filter { it.name != "values-pl" }.map { it.relativeTo(root).path }.sorted())

        val config = File(root, "app/src/main/res/xml/locales_config.xml")
        assertTrue(config.isFile, "$config is missing")
        assertEquals(listOf("en", "pl"), Regex("""android:name="([^"]+)"""").findAll(config.readText()).map { it.groupValues[1] }.toList())
        assertTrue("""localeFilters += listOf("en", "pl")""" in File(root, "app/build.gradle.kts").readText(), "app/build.gradle.kts: localeFilters")
    }

    // The checks themselves, on resources made up for them.

    private fun strings(vararg entries: String): List<Resource> = parse("<resources>${entries.joinToString("")}</resources>")

    @Test
    fun placeholdersAreReadAsTheFormatterReadsThem() {
        assertEquals(listOf("1\$d"), placeholders("Uploading %1\$d%%"))
        assertEquals(emptyList(), placeholders("10%"))
        assertEquals(emptyList(), placeholders("50% szybciej"))
        assertEquals(listOf("1\$.2f"), placeholders("Resize image: %1\$.2f%%"))
        assertEquals(listOf("1\$d", "2\$d"), placeholders("%d of %d"))
        assertEquals(placeholders("Page %1\$d of %2\$s"), placeholders("%2\$s: strona %1\$d"))
    }

    @Test
    fun aMissingAnExtraAndANonTranslatableEntryAreFound() {
        val english = strings(
            """<string name="a">A</string>""",
            """<string name="b">B</string>""",
            """<string name="name" translatable="false">RdestStream</string>""",
            """<plurals name="p"><item quantity="one">%d x</item><item quantity="other">%d xs</item></plurals>"""
        )
        val polish = strings("""<string name="a">A</string>""", """<string name="name">RdestStream</string>""", """<string name="c">C</string>""")
        assertEquals(
            listOf(
                "m: string b has no values-pl entry",
                "m: plurals p has no values-pl entry",
                "m: values-pl string name has no translatable values entry",
                "m: values-pl string c has no translatable values entry"
            ),
            problems("m", english, polish)
        )
        assertEquals(listOf("m: string a has no values-pl entry"), problems("m", strings("""<string name="a">A</string>"""), null))
    }

    @Test
    fun differentPlaceholdersAreFound() {
        val english = strings(
            """<string name="s">Paired: %1${'$'}s</string>""",
            """<string name="n">Left in queue: %1${'$'}d</string>""",
            """<plurals name="p"><item quantity="one">One stream</item><item quantity="other">%d streams</item></plurals>""",
            """<string-array name="a"><item>Always</item><item>Never</item></string-array>"""
        )
        val polish = strings(
            """<string name="s">Sparowano: %1${'$'}d</string>""",
            """<string name="n">Pozostało w kolejce</string>""",
            """<plurals name="p"><item quantity="one">Jeden stream</item><item quantity="few">%d streamy</item><item quantity="many">%s streamów</item><item quantity="other">%d streamów</item></plurals>""",
            """<string-array name="a"><item>Zawsze</item></string-array>"""
        )
        val found = problems("m", english, polish).map { it.substringBefore(" (") + " (" + it.substringAfter(" (").substringBefore(")") + ")" }
        assertEquals(
            listOf(
                "m: string s placeholders differ (text)",
                "m: string n placeholders differ (text)",
                "m: plurals p placeholders differ (many)",
                "m: string-array a placeholders differ (item count)"
            ),
            found
        )
    }

    // Polish needs one, few, many and other: without few, 2 renders as "2 streamów".
    @Test
    fun everyPolishPluralHasTheFourQuantities() {
        val english = strings("""<plurals name="p"><item quantity="one">One stream</item><item quantity="other">%d streams</item></plurals>""")
        val full = """<plurals name="p"><item quantity="one">Jeden stream</item><item quantity="few">%d streamy</item>""" +
            """<item quantity="many">%d streamów</item><item quantity="other">%d streamów</item></plurals>"""
        assertEquals(emptyList(), problems("m", english, strings(full)))
        listOf("one", "few", "many", "other").forEach { quantity ->
            val polish = strings(full).map { it.copy(texts = it.texts - quantity) }
            assertEquals(listOf("m: plurals p lacks Polish quantities ($quantity)"), problems("m", english, polish), quantity)
        }
    }
}
