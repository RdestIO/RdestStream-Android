// The task thirdPartyNotices of :app: writes build/third-party-notices/THIRD-PARTY-NOTICES.md and
// build/third-party-notices/notices.json (the data of the app's licences screen) from
//  - the Maven components that ship in the APK: releaseRuntimeClasspath and coreLibraryDesugaring
//    of :app, with the licence of each POM (inherited from parent POMs) and the licence, notice
//    and native library files inside each archive;
//  - licenses/components.json: this app, code in this repository from other projects, the native
//    libraries and their parts, and the texts of Maven components whose licence is not Apache-2.0;
//  - LICENSE, NOTICE and the texts under licenses/.
// It fails, naming what is missing, when a POM licence is not on the allow-list below, when a
// non-Apache Maven component has no entry in components.json, when an archive bundles a native
// library that components.json does not name or an AAR's version differs from the version
// components.json pins, when a NOTICE file of a component is not reproduced in NOTICE, when a text
// differs from the SHA-256 recorded for it, when the files of a "source" entry are gone, or when two
// components share kind, name and artifact.
// scripts/third-party-notices.sh runs it in Docker and copies the files into place, or compares.
import groovy.json.JsonSlurper
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.w3c.dom.Element
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

val noticesRoot: File = rootProject.projectDir
val noticesOut: Provider<Directory> = layout.buildDirectory.dir("third-party-notices")
val noticesConfigurationContainer = configurations
val noticesDependencies = dependencies

tasks.register("thirdPartyNotices") {
    group = "documentation"
    description = "Writes THIRD-PARTY-NOTICES.md and notices.json to build/third-party-notices."
    notCompatibleWithConfigurationCache("resolves POM files with an ArtifactResolutionQuery")
    doLast {
        val generator = NoticesGenerator(noticesRoot, noticesConfigurationContainer, noticesDependencies)
        val out = noticesOut.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        val (markdown, json) = generator.generate()
        out.resolve("THIRD-PARTY-NOTICES.md").writeText(markdown)
        out.resolve("notices.json").writeText(json)
    }
}

