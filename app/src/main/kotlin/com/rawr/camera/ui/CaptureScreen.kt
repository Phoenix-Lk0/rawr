package com.rawr.camera.ui

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.rawr.camera.architecture.CaptureDispatch
import com.rawr.camera.architecture.CaptureFilmEvent
import com.rawr.camera.architecture.CaptureQuickEvent
import com.rawr.camera.model.ViewfinderQuickState
import com.rawr.camera.model.CaptureUiState
import com.rawr.camera.model.FilmSimQuickState
import com.rawr.camera.model.RenderProfileQuickState
import com.rawr.camera.model.monitorProjection

@Composable
fun CaptureScreen(
    state: CaptureUiState,
    dispatch: CaptureDispatch,
    modifier: Modifier = Modifier,
    preview: CapturePreview = CapturePreview(),
    monitor: @Composable () -> Unit = { ExposureMonitor(state.monitorProjection()) },
    renderProfiles: RenderProfileQuickState = RenderProfileQuickState(),
    onSelectRenderProfile: (com.rawr.camera.model.RenderProfileSelection) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    latestImageUri: Uri? = null,
    onOpenLatestImage: () -> Unit = {},
    onOpenRenderer: () -> Unit = {},
    onOpenFilmSimSettings: () -> Unit = {},
    onOpenMultiframeSettings: () -> Unit = {},
    onOpenLensSettings: (String) -> Unit = {},
    filmQuick: FilmSimQuickState? = null,
    onFilmEvent: (CaptureFilmEvent) -> Unit = {},
    quick: ViewfinderQuickState = ViewfinderQuickState(),
    onQuickEvent: (CaptureQuickEvent) -> Unit = {},
    videoControls: VideoControlState = VideoControlState(),
    onToggleVideoRecording: () -> Unit = {}
) {
    val haptics = rememberCaptureHaptics()
    val controlHelp = remember { ControlHelpState() }
    CompositionLocalProvider(
        LocalControlSurfaceStyle provides state.controlSurfaceStyle,
        LocalCaptureHaptics provides haptics,
        LocalControlHelp provides controlHelp,
        // The capture screen is a fixed instrument layout: system font size would push labels out of their
        // buttons ("RAWR …", "PARA"). Settings and dialogs keep following it.
        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
            androidx.compose.ui.platform.LocalDensity.current.density,
            fontScale = 1f
        )
    ) {
        CaptureStateHaptics(state)
        Surface(modifier.fillMaxSize(), color = CaptureColors.Background) {
            PhysicalCaptureLayout(
                state = state,
                dispatch = dispatch,
                preview = preview,
                monitor = monitor,
                renderProfiles = renderProfiles,
                onSelectRenderProfile = onSelectRenderProfile,
                onOpenSettings = onOpenSettings,
                latestImageUri = latestImageUri,
                onOpenLatestImage = onOpenLatestImage,
                onOpenRenderer = onOpenRenderer,
                onOpenFilmSimSettings = onOpenFilmSimSettings,
                onOpenMultiframeSettings = onOpenMultiframeSettings,
                onOpenLensSettings = onOpenLensSettings,
                filmQuick = filmQuick,
                onFilmEvent = onFilmEvent,
                quick = quick,
                onQuickEvent = onQuickEvent,
                videoControls = videoControls,
                onToggleVideoRecording = onToggleVideoRecording,
                modifier =
                    Modifier
                        .fillMaxSize()
                        // Full screen (DockLayout.fullscreen): the status bar is hidden; its strip stays, as the room
                        // around the front camera's hole.
                        .then(
                            if (DockLayout.fullscreen) Modifier.windowInsetsPadding(
                                androidx.compose.foundation.layout.WindowInsets.displayCutout
                                    .only(androidx.compose.foundation.layout.WindowInsetsSides.Top)
                            ) else Modifier.statusBarsPadding()
                        )
                        .navigationBarsPadding()
            )
            // Rawr 17U fork: the first start's choice of capture screen and colour, over the live screen.
            FirstRunChooser()
            EditHint()
        }
    }
}
