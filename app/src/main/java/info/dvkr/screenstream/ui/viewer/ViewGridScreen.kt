package info.dvkr.screenstream.ui.viewer

import android.content.Context
import android.content.res.Configuration
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.ui.preview.FullScreenWindow
import info.dvkr.screenstream.ui.preview.rememberFloatingWindowRequest
import info.dvkr.screenstream.viewer.StreamPreviewService
import info.dvkr.screenstream.viewer.grid.GridMachine
import info.dvkr.screenstream.viewer.grid.GridPages
import info.dvkr.screenstream.viewer.grid.GridState
import info.dvkr.screenstream.viewer.grid.TileLook
import info.dvkr.screenstream.viewer.grid.ViewGridController
import info.dvkr.screenstream.viewer.grid.pictureTiles
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * The open grid over the whole app, the tabs included, under the app's full screens; nothing while no grid is open. [covered]: one of
 * those full screens is over it (the single preview's while it shows its close message too): the grid lets go of its connections and
 * its tiles of their surfaces. [fullScreenOver]: the cover is one of the full screens that hide the system bars themselves.
 * [coveredNow]: [covered], read now; the screen takes it when it comes back from the background, before it has composed a full screen
 * opened meanwhile.
 */
@Composable
internal fun ViewGridHost(
    covered: Boolean, fullScreenOver: Boolean, coveredNow: () -> Boolean, modifier: Modifier = Modifier, controller: ViewGridController = koinInject()
) {
    val state = controller.state.collectAsStateWithLifecycle().value ?: return
    ViewGridScreen(
        state = state, covered = covered, fullScreenOver = fullScreenOver, coveredNow = coveredNow, controller = controller, modifier = modifier
    )
}

@Composable
private fun ViewGridScreen(
    state: GridState, covered: Boolean, fullScreenOver: Boolean, coveredNow: () -> Boolean, controller: ViewGridController,
    modifier: Modifier = Modifier
) {
    val link = remember(controller) { GridScreenLink(ControllerCommands(controller)) }
    val activity = LocalActivity.current
    val configuration = LocalConfiguration.current
    val perPage = GridPages.tilesPerPage(configuration.smallestScreenWidthDp)
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val fullScreen = GridFullScreen.of(configuration.smallestScreenWidthDp, landscape, multiWindow = activity?.isInMultiWindowMode == true)
    val enlarged = state.enlarged
    val barHidden = fullScreen || enlarged != null

    // A rotation recreates the activity: the grid stays in the foreground, so its connections live through it.
    LifecycleStartEffect(link) {
        link.started(covered = coveredNow(), perPage = perPage)
        onStopOrDispose { link.stopped(changingConfigurations = activity?.isChangingConfigurations == true) }
    }
    LaunchedEffect(covered) { link.covered(covered) }
    LaunchedEffect(perPage) { link.perPage(perPage) }
    LaunchedEffect(link) { controller.state.collect { link.sync() } }
    BackHandler { controller.back() }
    if (!covered) KeepScreenOn()
    // An enlarged tile: landscape, the system bars hidden and the screen kept on, as on the single preview's full screen, which replaces it
    // ([FullScreenWindow]). Here, not in the pager, so a relaunched activity opens it again before FullScreensSettled.
    if (enlarged != null) FullScreenWindow(controller) { controller.shrink() }
    GridSystemBars(hidden = GridFullScreen.hidesBars(fullScreen, covered, enlarged != null), fullScreenTakesOver = fullScreenOver || enlarged != null)

    // "Window": once the window was asked for, the app goes to the back as from the single preview's full screen, and the tile shrinks
    // after that call: the orientation its full screen gives back lands while the task leaves, as on that full screen.
    val windowAsked = controller.windowAsked.collectAsStateWithLifecycle()
    LaunchedEffect(windowAsked.value) {
        if (!windowAsked.value) return@LaunchedEffect
        controller.consumeWindowAsked()
        if (activity is SingleActivity) activity.moveToBackForFloatingWindow() else activity?.moveTaskToBack(true)
        controller.shrink()
    }
    val currentEnlarged = rememberUpdatedState(enlarged)
    val showWindow = rememberFloatingWindowRequest(show = { currentEnlarged.value?.let(controller::window) })

    val pages = GridPages.pageCount(state.tiles.size, state.perPage)
    val pagerState = rememberPagerState(initialPage = state.page) { pages }
    val shownState = rememberUpdatedState(state)
    LaunchedEffect(pagerState, link) {
        snapshotFlow { Triple(pagerState.settledPage, pagerState.isScrollInProgress, shownState.value.page) }.collect { (settled, scrolling) ->
            link.pager(settled, scrolling)?.let { pagerState.scrollToPage(it) }
        }
    }

    Surface(
        modifier = modifier, color = if (barHidden) Color.Black else MaterialTheme.colorScheme.surface,
        contentColor = if (barHidden) Color.White else MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            if (!barHidden) GridBar(name = state.name, pages = pages, pagerState = pagerState, onBack = controller::close)
            when {
                state.readFailed -> GridMessage(text = stringResource(id = R.string.app_view_load_error), error = true) {
                    TextButton(onClick = controller::retry, modifier = Modifier.padding(top = 8.dp)) {
                        Text(text = stringResource(id = R.string.app_preview_retry), maxLines = 1)
                    }
                }

                !state.loaded -> GridMessage(text = null, error = false) { CircularProgressIndicator() }

                state.tiles.isEmpty() -> GridMessage(text = stringResource(id = R.string.app_grid_empty), error = false) {}

                else -> GridPager(
                    state = state, covered = covered, pagerState = pagerState, controller = controller,
                    onWindow = showWindow.takeIf { StreamPreviewService.isWindowSupported }, modifier = Modifier.weight(1F)
                )
            }
        }
    }
}

