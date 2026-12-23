package info.dvkr.screenstream.viewer.views

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewDraftTest {

    private val shared = ViewSharing(listOf("Zespół A"), published = false)

    private fun edited(ids: List<String> = listOf("a", "b"), unavailable: List<String> = emptyList(), sharing: ViewSharing? = ViewSharing(emptyList(), false)) =
        ViewDraft("Akcja", ids, ViewDraft.Original("v1", "Akcja", ids, unavailable, sharing))

    @Test fun theCounterAndSaveFollowTheServersRules() {
        val new = ViewDraft("", emptyList(), null)
        assertFalse(new.canSave)
        assertFalse(new.rename("   ").toggle("a").canSave)
        assertTrue(new.rename("TEST A").toggle("a").canSave)
        assertFalse(new.rename("TEST A").canSave)
        assertEquals(1, new.toggle("a").count)
    }

    @Test fun selectionOrderIsViewOrder() = assertEquals(listOf("c", "a"), ViewDraft("X", emptyList(), null).toggle("c").toggle("a").selected)

    @Test fun aSeventeenthStreamCannotBeChosen() {
        val full = (1..16).fold(ViewDraft("X", emptyList(), null)) { d, i -> d.toggle("s$i") }
        assertEquals(16, full.toggle("s17").count)
        assertEquals(ViewDraft.MAX_STREAMS, full.count)
        assertTrue(full.canSave)
        assertFalse("s17" in full.toggle("s17").selected)
        assertEquals(16, full.toggle("s1").toggle("s17").count)
    }

    @Test fun aStreamIsChosenOnceAndTakenOutByAnotherToggle() {
        val draft = ViewDraft("X", emptyList(), null).toggle("a").toggle("b").toggle("a")
        assertEquals(listOf("b"), draft.selected)
        assertEquals(listOf("b", "a"), draft.toggle("a").selected)
    }

    @Test fun reorderMovesOneStream() = assertEquals(listOf("b", "a", "c"), ViewDraft("X", listOf("a", "b", "c"), null).move(1, 0).selected)

    @Test fun aMoveOutsideTheListChangesNothing() {
        val draft = ViewDraft("X", listOf("a", "b", "c"), null)
        assertEquals(listOf("b", "c", "a"), draft.move(0, 2).selected)
        listOf(-1 to 0, 0 to -1, 3 to 0, 0 to 3, 1 to 1).forEach { (from, to) -> assertEquals(draft, draft.move(from, to), "$from -> $to") }
    }

    @Test fun renamingOnlyKeepsStreamsTheOwnerNoLongerSees() =
        assertEquals(SavePlan.Rename("Odra"), edited(unavailable = listOf("Dron 9")).rename(" Odra ").plan())

    @Test fun changingTheListSaysHowManyStreamsLeave() {
        val plan = edited(unavailable = listOf("Dron 8", "Dron 9")).toggle("b").plan() as SavePlan.Replace
        assertEquals(listOf("a"), plan.streamIds)
        assertNull(plan.name)
        assertEquals(2, plan.dropsUnavailable)
        assertTrue(plan.needsConfirmation)
    }

    @Test fun aNewNameGoesWithANewList() =
        assertEquals(SavePlan.Replace("Odra", listOf("b", "a"), 0, null), edited().rename("Odra ").move(1, 0).plan())

    @Test fun aSharedOrPublicViewWarnsBeforeTheListChanges() {
        assertEquals(Recipients.Shared(listOf("Zespół A"), false), (edited(sharing = shared).move(1, 0).plan() as SavePlan.Replace).recipients)
        val public = edited(sharing = ViewSharing(emptyList(), published = true)).move(1, 0).plan() as SavePlan.Replace
        assertEquals(Recipients.Shared(emptyList(), true), public.recipients)
        assertTrue(public.needsConfirmation)
    }

    @Test fun unknownSharingAlsoWarns() = assertEquals(Recipients.Unknown, (edited(sharing = null).move(1, 0).plan() as SavePlan.Replace).recipients)

    @Test fun aPrivateViewChangesWithoutAQuestion() = assertFalse((edited().move(1, 0).plan() as SavePlan.Replace).needsConfirmation)

    @Test fun aRenameOfASharedViewAsksNothing() = assertEquals(SavePlan.Rename("Odra"), edited(sharing = null, unavailable = listOf("Dron 9")).rename("Odra").plan())

    @Test fun anUnchangedViewCannotBeSaved() {
        assertFalse(edited().canSave)
        assertNull(edited().plan())
        assertFalse(edited().rename(" Akcja ").canSave)
        assertFalse(edited().move(1, 0).move(0, 1).canSave)
    }

    @Test fun anInvalidDraftHasNoPlan() {
        assertNull(edited().rename(" ").plan())
        assertNull(edited().toggle("a").toggle("b").plan())
        assertNull(ViewDraft("X", emptyList(), null).plan())
    }

    // A view whose streams are all out of reach keeps them on a rename: the server checks only a list it is sent.
    @Test fun aViewOfOnlyUnreachableStreamsCanStillBeRenamed() {
        val draft = edited(ids = emptyList(), unavailable = listOf("Dron 8"))
        assertEquals(0, draft.count)
        assertEquals(SavePlan.Rename("Odra"), draft.rename("Odra").plan())
        assertEquals(SavePlan.Replace(null, listOf("c"), 1, null), draft.toggle("c").plan())
        assertNull(draft.toggle("c").toggle("c").plan())
    }

    @Test fun aNewViewIsCreatedWithItsTrimmedNameAndOrder() =
        assertEquals(SavePlan.Create("Akcja Odra", listOf("c", "a")), ViewDraft("\tAkcja Odra \n", emptyList(), null).toggle("c").toggle("a").plan())

    // Go's strings.TrimSpace on the server, which differs from Kotlin's trim() at U+0085 and U+001C..U+001F.
    @Test fun theNameIsTrimmedAsTheServerTrimsIt() {
        assertEquals("Odra", ViewDraft("  Odra　 ", emptyList(), null).trimmedName)
        assertEquals("", ViewDraft("\u0085\u000B\u000C", emptyList(), null).trimmedName)
        assertEquals("\u001C", ViewDraft("\u001C", emptyList(), null).trimmedName)
        assertEquals("​", ViewDraft("​ ", emptyList(), null).trimmedName)
        assertFalse(ViewDraft("\u0085", listOf("a"), null).canSave)
        assertTrue(ViewDraft("\u001F", listOf("a"), null).canSave)
    }

    @Test fun aNameHasNoLengthLimit() = assertTrue(ViewDraft("x".repeat(10_000), listOf("a"), null).canSave)

    @Test fun anythingTypedOrChosenIsAChange() {
        assertFalse(ViewDraft("", emptyList(), null).changed)
        assertTrue(ViewDraft(" ", emptyList(), null).changed)
        assertTrue(ViewDraft("", listOf("a"), null).changed)
        assertFalse(edited().changed)
        assertFalse(edited().rename("Akcja ").changed)
        assertTrue(edited().rename("").changed)
        assertTrue(edited().toggle("b").changed)
        assertTrue(edited().move(0, 1).changed)
    }

    @Test fun theDraftOfAViewKeepsItsOrderAndSetsAsideWhatIsOutOfReach() {
        val detail = ViewDetail(
            id = "v1",
            name = "Akcja",
            editable = true,
            streams = listOf(
                ViewStreamEntry("a", "Dron A", accessible = true, online = true, path = "pa"),
                ViewStreamEntry("x", "Dron X", accessible = false),
                ViewStreamEntry("b", "Dron B", accessible = true)
            )
        )
        val draft = ViewDraft.of(detail, shared)
        assertEquals(listOf("a", "b"), draft.selected)
        assertEquals(ViewDraft.Original("v1", "Akcja", listOf("a", "b"), listOf("Dron X"), shared), draft.original)
        assertEquals("Akcja", draft.name)
        assertFalse(draft.changed)
        assertNull(ViewDraft.of(detail, null).original?.sharing)
    }

    @Test fun aStreamThatLeftTheUsersReachIsSetAsideToo() {
        val draft = edited(ids = listOf("a", "b", "c"), unavailable = listOf("Dron X")).toggle("d")
        val kept = draft.keepVisible(setOf("a", "c", "d"), mapOf("b" to "Dron B"))
        assertEquals(listOf("a", "c", "d"), kept.selected)
        assertEquals(listOf("a", "c"), kept.original?.streamIds)
        assertEquals(listOf("Dron X", "Dron B"), kept.original?.unavailable)
        assertEquals(2, (kept.plan() as SavePlan.Replace).dropsUnavailable)
        val unchanged = edited(ids = listOf("a", "b")).keepVisible(setOf("a"), mapOf("b" to "Dron B"))
        assertFalse(unchanged.changed)
        assertEquals(SavePlan.Rename("Odra"), unchanged.rename("Odra").plan())
        assertEquals(ViewDraft("X", listOf("a"), null), ViewDraft("X", listOf("a", "z"), null).keepVisible(setOf("a"), emptyMap()))
    }

    // While the list is not sent the view keeps its streams out of reach too, and the counter says so.
    @Test fun theCounterCountsWhatTheViewWillHold() {
        val draft = edited(ids = listOf("a"), unavailable = listOf("Dron 8", "Dron 9"))
        assertEquals(3, draft.viewCount)
        assertEquals(3, draft.rename("Odra").viewCount)
        assertEquals(2, draft.toggle("b").viewCount)
        assertEquals(0, draft.toggle("a").viewCount)
        assertEquals(2, edited(ids = emptyList(), unavailable = listOf("Dron 8", "Dron 9")).viewCount)
        assertEquals(2, ViewDraft("X", listOf("a", "b"), null).viewCount)
    }

    // Spec 10.1: one stream has no order to set, and none neither (a view of only unreachable streams is still renamed from step 1).
    @Test fun aDraftOfAtMostOneStreamSkipsTheOrder() {
        assertTrue(ViewDraft("X", emptyList(), null).skipsOrder)
        assertTrue(ViewDraft("X", listOf("a"), null).skipsOrder)
        assertFalse(ViewDraft("X", listOf("a", "b"), null).skipsOrder)
        assertTrue(edited(ids = emptyList(), unavailable = listOf("Dron 9")).skipsOrder)
        assertTrue(edited(ids = listOf("a"), unavailable = listOf("Dron 9")).skipsOrder)
    }

    // An unchanged view reaches the order too: a new order is its change.
    @Test fun theOrderIsReachedWithANameAndTwoStreamsOrMore() {
        assertFalse(ViewDraft("X", listOf("a"), null).canOrder)
        assertTrue(ViewDraft("X", listOf("a", "b"), null).canOrder)
        assertFalse(ViewDraft(" \t", listOf("a", "b"), null).canOrder)
        assertFalse(ViewDraft("", listOf("a", "b"), null).canOrder)
        assertTrue(edited().canOrder)
        assertFalse(edited().changed)
        assertTrue((1..16).fold(ViewDraft("X", emptyList(), null)) { d, i -> d.toggle("s$i") }.canOrder)
    }

    // Step 1's button does not wait for the name: a tap without one asks for it (ViewEditorTest). Everything else of a save still counts.
    @Test fun stepOnesButtonWaitsForTheStreamsButNotForTheName() {
        assertTrue(ViewDraft("", listOf("a"), null).savesOnceNamed)
        assertFalse(ViewDraft("", listOf("a"), null).canSave)
        assertTrue(ViewDraft(" ", listOf("a"), null).canGoOn)
        assertTrue(ViewDraft("", listOf("a", "b"), null).canGoOn)
        assertFalse(ViewDraft("", emptyList(), null).canGoOn)
        assertFalse(ViewDraft("X", emptyList(), null).canGoOn)
        assertFalse(edited(ids = listOf("a")).canGoOn)
        assertTrue(edited(ids = listOf("a")).rename(" ").canGoOn)
        assertTrue(edited().canGoOn)
        assertTrue(edited(ids = emptyList(), unavailable = listOf("Dron 9")).rename("Odra").canGoOn)
        assertFalse(edited(ids = emptyList(), unavailable = listOf("Dron 9")).canGoOn)
        listOf(ViewDraft("X", listOf("a"), null), edited(ids = listOf("a")).rename("Odra"), ViewDraft("", emptyList(), null)).forEach {
            assertEquals(it.canSave, it.savesOnceNamed && it.trimmedName.isNotEmpty(), "$it")
        }
    }

    // Spec 10.1: the order step of a saved view starts from its saved order; a newly chosen stream goes last, an unchosen one leaves.
    @Test fun aSavedViewKeepsItsOrderAndANewlyChosenStreamGoesLast() {
        val draft = edited(ids = listOf("b", "a"))
        assertEquals(listOf("b", "a", "c"), draft.toggle("c").selected)
        assertEquals(listOf("a", "c"), draft.toggle("c").toggle("b").selected)
        assertEquals(listOf("a", "c", "b"), draft.toggle("c").toggle("b").toggle("b").selected)
    }

    @Test fun theStreamsLeftOutOfReachAreNamed() {
        val draft = ViewDraft("X", listOf("a", "c", "z"), null)
        assertEquals(listOf("Dron C"), draft.unreachable(setOf("a"), mapOf("a" to "Dron A", "c" to "Dron C")))
        assertEquals(emptyList(), draft.unreachable(setOf("a", "c", "z"), emptyMap()))
    }

    @Test fun aDraggedRowPassesANeighbourAtHalfItsHeight() {
        val heights = listOf(100, 100, 100, 100)
        assertEquals(1 to 0F, OrderDrag.settle(1, 0F, heights))
        assertEquals(1 to 50F, OrderDrag.settle(1, 50F, heights))
        assertEquals(2 to -49F, OrderDrag.settle(1, 51F, heights))
        assertEquals(3 to -40F, OrderDrag.settle(1, 160F, heights))
        assertEquals(1 to -50F, OrderDrag.settle(1, -50F, heights))
        assertEquals(0 to 49F, OrderDrag.settle(1, -51F, heights))
        assertEquals(0 to -400F, OrderDrag.settle(2, -600F, heights))
        assertEquals(3 to 500F, OrderDrag.settle(0, 800F, heights))
    }

    @Test fun theHalfIsTheNeighboursOwnHeight() {
        val heights = listOf(40, 200, 40)
        assertEquals(0 to 99F, OrderDrag.settle(0, 99F, heights))
        assertEquals(1 to -99F, OrderDrag.settle(0, 101F, heights))
        assertEquals(1 to 21F, OrderDrag.settle(2, -179F, heights))
    }
}
