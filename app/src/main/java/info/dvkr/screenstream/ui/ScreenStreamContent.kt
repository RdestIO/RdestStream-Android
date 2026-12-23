package info.dvkr.screenstream.ui

import android.Manifest
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.EaseIn
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowSize
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldLayout
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toIntRect
import androidx.compose.ui.unit.toRect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessStarted
import androidx.window.core.layout.WindowSizeClass
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.isPermissionGranted
import info.dvkr.screenstream.localrecording.RecordingFolderRequest
import info.dvkr.screenstream.network.LocalNetworkPermission
import info.dvkr.screenstream.notification.NotificationPermission
import info.dvkr.screenstream.overlay.OverlayAutoStart
import info.dvkr.screenstream.ui.preview.FullScreensSettled
import info.dvkr.screenstream.ui.preview.UsbGrabberFullScreenPreviewHost
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewViewModel
import info.dvkr.screenstream.ui.recordings.RecordingsScreenHost
import info.dvkr.screenstream.ui.recordings.RecordingsScreenRequest
import info.dvkr.screenstream.ui.tabs.about.AboutTabContent
import info.dvkr.screenstream.ui.tabs.exit.ExitTabContent
import info.dvkr.screenstream.ui.tabs.preview.PreviewTabContent
import info.dvkr.screenstream.ui.tabs.preview.PreviewTabRequest
import info.dvkr.screenstream.ui.tabs.settings.SettingsTabContent
import info.dvkr.screenstream.ui.tabs.stream.StreamTabContent
import info.dvkr.screenstream.ui.viewer.StreamFullScreenHost
import info.dvkr.screenstream.ui.viewer.ViewEditorHost
import info.dvkr.screenstream.ui.viewer.ViewGridHost
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.grid.ViewGridController
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import kotlinx.coroutines.flow.StateFlow
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
internal fun ScreenStreamContent(
    updateFlow: StateFlow<((Boolean) -> Unit)?>,
    modifier: Modifier = Modifier,
    recordingsScreenRequest: RecordingsScreenRequest = koinInject(),
    usbGrabberPreviewViewModel: UsbGrabberPreviewViewModel = koinViewModel(),
    streamPreviewController: StreamPreviewController = koinInject(),
    viewEditorRequest: ViewEditorRequest = koinInject(),
    viewGridController: ViewGridController = koinInject()
) {
    // The screens drawn below over the whole app, the tabs included.
    val recordingsOpen = recordingsScreenRequest.isOpen.collectAsStateWithLifecycle()
    val grabberFullScreen = usbGrabberPreviewViewModel.fullScreen.collectAsStateWithLifecycle()
    val streamFullScreen = streamPreviewController.fullScreen.collectAsStateWithLifecycle()
    val streamPreview = streamPreviewController.ui.collectAsStateWithLifecycle()
    val editorOpen = viewEditorRequest.target.collectAsStateWithLifecycle()
    val gridOpen = viewGridController.state.collectAsStateWithLifecycle()
    Box(modifier = Modifier.fillMaxSize()) {
        MainContent(
            tabsCovered = recordingsOpen.value || grabberFullScreen.value || (streamFullScreen.value && streamPreview.value != null) ||
                    editorOpen.value != null || gridOpen.value != null,
            modifier = modifier
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .fillMaxSize()
        )
        ViewEditorHost(modifier = Modifier.fillMaxSize())
        // Covered also while the single preview's full screen shows its close message: the grid connects again after it.
        ViewGridHost(
            covered = recordingsOpen.value || grabberFullScreen.value || streamFullScreen.value,
            fullScreenOver = grabberFullScreen.value || streamFullScreen.value,
            coveredNow = {
                recordingsScreenRequest.isOpen.value || usbGrabberPreviewViewModel.fullScreen.value || streamPreviewController.fullScreen.value
            },
            modifier = Modifier.fillMaxSize()
        )
        RecordingsScreenHost(modifier = Modifier.fillMaxSize())
        // Over everything, the navigation included, while it is open; edge to edge, the system bars hidden.
        UsbGrabberFullScreenPreviewHost(modifier = Modifier.fillMaxSize())
        StreamFullScreenHost(modifier = Modifier.fillMaxSize())
        // After both hosts: whatever they opened again in this composition is known by then.
        FullScreensSettled()
    }

    val updateFlowState = updateFlow.collectAsStateWithLifecycle()
    if (updateFlowState.value != null) {
        AppUpdateRequestUI(
            onConfirmButtonClick = { updateFlowState.value?.invoke(true) },
            onDismissButtonClick = { updateFlowState.value?.invoke(false) }
        )
    }

    val context = LocalContext.current
    val isNotificationPermissionMissing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.isPermissionGranted(Manifest.permission.POST_NOTIFICATIONS).not()
    val localNetworkPermissionEnabled = rememberSaveable {
        mutableStateOf(isNotificationPermissionMissing.not())
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        NotificationPermission(onCanRequestNextPermissionChange = { localNetworkPermissionEnabled.value = it })
    }
    if (Build.VERSION.SDK_INT >= 37) {
        LocalNetworkPermission(enabled = localNetworkPermissionEnabled.value)
    }
}