/** [onWindow]: "Window" of the enlarged tile, where the floating window exists. */
@Composable
private fun GridPager(
    state: GridState, covered: Boolean, pagerState: PagerState, controller: ViewGridController, onWindow: (() -> Unit)?, modifier: Modifier = Modifier
) {
    val drawn = controller.drawnSurfaces.collectAsStateWithLifecycle()
    val failed = controller.failedSurfaces.collectAsStateWithLifecycle()
    val thumbnails = controller.thumbnails.collectAsStateWithLifecycle()
    val pictures = pictureTiles(state, covered)
    val soundKey = state.sound
    val fontScale = LocalDensity.current.fontScale

    // The page next to the one shown, during a swipe, is composed too, without pictures: its tiles get surfaces once it is the grid's page.
    HorizontalPager(
        state = pagerState, modifier = modifier.background(Color.Black), beyondViewportPageCount = 0, userScrollEnabled = state.enlarged == null,
        key = { it }
    ) { page ->
        val pageTiles = GridPages.indices(page, state.tiles.size, state.perPage).map { state.tiles[it] }
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val (cellWidth, cellHeight) = TileChrome.cell(maxWidth.value, maxHeight.value, pageTiles.size)
            val chrome = TileChrome.of(cellWidth, cellHeight, fontScale)
            val textLines = chrome.textLines(cellHeight, fontScale)
            val enlargedChrome = TileChrome.of(maxWidth.value, maxHeight.value, fontScale)
            val enlargedAt = pageTiles.indexOfFirst { it.key == state.enlarged }.takeIf { it >= 0 }
            PageLayout(count = pageTiles.size, portrait = maxHeight > maxWidth, enlarged = enlargedAt) {
                pageTiles.forEach { tile ->
                    key(tile.key) {
                        val enlarged = tile.key == state.enlarged
                        val shown = page == state.page && state.active && state.enlarged == null
                        val under = state.enlarged != null && !enlarged
                        GridTileView(
                            tile = tile,
                            look = TileLook.of(tile, sound = soundKey),
                            picture = tile.key in pictures,
                            tappable = TileLook.tappable(tile, shown = shown, enlarged = enlarged),
                            enlarged = enlarged,
                            chrome = if (enlarged) enlargedChrome else chrome,
                            textLines = if (enlarged) enlargedChrome.textLines(maxHeight.value, fontScale) else textLines,
                            drawnSurfaces = drawn.value,
                            failedSurfaces = failed.value,
                            thumbnail = thumbnails.value[tile.key],
                            onWindow = onWindow?.takeIf { enlarged && GridMachine.windowable(tile) },
                            controller = controller,
                            // Under the enlarged tile, still playing: no target for TalkBack either.
                            modifier = Modifier.padding(1.dp).then(if (under) Modifier.clearAndSetSemantics { } else Modifier)
                        )
                    }
                }
            }
        }
    }
}

