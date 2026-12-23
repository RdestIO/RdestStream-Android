package info.dvkr.screenstream.viewer.views

/**
 * The editor's view: [name] as typed and the chosen stream ids in the view's order. [original] is the saved view being changed, null for a
 * new one. The name and the count follow the server: a name without the white space Go's `strings.TrimSpace` removes is not empty (no length
 * limit), and a list sent has 1 to [MAX_STREAMS] streams.
 */
internal data class ViewDraft(val name: String, val selected: List<String>, val original: Original?) {

    /**
     * [streamIds]: the view's streams the user sees, in the view's order. [unavailable]: the names of those out of the user's reach, which
     * the server keeps while the list is not sent. [sharing] is null when it could not be read.
     */
    data class Original(val viewId: String, val name: String, val streamIds: List<String>, val unavailable: List<String>, val sharing: ViewSharing?)

    val count: Int get() = selected.size

    /** The streams the view will hold: while the list is not sent, also those out of reach, which the server keeps. */
    val viewCount: Int get() = if (original != null && !listChanged) count + original.unavailable.size else count

    /** The name as the server stores it. */
    val trimmedName: String get() = name.trim(::isServerSpace)

    private val listChanged: Boolean get() = original == null || selected != original.streamIds

    /** Something a close would lose. */
    val changed: Boolean
        get() = if (original == null) name.isNotEmpty() || selected.isNotEmpty() else trimmedName != original.name || selected != original.streamIds

    /** [canSave] but for the name. A list that is not sent needs no count: the server keeps the view's own. */
    val savesOnceNamed: Boolean get() = changed && (!listChanged || count in 1..MAX_STREAMS)

    val canSave: Boolean get() = savesOnceNamed && trimmedName.isNotEmpty()

    /** One stream or none has no order to set: the editor saves from its first step. */
    val skipsOrder: Boolean get() = count < 2

    /** The first step's button, which asks for a missing name instead of waiting for it. */
    val canGoOn: Boolean get() = if (skipsOrder) savesOnceNamed else count <= MAX_STREAMS

    /** The order step follows a name and two streams or more, also for an unchanged view, whose new order is its change. */
    val canOrder: Boolean get() = count >= 2 && trimmedName.isNotEmpty()

    fun rename(name: String): ViewDraft = copy(name = name)

    /** Adds [id] at the end or takes it out; a stream over [MAX_STREAMS] is not added. */
    fun toggle(id: String): ViewDraft = when {
        id in selected -> copy(selected = selected - id)
        count >= MAX_STREAMS -> this
        else -> copy(selected = selected + id)
    }

    /** Positions outside the list change nothing. */
    fun move(from: Int, to: Int): ViewDraft {
        if (from !in selected.indices || to !in selected.indices || from == to) return this
        return copy(selected = selected.toMutableList().apply { add(to, removeAt(from)) })
    }

    /** The names in [names] of the chosen streams that are not in [visible]. */
    fun unreachable(visible: Set<String>, names: Map<String, String>): List<String> = selected.filterNot { it in visible }.mapNotNull { names[it] }

    /**
     * Only the streams in [visible] stay chosen. A stream of the saved view that is not there any more joins [Original.unavailable] under
     * its name in [names].
     */
    fun keepVisible(visible: Set<String>, names: Map<String, String>): ViewDraft {
        val gone = original?.streamIds.orEmpty().filterNot { it in visible }
        return ViewDraft(
            name = name,
            selected = selected.filter { it in visible },
            original = original?.let { it.copy(streamIds = it.streamIds.filter { id -> id in visible }, unavailable = it.unavailable + gone.map { id -> names[id] ?: "" }) }
        )
    }

    fun plan(): SavePlan? {
        if (!canSave) return null
        val original = original ?: return SavePlan.Create(trimmedName, selected)
        if (selected == original.streamIds) return SavePlan.Rename(trimmedName)
        return SavePlan.Replace(
            name = trimmedName.takeIf { it != original.name },
            streamIds = selected,
            dropsUnavailable = original.unavailable.size,
            recipients = recipients(original.sharing)
        )
    }

    companion object {
        const val MAX_STREAMS: Int = 16

        /** The view's streams within the user's reach stay chosen in its order; the others are set aside by name. */
        fun of(detail: ViewDetail, sharing: ViewSharing?): ViewDraft {
            val ids = detail.streams.filter { it.accessible }.map { it.id }.distinct()
            val unavailable = detail.streams.filterNot { it.accessible }.map { it.name }
            return ViewDraft(detail.name, ids, Original(detail.id, detail.name, ids, unavailable, sharing))
        }

        private fun recipients(sharing: ViewSharing?): Recipients? = when {
            sharing == null -> Recipients.Unknown
            sharing.teams.isNotEmpty() || sharing.published -> Recipients.Shared(sharing.teams, sharing.published)
            else -> null
        }
    }
}

/** Who else sees a view whose list changes. */
internal sealed interface Recipients {
    data class Shared(val teams: List<String>, val published: Boolean) : Recipients

    data object Unknown : Recipients
}

internal sealed interface SavePlan {
    data class Create(val name: String, val streamIds: List<String>) : SavePlan

    /** Only the name is sent: the server keeps the list, its streams out of reach included. */
    data class Rename(val name: String) : SavePlan

    /** [name] null when unchanged. The streams out of reach leave the view, since the server takes only ids the user sees. */
    data class Replace(val name: String?, val streamIds: List<String>, val dropsUnavailable: Int, val recipients: Recipients?) : SavePlan {
        val needsConfirmation: Boolean get() = dropsUnavailable > 0 || recipients != null
    }
}

/** The white space Go's `unicode.IsSpace` sees, which `strings.TrimSpace` takes off a view's name on the server. */
internal fun isServerSpace(char: Char): Boolean {
    if (char in '\u0009'..'\u000D' || char == '\u0085') return true
    val type = Character.getType(char)
    return type == Character.SPACE_SEPARATOR.toInt() || type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
}

/** The order section's drag: a dragged row passes a neighbour once it is dragged over half of that neighbour's height. */
internal object OrderDrag {

    /**
     * Where a row dragged by [offset] px from [index] (down is positive) belongs, and the part of [offset] left against that place. [heights]
     * of the rows in their order.
     */
    fun settle(index: Int, offset: Float, heights: List<Int>): Pair<Int, Float> {
        if (index !in heights.indices) return index to offset
        val rows = heights.toMutableList()
        var at = index
        var left = offset
        while (at + 1 < rows.size && left > rows[at + 1] / 2F) {
            left -= rows[at + 1]
            rows.add(at + 1, rows.removeAt(at))
            at++
        }
        while (at > 0 && left < -rows[at - 1] / 2F) {
            left += rows[at - 1]
            rows.add(at - 1, rows.removeAt(at))
            at--
        }
        return at to left
    }
}