internal enum class AppTabs(
    @field:DrawableRes internal val image: Int,
    @field:DrawableRes internal val imageSelected: Int,
    @field:StringRes internal val label: Int
) {
    STREAM(R.drawable.stream_24px, R.drawable.stream_24px, R.string.app_tab_stream),
    PREVIEW(R.drawable.live_tv_24px, R.drawable.live_tv_24px, R.string.app_tab_preview),
    SETTINGS(R.drawable.settings_24px, R.drawable.settings_filled_24px, R.string.app_tab_settings),
    ABOUT(R.drawable.info_24px, R.drawable.info_filled_24px, R.string.app_tab_about),
    EXIT(R.drawable.close_24px, R.drawable.close_24px, R.string.app_tab_exit)
}

@Composable
private fun MainContent(
    tabsCovered: Boolean,
    modifier: Modifier = Modifier,
    overlayAutoStart: OverlayAutoStart = koinInject(),
    recordingFolderRequest: RecordingFolderRequest = koinInject(),
    previewTabRequest: PreviewTabRequest = koinInject(),
    viewGridController: ViewGridController = koinInject()
) {
    val selectedTab = rememberSaveable { mutableStateOf(AppTabs.STREAM) }
    // Here, above the tab switch: the tab leaves the composition when another one is selected.
    val previewListState = rememberLazyListState()

    // A request for another tab closes an open grid first: the tab it selects is the one shown, and the grid connects nothing behind it.
    LaunchedEffect(Unit) {
        overlayAutoStart.requestFlow.collect { requested ->
            if (requested) {
                viewGridController.close()
                selectedTab.value = AppTabs.STREAM
            }
        }
    }
    LaunchedEffect(Unit) {
        overlayAutoStart.recordingRequestFlow.collect { requested ->
            if (requested) {
                viewGridController.close()
                selectedTab.value = AppTabs.STREAM
            }
        }
    }
    LaunchedEffect(Unit) {
        recordingFolderRequest.requestFlow.collect { requested ->
            if (requested) {
                viewGridController.close()
                selectedTab.value = AppTabs.SETTINGS
            }
        }
    }
    LaunchedEffect(Unit) {
        previewTabRequest.requestFlow.collect { requested ->
            if (requested) {
                selectedTab.value = AppTabs.PREVIEW
                previewTabRequest.consume()
            }
        }
    }

    BackHandler(enabled = selectedTab.value != AppTabs.STREAM) { selectedTab.value = AppTabs.STREAM }

    val layoutType = with(currentWindowAdaptiveInfo()) {
        when {
            windowPosture.isTabletop -> NavigationSuiteType.NavigationBar
            windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) -> NavigationSuiteType.NavigationRail
            else -> NavigationSuiteType.NavigationBar
        }
    }

    val windowSize = currentWindowSize()
    val contentBoundsInWindow = remember(windowSize) { mutableStateOf(windowSize.toIntRect().toRect()) }

    Surface(
        modifier = modifier,
        color = NavigationSuiteScaffoldDefaults.containerColor,
        contentColor = NavigationSuiteScaffoldDefaults.contentColor
    ) {
        NavigationSuiteScaffoldLayout(
            navigationSuite = {
                when (layoutType) {
                    NavigationSuiteType.NavigationBar -> NavigationBar {
                        AppTabs.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = selectedTab.value == tab,
                                onClick = dropUnlessStarted { selectedTab.value = tab },
                                icon = {
                                    Icon(
                                        painter = painterResource(if (selectedTab.value == tab) tab.imageSelected else tab.image),
                                        null
                                    )
                                },
                                modifier = Modifier.padding(horizontal = 4.dp),
                                label = { Text(text = stringResource(tab.label)) },
                            )
                        }
                    }

                    NavigationSuiteType.NavigationRail -> NavigationRail {
                        Spacer(Modifier.weight(0.5f))
                        AppTabs.entries.forEach { tab ->
                            NavigationRailItem(
                                selected = selectedTab.value == tab,
                                onClick = dropUnlessStarted { selectedTab.value = tab },
                                icon = {
                                    Icon(
                                        painter = painterResource(if (selectedTab.value == tab) tab.imageSelected else tab.image),
                                        null
                                    )
                                },
                                modifier = Modifier.padding(vertical = 4.dp),
                                label = { Text(text = stringResource(tab.label)) }
                            )
                        }
                        Spacer(Modifier.weight(1f))
                    }

                    else -> throw UnsupportedOperationException("Unsupported NavigationSuiteType: $layoutType")
                }
            },
            layoutType = layoutType
        ) {
            AnimatedContent(
                targetState = selectedTab.value,
                modifier = Modifier.onPlaced { contentBoundsInWindow.value = it.boundsInWindow() },
                transitionSpec = {
                    fadeIn(animationSpec = tween(300, delayMillis = 90, easing = EaseIn))
                        .togetherWith(fadeOut(animationSpec = tween(150, easing = EaseOut)))
                },
                label = "TabContent"
            ) { tab ->
                when (tab) {
                    // The update banner on the Stream tab opens the About tab, where the whole update
                    // flow lives - selectedTab is owned here, so it is handed down as a callback.
                    AppTabs.STREAM -> StreamTabContent(
                        boundsInWindow = contentBoundsInWindow.value,
                        onOpenAboutTab = { selectedTab.value = AppTabs.ABOUT },
                        modifier = Modifier.fillMaxSize()
                    )
                    AppTabs.PREVIEW -> PreviewTabContent(covered = tabsCovered, listState = previewListState, modifier = Modifier.fillMaxSize())
                    AppTabs.SETTINGS -> SettingsTabContent(contentBoundsInWindow.value, modifier = Modifier.fillMaxSize())
                    AppTabs.ABOUT -> AboutTabContent(modifier = Modifier.fillMaxSize())
                    AppTabs.EXIT -> ExitTabContent(modifier = Modifier.fillMaxSize())
                }
            }
        }
    }

    val view = LocalView.current
    if (view.isInEditMode.not()) {
        val statusBarColor = MaterialTheme.colorScheme.background

        val navigationBarColor = if (layoutType != NavigationSuiteType.NavigationBar) MaterialTheme.colorScheme.background
        else NavigationBarDefaults.containerColor

        SideEffect {
            (view.context as ComponentActivity).apply {
                enableEdgeToEdge(statusBarColor = statusBarColor, navigationBarColor = navigationBarColor)
                window.decorView.setBackgroundColor(statusBarColor.toArgb())
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppUpdateRequestUI(
    onConfirmButtonClick: () -> Unit,
    onDismissButtonClick: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissButtonClick,
        shape = MaterialTheme.shapes.medium,
        dragHandle = null
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(painter = painterResource(R.drawable.ic_notification_small_24dp), contentDescription = null)
            Text(
                text = stringResource(id = R.string.app_activity_update_dialog_title),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp + 24.dp),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium
            )
        }
        Text(
            text = stringResource(id = R.string.app_activity_update_dialog_message),
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
        )
        Row(
            modifier = Modifier
                .padding(end = 16.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = onDismissButtonClick,
                modifier = Modifier.padding(end = 16.dp)
            ) {
                Text(text = stringResource(id = android.R.string.cancel))
            }
            TextButton(onClick = onConfirmButtonClick) {
                Text(text = stringResource(id = R.string.app_activity_update_dialog_restart))
            }
        }
    }
}