/**
 * A page's tiles as the panel lays them out, each in its cell by its place; the tile [enlarged] (its place) over the whole page, above the
 * others. The tiles are one keyed list, so a tile that changes place or size keeps its composition and its TextureView.
 */
@Composable
private fun PageLayout(count: Int, portrait: Boolean, enlarged: Int?, tiles: @Composable () -> Unit) {
    val shape = GridPages.shape(count, portrait)
    Layout(content = tiles, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val cellWidth = constraints.maxWidth / shape.columns
        val cellHeight = constraints.maxHeight / shape.rows
        val placeables = measurables.mapIndexed { index, tile ->
            if (index == enlarged) tile.measure(Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
            else tile.measure(Constraints.fixed(cellWidth, cellHeight))
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeables.forEachIndexed { index, tile ->
                if (index == enlarged) tile.placeRelative(0, 0, zIndex = 1F)
                else tile.placeRelative((index % shape.columns) * cellWidth, (index / shape.columns) * cellHeight)
            }
        }
    }
}

@Composable
private fun GridBar(name: String, pages: Int, pagerState: PagerState, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(painter = painterResource(R.drawable.arrow_back_24px), contentDescription = stringResource(id = R.string.app_preview_close))
        }
        Text(
            text = name,
            modifier = Modifier
                .weight(1F)
                .padding(start = 12.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontSize = 18.sp,
            style = MaterialTheme.typography.titleMedium
        )
        if (pages > 1) {
            val page = pagerState.currentPage
            IconButton(onClick = { scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) } }, enabled = page > 0) {
                Icon(
                    painter = painterResource(R.drawable.chevron_right_24px),
                    contentDescription = stringResource(id = R.string.app_grid_previous),
                    modifier = Modifier.rotate(180F)
                )
            }
            val description = stringResource(id = R.string.app_grid_page_description, page + 1, pages)
            Text(
                text = stringResource(id = R.string.app_grid_page, page + 1, pages),
                modifier = Modifier.semantics {
                    contentDescription = description
                    liveRegion = LiveRegionMode.Polite
                },
                style = MaterialTheme.typography.labelLarge
            )
            IconButton(onClick = { scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) } }, enabled = page < pages - 1) {
                Icon(painter = painterResource(R.drawable.chevron_right_24px), contentDescription = stringResource(id = R.string.app_grid_next))
            }
        }
    }
}

@Composable
private fun GridMessage(text: String?, error: Boolean, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (text != null) {
            Text(text = text, color = if (error) MaterialTheme.colorScheme.error else Color.Unspecified, textAlign = TextAlign.Center)
        }
        content()
    }
}

// A view attribute, not a window flag: it holds only while this view is on screen, and the full screens' window flag stays theirs.
// A resume can make it the window's own flag (Android 11's ActivityThread.handleResumeActivity sends ViewRootImpl's attributes, the
// view's flag included, back as the window's), which would outlast the view: the window's own attributes go back when the view goes.
@Composable
private fun KeepScreenOn() {
    AndroidView(factory = { ScreenOnView(it) }, modifier = Modifier.size(0.dp))
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        onDispose { window?.let { it.attributes = it.attributes } }
    }
}

