package info.dvkr.screenstream.ui.viewer

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How the grid screen is wired into Compose and the view system, which no JVM test composes. Pinned in the source text; the rules
 * themselves run in GridScreenLinkTest (commands to the controller), TileSurfacesTest (surfaces), TileLookTest (what a tile shows, which
 * tiles get a picture), TileChromeTest (overlays in small cells, large fonts) and TileTapsTest (where a tap goes).
 */
class ViewGridContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val screen = file("java/info/dvkr/screenstream/ui/viewer/ViewGridScreen.kt").readText()
    private val tile = file("java/info/dvkr/screenstream/ui/viewer/GridTileView.kt").readText()
    private val content = file("java/info/dvkr/screenstream/ui/ScreenStreamContent.kt").readText()
    private val bars = file("java/info/dvkr/screenstream/ui/viewer/GridSystemBars.kt").readText()

    private fun body(source: String, start: String): String = source.substringAfter(start).substringBefore("\n}\n")

    private fun count(source: String, fragment: String): Int = source.windowed(fragment.length).count { it == fragment }

    @Test fun tilesDrawToATextureViewAndLetGoWithoutWaiting() {
        listOf(screen, tile).forEach { assertFalse("SurfaceView" in it) }
        assertEquals(1, count(screen + tile, "TextureView(context)"))
        val destroyed = tile.substringAfter("override fun onSurfaceTextureDestroyed(").substringBefore("\n    }\n")
        assertTrue("surfaces.destroyed()" in destroyed && "return false" in destroyed, destroyed)
        assertTrue("detach = { key, surface, released -> controller.detachSurface(key, surface, released) }" in tile)
        // Posted: never while the TextureView still holds the texture (its view may be released before it is detached).
        assertTrue("releaseTexture = { texture -> main.post { texture.release() } }" in tile)
        assertTrue("newSurface = { texture -> Surface(texture) }" in tile)
        // A view not reused for another tile: no onReset, one view per tile key.
        assertFalse("onReset" in tile)
        // One keyed layout per page: a tile that changes place keeps its composition and its view.
        val page = screen.substringAfter("PageLayout(count = pageTiles.size").substringBefore("GridTileView(")
        assertTrue("pageTiles.forEach { tile ->" in page && "key(tile.key) {" in page, page)
        assertTrue("Layout(content = tiles, modifier = Modifier.fillMaxSize())" in body(screen, "private fun PageLayout("))
        assertEquals(1, count(screen, "key(tile.key)"))
        assertTrue("onRelease = { surfaces.destroyed() }" in tile)
    }

    @Test fun onlyTheShownPageGetsPicturesAndThePagerComposesNoMorePages() {
        assertTrue("val pictures = pictureTiles(state, covered)" in screen)
        assertTrue("picture = tile.key in pictures" in screen)
        val picture = body(tile, "internal fun GridTileView(")
        assertTrue(picture.indexOf("if (picture) {") in 0 until picture.indexOf("TilePicture("), picture)
        assertTrue("beyondViewportPageCount = 0" in screen)
    }

    // The view's flag is set by the view itself once attached (ScreenOnViewTest), never before: post-device review I1.
    @Test fun theGridKeepsTheScreenOnByItsOwnViewWhileUncovered() {
        assertTrue("AndroidView(factory = { ScreenOnView(it) }, modifier = Modifier.size(0.dp))" in screen)
        assertEquals(0, count(screen, "keepScreenOn = true }"))
        assertTrue(screen.indexOf("if (!covered) KeepScreenOn()") >= 0)
        listOf(screen, tile, file("java/info/dvkr/screenstream/viewer/grid/TileLook.kt").readText()).forEach { source ->
            listOf("FLAG_KEEP_SCREEN_ON", "requestedOrientation", "insetsController").forEach { assertFalse(it in source, it) }
        }
    }

    // Device run (task 11, defect 2): on a resume whose navigation direction differs from the last one, Android 11's
    // ActivityThread.handleResumeActivity sends ViewRootImpl's merged attributes back as the window's own ones, so the flag this view
    // adds became the window's and outlasted the view (grid → tile → "Window" → back in the app → grid closed). When the view goes,
    // the window's own attributes are sent again.
    @Test fun theGridsViewGivesTheWindowItsOwnAttributesBackWhenItGoes() {
        val keep = body(screen, "private fun KeepScreenOn(")
        val view = keep.indexOf("ScreenOnView(it)")
        val effect = keep.indexOf("DisposableEffect(window)")
        assertTrue(view >= 0 && effect > view, keep)
        assertTrue("val window = LocalActivity.current?.window" in keep, keep)
        val dispose = keep.substringAfter("onDispose {").substringBefore("}\n")
        assertTrue("window?.let { it.attributes = it.attributes }" in dispose, dispose)
    }

    @Test fun aRecreationIsNotGoingAway() {
        val start = screen.substringAfter("LifecycleStartEffect(link) {").substringBefore("\n    }\n")
        assertTrue("link.started(covered = coveredNow(), perPage = perPage)" in start, start)
        assertTrue("onStopOrDispose { link.stopped(changingConfigurations = activity?.isChangingConfigurations == true) }" in start, start)
    }

    @Test fun theScreenTellsTheGridWhatItIsAndEachSettledPage() {
        assertTrue("LaunchedEffect(covered) { link.covered(covered) }" in screen)
        assertTrue("LaunchedEffect(perPage) { link.perPage(perPage) }" in screen)
        assertTrue("LaunchedEffect(link) { controller.state.collect { link.sync() } }" in screen)
        assertTrue("val configuration = LocalConfiguration.current" in screen)
        assertTrue("val perPage = GridPages.tilesPerPage(configuration.smallestScreenWidthDp)" in screen)
        val pager = screen.substringAfter("snapshotFlow {").substringBefore("\n        }\n")
        assertTrue("pagerState.settledPage" in pager && "pagerState.isScrollInProgress" in pager && "shownState.value.page" in pager, pager)
        assertTrue("link.pager(settled, scrolling)?.let { pagerState.scrollToPage(it) }" in pager, pager)
        // The link is the only way to the controller's page: the adapter's one call, made only by the link's pager.
        assertEquals(1, count(screen, "controller.showPage("))
        assertTrue("override fun showPage(index: Int) = controller.showPage(index)" in screen)
        assertEquals(1, count(screen, "commands.showPage("))
        assertTrue("commands.showPage(" in screen.substringAfter("fun pager(settled: Int, scrolling: Boolean): Int? {"))
        assertEquals(1, count(screen, "link.pager("))
    }

    @Test fun previousAndNextMoveThePager() {
        assertTrue("R.string.app_grid_previous" in screen && "R.string.app_grid_next" in screen)
        assertTrue("pagerState.animateScrollToPage(pagerState.currentPage - 1)" in screen)
        assertTrue("pagerState.animateScrollToPage(pagerState.currentPage + 1)" in screen)
        assertTrue("R.string.app_grid_page, page + 1, pages" in screen)
        // Announced when ‹ or › changes it, while TalkBack's focus stays on the button.
        assertTrue("liveRegion = LiveRegionMode.Polite" in screen.substringAfter("R.string.app_grid_page_description").substringBefore("R.string.app_grid_next"))
    }

    // The machine decides: an enlarged tile shrinks, otherwise the grid closes (GridMachineEnlargeTest).
    @Test fun backGoesToTheGrid() {
        assertTrue("BackHandler { controller.back() }" in screen)
        assertEquals(1, count(screen, "BackHandler {"))
    }

    // Every touch on a tile goes through TileTaps (TileTapsTest): the sound box takes its taps in every state.
    @Test fun aTileRoutesEveryTapThroughItsRule() {
        val view = body(tile, "internal fun GridTileView(")
        val touch = view.substringAfter(".pointerInput(").substringBefore("\n            }\n")
        assertTrue("detectTapGestures" in touch && "TileTaps.of(" in touch, touch)
        assertTrue("TileTap.SOUND -> controller.soundTap(tile.key)" in touch && "TileTap.TILE -> controller.tap(tile.key)" in touch, touch)
        assertEquals(0, count(tile, ".clickable(") + count(tile, ".toggleable("))
        assertEquals(1, count(tile, ".pointerInput("))
        val box = body(tile, "private fun SoundBox(")
        assertTrue(".size(TileTaps.SOUND_BOX_DP.dp)" in box, box)
        assertTrue("look.sound?.let { sound -> SoundBox(" in view, view)
    }

    @Test fun aTileSpeaksItsNameStateAndActionAndItsSoundButtonItsAction() {
        val view = body(tile, "internal fun GridTileView(")
        val semantics = view.substringAfter(".semantics(mergeDescendants = true) {").substringBefore("\n            }\n")
        assertTrue("if (spoken != null) stateDescription = spoken" in semantics, semantics)
        assertTrue("if (tappable)" in semantics && "onClick(label = clickLabel)" in semantics && "role = Role.Button" in semantics, semantics)
        assertTrue("val spoken = face.spoken(tile.status)?.let { text(it) }" in view, view)
        val box = body(tile, "private fun SoundBox(")
        assertTrue("role = Role.Button" in box && "contentDescription = label" in box && "if (!sound.enabled) disabled()" in box, box)
        assertFalse("toggleableState" in box || "Role.Switch" in box, box)
        assertTrue("TileLook.of(tile, sound = soundKey)" in screen)
    }

    // Device run (task 11, defect 4): "Paused", "The stream is not live" and the stop reasons were on screen but not in the accessibility
    // tree, because the whole state column cleared its semantics. The words merge into the tile after its name; the progress and the mark
    // stay out.
    @Test fun aTilesStateWordsAreInItsSemantics() {
        val state = body(tile, "private fun StateContent(")
        val column = state.substringAfter("Column(").substringBefore("if (face.progress)")
        assertFalse("Semantics" in column || "semantics" in column, column)
        val progress = state.substringAfter("if (face.progress)").substringBefore("CircularProgressIndicator(")
        assertTrue(".clearAndSetSemantics { }" in progress, progress)
        val words = state.substringAfter("if (words != null)")
        assertTrue("Text(" in words && "text = text(words)" in words, words)
        assertFalse("Semantics" in words || "semantics" in words, words)
        assertEquals(1, count(tile, ".clearAndSetSemantics { }"))
    }

    @Test fun theStateSitsBelowTheNameAndItsMarksAreDrawn() {
        val view = body(tile, "internal fun GridTileView(")
        val column = view.substringAfter("Column(").substringBefore("look.sound?.let")
        assertTrue(column.indexOf("NameRow(") in 0 until column.indexOf("StateContent("), column)
        assertTrue(".weight(1F)" in column.substringAfter("StateContent("), column)
        val state = body(tile, "private fun StateContent(")
        assertTrue("R.drawable.grid_play_24px" in state && "R.drawable.refresh_24px" in state, state)
        assertTrue(state.indexOf(".background(Scrim, CircleShape)") in 0 until state.indexOf("CircularProgressIndicator("), state)
        assertTrue("TileChrome.of(cellWidth, cellHeight, fontScale)" in screen)
    }

    @Test fun aTilesNameIsOneLineCutShort() {
        val name = body(tile, "private fun NameRow(")
        assertTrue("maxLines = 1" in name && "overflow = TextOverflow.Ellipsis" in name, name)
        assertTrue(".weight(1F, fill = false)" in name, name)
    }

    @Test fun theGridIsCoveredWhileTheSinglePreviewIsOnFullScreen() {
        val host = content.substringAfter("ViewGridHost(").substringBefore("modifier = Modifier.fillMaxSize()")
        assertTrue("covered = recordingsOpen.value || grabberFullScreen.value || streamFullScreen.value," in host, host)
        // Final review A.M3: back from the background, the screen takes the full screens as they are now, not as last composed.
        val now = host.substringAfter("coveredNow = {").substringBefore("},")
        val cover = "recordingsScreenRequest.isOpen.value || usbGrabberPreviewViewModel.fullScreen.value || " +
            "streamPreviewController.fullScreen.value"
        assertTrue(cover in now, now)
        assertTrue("link.started(covered = coveredNow(), perPage = perPage)" in screen)
        // The full screens of FullScreenWindow among the covers: they hide the system bars themselves and give them back.
        assertTrue("fullScreenOver = grabberFullScreen.value || streamFullScreen.value," in host, host)
    }

    // Spec 10.3: a phone in landscape shows the grid over the whole screen, without the grid's bar; tablets and portrait keep it.
    // Spec 10.4: an enlarged tile hides the grid's bar too, on phones and tablets.
    @Test fun aPhoneInLandscapeShowsTheGridWithoutItsBar() {
        val grid = body(screen, "private fun ViewGridScreen(")
        assertTrue("val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE" in grid, grid)
        // Review M2: not in split screen or a free-form window, whose shape is no rotation of the phone.
        val fullScreen = "val fullScreen = GridFullScreen.of(configuration.smallestScreenWidthDp, landscape, " +
            "multiWindow = activity?.isInMultiWindowMode == true)"
        assertTrue(fullScreen in grid, grid)
        assertTrue("val barHidden = fullScreen || enlarged != null" in grid, grid)
        val surface = grid.substringAfter("Surface(")
        assertTrue("if (!barHidden) GridBar(" in surface, surface)
        assertEquals(1, count(screen, "GridBar(name ="))
        // Black around the tiles, also beside a display cutout, which the tiles keep clear of; hidden bars leave no insets.
        val colors = surface.substringBefore("Column(")
        val color = "modifier = modifier, color = if (barHidden) Color.Black else MaterialTheme.colorScheme.surface,"
        assertTrue(colors.trimStart().startsWith(color), colors)
        assertTrue("contentColor = if (barHidden) Color.White else MaterialTheme.colorScheme.onSurface" in colors, colors)
        assertTrue(".windowInsetsPadding(WindowInsets.safeDrawing)" in surface.substringBefore("GridBar("), surface)
    }

    // In the screen's own composition, not in a page of the pager: the grid and a full screen that opens or closes in the same frame change
    // the bars in one apply, every dispose before every new effect (a full screen opening hides them after the grid left them to it; one
    // closing gives them back before the grid hides them again).
    @Test fun theGridHidesTheSystemBarsByItsOwnHolderOutsideThePager() {
        val grid = body(screen, "private fun ViewGridScreen(")
        val holder = "GridSystemBars(hidden = GridFullScreen.hidesBars(fullScreen, covered, enlarged != null), " +
            "fullScreenTakesOver = fullScreenOver || enlarged != null)"
        assertTrue(holder in grid, grid)
        assertTrue(grid.indexOf("GridSystemBars(") in 0 until grid.indexOf("Surface("), grid)
        assertFalse("GridSystemBars(" in body(screen, "private fun GridPager("))
    }

    // Spec 10.4, landscape as on the single preview's full screen, which takes its place: FullScreenWindow with the controller, which
    // outlives the activity, as the orientation to go back to. In the screen's own composition, before FullScreensSettled runs in a
    // relaunched activity; a full screen that replaces it shrinks the tile.
    @Test fun anEnlargedTileIsAFullScreenOfTheApp() {
        val grid = body(screen, "private fun ViewGridScreen(")
        assertTrue("val enlarged = state.enlarged" in grid, grid)
        assertTrue("if (enlarged != null) FullScreenWindow(controller) { controller.shrink() }" in grid, grid)
        assertTrue(grid.indexOf("FullScreenWindow(") in 0 until grid.indexOf("Surface("), grid)
        assertFalse("FullScreenWindow(" in body(screen, "private fun GridPager("))
        assertTrue("if (!covered) KeepScreenOn()" in grid, grid)
        val controller = file("java/info/dvkr/screenstream/viewer/grid/ViewGridController.kt").readText()
        assertTrue(") : FullScreenOrientation {" in controller && "override var orientationBeforeFullScreen: Int? = null" in controller)
    }

    // The enlarged tile is the same tile, measured over the whole page and above the others, which keep their cells, compositions and
    // surfaces; the pager stays on its page.
    @Test fun anEnlargedTileGrowsInPlaceAndThePagerStays() {
        val pager = body(screen, "private fun GridPager(")
        assertTrue("userScrollEnabled = state.enlarged == null" in pager, pager)
        assertTrue("val enlargedAt = pageTiles.indexOfFirst { it.key == state.enlarged }.takeIf { it >= 0 }" in pager, pager)
        assertTrue("PageLayout(count = pageTiles.size, portrait = maxHeight > maxWidth, enlarged = enlargedAt) {" in pager, pager)
        assertTrue("chrome = if (enlarged) enlargedChrome else chrome," in pager, pager)
        assertTrue("val enlargedChrome = TileChrome.of(maxWidth.value, maxHeight.value, fontScale)" in pager, pager)
        assertTrue("picture = tile.key in pictures," in pager, pager)
        val layout = body(screen, "private fun PageLayout(")
        assertTrue("if (index == enlarged) tile.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))" in layout, layout)
        assertTrue("if (index == enlarged) tile.placeRelative(0, 0, zIndex = 1F)" in layout, layout)
        // Under the enlarged tile the others are no target for TalkBack.
        assertTrue("val under = state.enlarged != null && !enlarged" in pager, pager)
        assertTrue("modifier = Modifier.padding(1.dp).then(if (under) Modifier.clearAndSetSemantics { } else Modifier)" in pager, pager)
        assertTrue("val shown = page == state.page && state.active && state.enlarged == null" in pager, pager)
        assertTrue("tappable = TileLook.tappable(tile, shown = shown, enlarged = enlarged)," in pager, pager)
    }

    // "Window": the permission first (rememberFloatingWindowRequest), then the controller; once the window was asked for, the app goes to
    // the back as from the single preview's full screen, and the tile shrinks after that.
    @Test fun windowButtonAsksForThePermissionThenLeavesForTheWindow() {
        val grid = body(screen, "private fun ViewGridScreen(")
        assertTrue("val showWindow = rememberFloatingWindowRequest(show = { currentEnlarged.value?.let(controller::window) })" in grid, grid)
        assertTrue("onWindow = showWindow.takeIf { StreamPreviewService.isWindowSupported }" in grid, grid)
        val leave = grid.substringAfter("LaunchedEffect(windowAsked.value) {").substringBefore("\n    }\n")
        val order = listOf(
            "controller.consumeWindowAsked()",
            "if (activity is SingleActivity) activity.moveToBackForFloatingWindow() else activity?.moveTaskToBack(true)",
            "controller.shrink()"
        ).map { leave.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted(), leave)
        assertTrue("onWindow = onWindow?.takeIf { enlarged && GridMachine.windowable(tile) }," in body(screen, "private fun GridPager("))
        val button = body(tile, "private fun WindowButton(")
        assertTrue("ControlPill(onClick = onClick, modifier = modifier) {" in button, button)
        assertTrue("R.drawable.picture_in_picture_24px" in button && "R.string.app_preview_window" in button, button)
        assertTrue("onWindow?.let { WindowButton(onClick = it, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)) }" in tile)
        assertTrue("val clickLabel = TileLook.clickLabel(tile, enlarged)?.let { stringResource(id = it) }" in tile)
        // Review M4: no play or retry mark on the enlarged tile, whose tap goes back into the grid.
        assertTrue("TileFace.of(tile, look, drawn = drawn, failed = failed, hasThumbnail = thumbnail != null, enlarged = enlarged)" in tile)
    }

    // Review M2: also when the activity is recreated: a window kept through a resize keeps its hidden bars, and the new composition hides
    // them again only if the grid is still full screen; a window that goes takes the call with it.
    @Test fun theGridsHolderHidesTheBarsUntilASwipeAndGivesBackOnlyWhatItHid() {
        val holder = body(bars, "internal fun GridSystemBars(")
        assertTrue("val takesOver = rememberUpdatedState(fullScreenTakesOver)" in holder, holder)
        val effect = holder.substringAfter("DisposableEffect(activity, hidden) {")
        assertTrue(effect.trimStart().startsWith("if (!hidden) return@DisposableEffect onDispose { }"), effect)
        val hide = effect.substringBefore("onDispose {\n")
        assertTrue(
            hide.indexOf("bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE") in
                0 until hide.indexOf("bars.hide(WindowInsetsCompat.Type.systemBars())"),
            hide
        )
        val dispose = effect.substringAfter("onDispose {\n")
        val rule = dispose.indexOf("if (!takesOver.value) {")
        assertTrue(rule in 0 until dispose.indexOf("bars.show(WindowInsetsCompat.Type.systemBars())"), dispose)
        assertFalse("isChangingConfigurations" in bars, bars)
        assertTrue("bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT" in dispose, dispose)
        listOf("FLAG_KEEP_SCREEN_ON", "requestedOrientation", "addFlags", "clearFlags", "attributes").forEach { assertFalse(it in bars, it) }
    }

    // Final review B.M1: a request that selects another tab (the bubble's start, the recording folder) closes an open grid first, so the
    // tab it selects is the one shown and the grid does not connect behind it.
    @Test fun aTabRequestClosesAnOpenGridFirst() {
        val main = body(content, "private fun MainContent(")
        listOf(
            "overlayAutoStart.requestFlow.collect", "overlayAutoStart.recordingRequestFlow.collect", "recordingFolderRequest.requestFlow.collect"
        ).forEach { flow ->
            val collect = main.substringAfter(flow).substringBefore("\n    }")
            assertTrue(collect.indexOf("viewGridController.close()") in 0 until collect.indexOf("selectedTab.value ="), "$flow: $collect")
        }
    }

    // Final review B.M3: a thumbnail is decoded at the tile's size from its declared bounds; an oversized or broken one is no thumbnail.
    @Test fun aThumbnailIsDecodedWithinBounds() {
        assertTrue("decodeThumbnail(bytes, " in body(tile, "private fun Thumbnail("))
        val decode = body(tile, "private fun decodeThumbnail(")
        listOf("inJustDecodeBounds = true", "thumbnailSampleSize(", "inSampleSize = ", "catch (cause: OutOfMemoryError)", "catch (cause: Exception)")
            .forEach { assertTrue(it in decode, "missing $it in: $decode") }
    }

    // Final review B.M4: the app's drawables shadow no drawable of a library module beyond those that did so in 1.12.2: the merge would
    // give the module the app's copy.
    @Test fun theAppsDrawablesShadowNoModulesNewly() {
        val app = listOf("src/main/res/drawable", "app/src/main/res/drawable").map(::File).first { it.isDirectory }.list()!!.toSet()
        val shadowed = listOf("rtsp", "webrtc", "usbgrabber", "recording", "whep", "common").flatMap { module ->
            val dir = listOf("$module/src/main/res/drawable", "../$module/src/main/res/drawable").map(::File).firstOrNull { it.isDirectory }
            dir?.list()?.filter { it in app }.orEmpty()
        }.toSet()
        val in1122 = setOf("check_small_24px.xml", "close_24px.xml", "mic_24px.xml", "mic_off_24px.xml", "volume_off_24px.xml", "chevron_right_24px.xml")
        assertEquals(in1122, shadowed)
        assertTrue("R.drawable.grid_play_24px" in tile)
    }

    @Test fun theGridSitsUnderEveryFullScreenAndOverTheTabs() {
        val order = listOf(
            "MainContent(", "ViewEditorHost(", "ViewGridHost(", "RecordingsScreenHost(", "UsbGrabberFullScreenPreviewHost(modifier",
            "StreamFullScreenHost(modifier", "FullScreensSettled()"
        ).map { content.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted(), "$order")
        val covered = content.substringAfter("tabsCovered = ").substringBefore("modifier = modifier")
        assertTrue("gridOpen.value != null" in covered, covered)
        assertTrue("val gridOpen = viewGridController.state.collectAsStateWithLifecycle()" in content)
        assertTrue("PreviewTabContent(covered = tabsCovered, listState = previewListState, modifier = Modifier.fillMaxSize())" in content)
    }
}
