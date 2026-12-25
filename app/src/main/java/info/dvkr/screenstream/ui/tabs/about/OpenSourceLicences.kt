package info.dvkr.screenstream.ui.tabs.about

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The contents of `assets/notices.json`, which scripts/third-party-notices.sh generates: this app, code in this repository from
 * other projects, the native libraries and the Maven components of the APK, each with its licence texts. Texts are stored once,
 * in [texts], and referred to by id.
 */
@Serializable
internal data class Notices(
    /** The release page of a version is this prefix followed by the version name. */
    val releases: String,
    val components: List<NoticeComponent>,
    val texts: Map<String, String>,
) {
    fun text(ref: NoticeTextRef): String = texts.getValue(ref.id)

    fun releaseUrl(versionName: String): String = releases + versionName

    /** The components by [NoticeComponent.kind], in the order of [OpenSourceLicences.KINDS], without empty sections. */
    fun sections(): List<Pair<String, List<NoticeComponent>>> =
        OpenSourceLicences.KINDS.map { kind -> kind to components.filter { it.kind == kind } }.filter { it.second.isNotEmpty() }
}

@Serializable
internal data class NoticeComponent(
    val name: String,
    /** One of [OpenSourceLicences.KINDS]. */
    val kind: String,
    /** An SPDX expression, or a short description where none exists. */
    val licence: String,
    val version: String? = null,
    val copyright: String? = null,
    val url: String? = null,
    /** For kind "source": the files of this repository the code is in. */
    val files: List<String> = emptyList(),
    /** For kind "native": the Maven artifact, with version, that bundles [natives]. */
    val artifact: String? = null,
    val natives: List<String> = emptyList(),
    val source: NoticeSource? = null,
    val texts: List<NoticeTextRef>,
)

/** Where the corresponding source is published: [path] inside the release asset [asset], taken from [repository] at [commit]. */
@Serializable
internal data class NoticeSource(val asset: String, val path: String, val repository: String, val commit: String)

@Serializable
internal data class NoticeTextRef(val title: String, val id: String)

internal object OpenSourceLicences {
    const val ASSET: String = "notices.json"

    val KINDS: List<String> = listOf("app", "source", "native", "maven")

    private val json = Json { ignoreUnknownKeys = false }

    /** Fails with [IllegalArgumentException] on malformed data, an unknown kind, a component without texts or a missing text. */
    fun parse(text: String): Notices {
        // A SerializationException is an IllegalArgumentException.
        val notices = json.decodeFromString(Notices.serializer(), text)
        notices.components.forEach { component ->
            require(component.kind in KINDS) { "${component.name}: unknown kind ${component.kind}" }
            require(component.texts.isNotEmpty()) { "${component.name}: no texts" }
            component.texts.forEach { require(it.id in notices.texts) { "${component.name}: no text ${it.id}" } }
        }
        return notices
    }
}