/**
 * Holds the screen on while attached. The flag is set after the attach and cleared at the detach, so each is a change the window applies.
 * A view attached with the flag already set during a new window's first traversal (the activity recreated, the grid in its first
 * composition) is counted without being applied, and later recounts see no change (`ViewRootImpl.collectViewAttributes`).
 */
internal open class ScreenOnView(context: Context) : View(context) {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        keepScreenOn = true
    }

    override fun onDetachedFromWindow() {
        keepScreenOn = false
        super.onDetachedFromWindow()
    }
}

/** The controller as the screen uses it. */
internal interface GridCommands {
    val state: GridState?
    fun setForeground(foreground: Boolean)
    fun setCovered(covered: Boolean)
    fun setPerPage(perPage: Int)
    fun showPage(index: Int)
}

private class ControllerCommands(private val controller: ViewGridController) : GridCommands {
    override val state: GridState? get() = controller.state.value
    override fun setForeground(foreground: Boolean) = controller.setForeground(foreground)
    override fun setCovered(covered: Boolean) = controller.setCovered(covered)
    override fun setPerPage(perPage: Int) = controller.setPerPage(perPage)
    override fun showPage(index: Int) = controller.showPage(index)
}

/**
 * What the screen tells the open grid. Whenever the grid holds another foreground, cover or page size than the screen's — also a grid
 * just opened, which starts in the background, and one opened over another — the screen's value is sent, the ones that stop the grid
 * first and the ones that start it last; nothing before the screen knows all three (it does once started), nothing on a configuration
 * change, nothing to a grid that is gone. The pager's page is sent once each time it comes to rest on another page; a page the grid moves
 * to itself moves the pager. Relies on the controller taking a command in place (the main thread, as its dispatcher).
 */
internal class GridScreenLink(private val commands: GridCommands) {
    private var foreground: Boolean? = null
    private var covered: Boolean? = null
    private var perPage: Int? = null
    private var settledSeen: Int? = null

    /**
     * [covered]: whether a full screen is over the grid now, which the screen may not have composed yet; [perPage]: the screen's page size.
     * Both here: in a relaunched activity's first apply the lifecycle replays ON_START and then ON_RESUME (where "Window"'s permission
     * request ends) before any LaunchedEffect runs, so the grid is in front by then.
     */
    fun started(covered: Boolean, perPage: Int) {
        this.covered = covered
        this.perPage = perPage
        foreground = true
        sync()
    }

    fun stopped(changingConfigurations: Boolean) {
        if (changingConfigurations) return
        foreground = false
        sync()
    }

    fun covered(value: Boolean) {
        covered = value
        sync()
    }

    fun perPage(value: Int) {
        perPage = value
        sync()
    }

    fun sync() {
        val foreground = foreground ?: return
        val covered = covered ?: return
        val perPage = perPage ?: return
        if (covered && commands.state?.covered == false) commands.setCovered(true)
        if (!foreground && commands.state?.foreground == true) commands.setForeground(false)
        commands.state?.let { if (it.perPage != perPage) commands.setPerPage(perPage) }
        if (!covered && commands.state?.covered == true) commands.setCovered(false)
        if (foreground && commands.state?.foreground == false) commands.setForeground(true)
    }

    /** The pager's [settled] page and whether it scrolls; the page it must scroll to, if any. */
    fun pager(settled: Int, scrolling: Boolean): Int? {
        val state = commands.state ?: return null
        if (scrolling) return null
        if (settled != settledSeen) {
            settledSeen = settled
            if (state.page != settled) commands.showPage(settled)
        }
        return commands.state?.page?.takeIf { it != settled }
    }
}