class NoticesGenerator(
    private val root: File,
    private val configurations: ConfigurationContainer,
    private val dependencies: DependencyHandler,
) {
    private class Module(val group: String, val name: String, val version: String, val file: File) {
        val key: String get() = "$group:$name"
        override fun toString(): String = "$group:$name:$version"
    }

    private class Archive(val licenceFiles: List<Pair<String, String>>, val natives: Set<String>)

    private class TextRef(val title: String, val id: String)

    private val configurationNames = listOf("releaseRuntimeClasspath", "coreLibraryDesugaring")

    // POM licence names (lower case, a full-width comma as a comma and a space, runs of white space as one space)
    // and their SPDX identifiers. Every identifier here is allowed for a Maven component.
    private val pomLicences: Map<String, String> = mapOf(
        "apache-2.0" to "Apache-2.0",
        "apache license, version 2.0" to "Apache-2.0",
        "the apache license, version 2.0" to "Apache-2.0",
        "the apache software license, version 2.0" to "Apache-2.0",
        "mit" to "MIT",
        "bsd-3-clause" to "BSD-3-Clause",
        "mulan permissive software license, version 2" to "MulanPSL-2.0",
        "gnu general public license, version 2, with the classpath exception" to "GPL-2.0-only WITH Classpath-exception-2.0",
    )

    // Licence, notice and patent files inside an archive, matched on the file name.
    private val licenceFileName = Regex(
        "^(licen[cs]e|notice|copying|copyright|patents)(\\.txt|\\.md|\\.html|[-_][a-z0-9.]+)?$|^(al2\\.0|lgpl2\\.1)$",
        RegexOption.IGNORE_CASE
    )

    private val texts = sortedMapOf<String, String>()

    private fun fail(message: String): Nothing = throw GradleException("third-party notices: $message")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // Texts are stored once, under the first 16 hex digits of their SHA-256.
    private fun addText(title: String, body: String): TextRef {
        val normalized = body.replace("\r\n", "\n")
        val id = sha256(normalized.toByteArray()).take(16)
        texts[id] = normalized
        return TextRef(title, id)
    }

    // The archives of the external components as published (no artifact transform), resolved strictly:
    // one that cannot be downloaded fails the task. Components without an archive (a BOM, or the root
    // of a Kotlin Multiplatform library whose code is in another module) contribute nothing.
    private fun shipped(): List<Module> {
        val modules = sortedMapOf<String, Module>()
        for (name in configurationNames) {
            val artifacts = configurations.getByName(name).incoming.artifactView {
                componentFilter { it is ModuleComponentIdentifier }
            }.artifacts
            for (artifact in artifacts.artifacts) {
                val id = artifact.id.componentIdentifier as ModuleComponentIdentifier
                val file = artifact.file
                if (file.extension !in setOf("aar", "jar")) fail("$id ships ${file.name}, which this task does not read")
                val module = Module(id.group, id.module, id.version, file)
                val previous = modules.put(module.key, module)
                if (previous != null && previous.file != file) fail("${module.key} ships twice, as ${previous.file.name} and ${file.name}")
            }
        }
        return modules.values.toList()
    }

    private fun pomFile(group: String, name: String, version: String): File? =
        dependencies.createArtifactResolutionQuery()
            .forModule(group, name, version)
            .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
            .execute()
            .resolvedComponents.singleOrNull()
            ?.getArtifacts(MavenPomArtifact::class.java)
            ?.filterIsInstance<ResolvedArtifactResult>()?.singleOrNull()?.file

    private fun parse(file: File): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement

    private fun children(element: Element, tag: String): List<Element> {
        val nodes = element.childNodes
        return (0 until nodes.length).map { nodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }
    }

    private fun child(element: Element, tag: String): Element? = children(element, tag).firstOrNull()

    private fun childText(element: Element, tag: String): String = child(element, tag)?.textContent?.trim().orEmpty()

    // The <licenses> of the POM, else of the nearest parent POM that has them.
    private fun licence(module: Module): String {
        var coordinates = Triple(module.group, module.name, module.version)
        repeat(10) {
            val pom = pomFile(coordinates.first, coordinates.second, coordinates.third) ?: fail("$module: no POM for $coordinates")
            val project = parse(pom)
            val licences = child(project, "licenses")?.let { children(it, "license") }.orEmpty()
            if (licences.isNotEmpty()) {
                val ids = licences.map { licence ->
                    val name = childText(licence, "name")
                    val key = name.lowercase().replace("\uFF0C", ", ").replace(Regex("\\s+"), " ").trim()
                    pomLicences[key] ?: fail(
                        "$module: licence '$name' (${childText(licence, "url")}) has no SPDX identifier in " +
                            "gradle/third-party-notices.gradle.kts; add it there only if it is allowed for a library in the APK"
                    )
                }.distinct()
                if (ids.size != 1) fail("$module: the POM declares ${ids.joinToString()}; decide the expression and record it in licenses/components.json")
                return ids.single()
            }
            val parent = child(project, "parent") ?: fail("$module: no <licenses> in its POM or any parent POM")
            coordinates = Triple(childText(parent, "groupId"), childText(parent, "artifactId"), childText(parent, "version"))
        }
        fail("$module: more than 10 parent POMs")
    }

    // What the APK takes from an archive: of an AAR, classes.jar, libs/*.jar and jni/<abi>/*.so (not, for
    // example, inspector.jar or lint.jar); of a JAR, its files and lib/<abi>/*.so.
    private fun scan(bytes: ByteArray, prefix: String, aar: Boolean, licenceFiles: MutableList<Pair<String, String>>, natives: MutableSet<String>) {
        val nativePath = Regex(if (aar) "^jni/[^/]+/[^/]+\\.so\$" else "^lib/[^/]+/[^/]+\\.so\$")
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name
                val base = name.substringAfterLast('/')
                when {
                    aar && (name == "classes.jar" || Regex("^libs/[^/]+\\.jar\$").matches(name)) ->
                        scan(zip.readBytes(), "$prefix$name!/", false, licenceFiles, natives)
                    nativePath.matches(name) -> natives += base
                    licenceFileName.matches(base) -> licenceFiles += "$prefix$name" to zip.readBytes().decodeToString()
                }
            }
        }
    }

    private fun archive(module: Module): Archive {
        val licenceFiles = mutableListOf<Pair<String, String>>()
        val natives = sortedSetOf<String>()
        scan(module.file.readBytes(), "", module.file.extension == "aar", licenceFiles, natives)
        return Archive(licenceFiles.sortedBy { it.first }, natives)
    }

    private fun repoText(entry: Map<*, *>, where: String): TextRef {
        val path = entry["file"] as? String ?: fail("$where: a text without \"file\"")
        val file = root.resolve(path)
        if (!file.isFile) fail("$where: $path does not exist")
        val bytes = file.readBytes()
        val expected = entry["sha256"] as? String
        if (expected != null && sha256(bytes) != expected) {
            fail("$where: $path has SHA-256 ${sha256(bytes)}, licenses/components.json records $expected")
        }
        if (path != "LICENSE" && path != "NOTICE" && (entry["source"] == null || expected == null)) {
            fail("$where: $path needs \"source\" and \"sha256\"")
        }
        return addText(path.substringAfterLast('/'), bytes.decodeToString())
    }

    private fun globMatches(pattern: String): Boolean {
        if ('*' !in pattern) return root.resolve(pattern).exists()
        val regex = Regex(pattern.split('*').joinToString("[^/]*") { Regex.escape(it) })
        return root.walkTopDown()
            .onEnter { it.name != ".git" && it.name != "build" && it.name != ".gradle" }
            .any { it.isFile && regex.matches(it.relativeTo(root).invariantSeparatorsPath) }
    }

    @Suppress("UNCHECKED_CAST")
    fun generate(): Pair<String, String> {
        val manifest = JsonSlurper().parse(root.resolve("licenses/components.json")) as Map<String, Any?>
        val entries = manifest["components"] as List<Map<String, Any?>>
        val bundles = (manifest["sourceBundles"] as List<Map<String, Any?>>).associateBy { it["asset"] as String }
        val releases = manifest["releases"] as String
        val noticeText = root.resolve("NOTICE").readText().replace("\r\n", "\n")
        val apacheText = addText("LICENSE", root.resolve("LICENSE").readText())

        val modules = shipped()
        val archives = modules.associate { it.key to archive(it) }
        val byKey = modules.associateBy { it.key }

        val output = mutableListOf<Map<String, Any?>>()
        for (entry in entries) {
            val kind = entry["kind"] as String
            if (kind == "maven") continue
            val name = entry["name"] as? String ?: fail("an entry of kind $kind without \"name\"")
            val where = "licenses/components.json, $name"
            val component = linkedMapOf<String, Any?>("name" to name, "kind" to kind, "licence" to entry["licence"])
            for (field in listOf("version", "copyright", "url")) entry[field]?.let { component[field] = it }
            when (kind) {
                "app" -> Unit
                "source" -> {
                    val files = entry["files"] as List<String>
                    for (pattern in files) if (!globMatches(pattern)) fail("$where: nothing in the repository matches $pattern")
                    component["files"] = files
                }
                "native" -> {
                    val artifact = entry["artifact"] as String
                    // group:name:version for libraries built elsewhere: a version bump fails until they are checked
                    // again. group:name for a library built from the component's own source, under its licence.
                    // Dependabot proposes each pinned archive in a pull request of its own (.github/dependabot.yml,
                    // exclude-patterns), so that this failure stays out of the weekly group of the other libraries.
                    val parts = artifact.split(':')
                    if (parts.size !in 2..3) fail("$where: artifact $artifact is neither group:name nor group:name:version")
                    val module = byKey["${parts[0]}:${parts[1]}"] ?: fail("$where: ${parts[0]}:${parts[1]} does not ship in the APK")
                    if (parts.size == 3 && module.version != parts[2]) {
                        fail("$where pins $artifact, the build resolves $module: check its native libraries and their licences again, then update licenses/components.json")
                    }
                    val natives = entry["natives"] as List<String>
                    val missing = natives - archives.getValue(module.key).natives
                    if (missing.isNotEmpty()) fail("$where: $module does not bundle $missing")
                    component["artifact"] = artifact
                    component["natives"] = natives
                    (entry["source"] as Map<String, Any?>?)?.let { source ->
                        val bundle = bundles[source["asset"]] ?: fail("$where: no source bundle ${source["asset"]}")
                        component["source"] = linkedMapOf(
                            "asset" to bundle["asset"], "path" to source["path"],
                            "repository" to bundle["repository"], "commit" to bundle["commit"]
                        )
                    }
                }
                else -> fail("$where: unknown kind $kind")
            }
            component["texts"] = (entry["texts"] as List<Map<String, Any?>>).map { repoText(it, where) }
            output += component
        }

        // Every native library in an archive belongs to at least one native entry of its archive.
        val unclaimed = modules.mapNotNull { module ->
            val claimed = entries.filter { it["kind"] == "native" && (it["artifact"] as String).split(':').take(2).joinToString(":") == module.key }
                .flatMap { it["natives"] as List<String> }.toSet()
            (archives.getValue(module.key).natives - claimed).takeIf { it.isNotEmpty() }?.let { "$module bundles $it" }
        }
        if (unclaimed.isNotEmpty()) fail("no native entry in licenses/components.json names these libraries: ${unclaimed.joinToString("; ")}")

        val supplements = entries.filter { it["kind"] == "maven" }.associateBy { it["artifact"] as String }
        for (key in supplements.keys) if (key !in byKey) fail("licenses/components.json names $key, which does not ship in the APK")
        val maven = mutableListOf<Map<String, Any?>>()
        for (module in modules) {
            val licence = licence(module)
            val archive = archives.getValue(module.key)
            val supplement = supplements[module.key]
            val refs = mutableListOf<TextRef>()
            for ((path, body) in archive.licenceFiles) {
                if (path.substringAfterLast('/').startsWith("NOTICE", ignoreCase = true) && body.replace("\r\n", "\n").trim() !in noticeText) {
                    fail("$module ships $path; Apache-2.0 section 4(d) requires its text in NOTICE")
                }
                refs += addText(path.substringAfterLast('/'), body)
            }
            if (supplement != null) {
                if (supplement["licence"] != licence) fail("licenses/components.json gives ${module.key} ${supplement["licence"]}, its POM $licence")
                refs += (supplement["texts"] as List<Map<String, Any?>>).map { repoText(it, "licenses/components.json, ${module.key}") }
            }
            when {
                licence == "Apache-2.0" -> if (archive.licenceFiles.none { !it.first.substringAfterLast('/').startsWith("NOTICE", true) }) refs += apacheText
                supplement == null -> fail("$module is $licence: add an entry of kind maven for it to licenses/components.json, with the texts that licence requires")
                refs.isEmpty() -> fail("$module is $licence and ships no licence file: its entry in licenses/components.json needs texts")
            }
            maven += linkedMapOf("name" to module.key, "kind" to "maven", "licence" to licence, "texts" to refs)
        }
        output += maven
        // The licences screen keys its list by kind, name and artifact: two components with the same key would crash it.
        val duplicates = output.groupingBy { "${it["kind"]}:${it["name"]}:${it["artifact"]}" }.eachCount().filterValues { it > 1 }.keys
        if (duplicates.isNotEmpty()) fail("licenses/components.json lists more than one component as $duplicates")

        val document = linkedMapOf<String, Any?>(
            "releases" to releases,
            "components" to output.map { component ->
                component.mapValues { (key, value) ->
                    if (key == "texts") (value as List<TextRef>).map { linkedMapOf("title" to it.title, "id" to it.id) } else value
                }
            },
            "texts" to texts
        )
        return markdown(output, releases, bundles) to (toJson(document, "") + "\n")
    }

    private fun toJson(value: Any?, indent: String): String = when (value) {
        null -> "null"
        is String -> buildString {
            append('"')
            for (c in value) when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\t' -> append("\\t")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
            append('"')
        }
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> if (value.isEmpty()) "{}" else value.entries.joinToString(",\n", "{\n", "\n$indent}") { (k, v) ->
            "$indent  ${toJson(k as String, "")}: ${toJson(v, "$indent  ")}"
        }
        is List<*> -> if (value.isEmpty()) "[]" else value.joinToString(",\n", "[\n", "\n$indent]") { "$indent  ${toJson(it, "$indent  ")}" }
        else -> fail("cannot write $value as JSON")
    }

    // A text verbatim in a code block whose fence is longer than any run of backticks starting a line.
    private fun fenced(body: String): String {
        val longest = Regex("^`+", RegexOption.MULTILINE).findAll(body).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longest + 1))
        return "${fence}text\n${body.trimEnd('\n')}\n$fence\n"
    }

    @Suppress("UNCHECKED_CAST")
    private fun markdown(components: List<Map<String, Any?>>, releases: String, bundles: Map<String, Map<String, Any?>>): String = buildString {
        fun links(component: Map<String, Any?>) = (component["texts"] as List<TextRef>).joinToString(", ") { "[`${it.title}`](#text-${it.id})" }
        appendLine("# Third-party notices")
        appendLine()
        appendLine(
            "RdestStream for Android is licensed under the Apache License 2.0 ([LICENSE](LICENSE), [NOTICE](NOTICE)). The APK " +
                "contains the third-party code below, each part under its own licence. The app shows the same list, with the " +
                "texts, under About, Open-source licences."
        )
        appendLine()
        appendLine(
            "This file and `app/src/main/assets/notices.json` are generated by `scripts/third-party-notices.sh` from " +
                "`licenses/components.json`, the texts under `licenses/`, and the Maven components of `releaseRuntimeClasspath` " +
                "and `coreLibraryDesugaring` of `:app`: the licence in each POM and the licence, notice and native library files " +
                "in each archive. Do not edit them by hand. Maven components are named without versions, so a version bump " +
                "changes nothing here unless a licence or a licence file changes. The AARs that bundle native libraries built " +
                "outside their own project are pinned to a version in `licenses/components.json`: `--check`, which CI runs, " +
                "fails on their bump until their native libraries are checked again."
        )
        appendLine()
        val sections = listOf(
            "app" to "This app",
            "source" to "Code in this repository from other projects",
            "native" to "Native libraries",
        )
        for ((kind, title) in sections) {
            appendLine("## $title")
            appendLine()
            for (component in components.filter { it["kind"] == kind }) {
                val natives = (component["natives"] as List<String>?)?.joinToString { "`$it`" }
                appendLine(if (natives != null) "### ${component["name"]} ($natives in `${component["artifact"]}`)" else "### ${component["name"]}")
                appendLine()
                component["version"]?.let { appendLine("- Version: $it") }
                appendLine("- License: ${component["licence"]}")
                component["copyright"]?.let { appendLine("- $it") }
                component["url"]?.let { appendLine("- $it") }
                (component["files"] as List<String>?)?.let { files -> appendLine("- Files: ${files.joinToString { "`$it`" }}") }
                (component["source"] as Map<String, Any?>?)?.let { source ->
                    val bundle = bundles.getValue(source["asset"] as String)
                    appendLine(
                        "- Corresponding source: `${source["path"]}` in `${bundle["asset"]}`, attached to the GitHub release of " +
                            "every app version (`$releases<version>`): ${bundle["repository"]} at commit `${bundle["commit"]}`, " +
                            "with the build scripts"
                    )
                }
                appendLine("- Texts: ${links(component)}")
                appendLine()
            }
        }
        appendLine("## Maven components")
        appendLine()
        appendLine("| Component | License | Texts |")
        appendLine("|---|---|---|")
        for (component in components.filter { it["kind"] == "maven" }) {
            appendLine("| `${component["name"]}` | ${component["licence"]} | ${links(component)} |")
        }
        appendLine()
        appendLine("## Texts")
        appendLine()
        for ((id, body) in texts) {
            val titles = components.flatMap { it["texts"] as List<TextRef> }.filter { it.id == id }.map { it.title }.distinct()
            appendLine("### <a id=\"text-$id\"></a>${titles.joinToString(", ") { "`$it`" }}")
            appendLine()
            append(fenced(body))
            appendLine()
        }
    }
}
