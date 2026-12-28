package com.framemark.cx

import androidx.camera.view.PreviewView
import android.view.GestureDetector
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import android.view.Surface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
private fun CameraControlLabel(text: String, rotationDegrees: Float) {
    Text(text = text, modifier = Modifier.rotateLayoutToGravity(rotationDegrees))
}

/**
 * Rotates only the label while swapping its measured bounds for quarter turns.
 * The parent Button keeps its normal orientation and touch target, matching the
 * control-layout approach used by Jetpack Camera App.
 */
private fun Modifier.rotateLayoutToGravity(rotationDegrees: Float): Modifier =
    layout { measurable, constraints ->
        val normalized = ((rotationDegrees % 360f) + 360f) % 360f
        val swapAxes = normalized == 90f || normalized == 270f
        val childConstraints = if (swapAxes) {
            val swappedMaxWidth = if (constraints.hasBoundedHeight) {
                constraints.maxHeight
            } else {
                constraints.maxWidth
            }
            val swappedMaxHeight = if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                constraints.maxHeight
            }
            Constraints(
                minWidth = constraints.minHeight.coerceAtMost(swappedMaxWidth),
                maxWidth = swappedMaxWidth,
                minHeight = constraints.minWidth.coerceAtMost(swappedMaxHeight),
                maxHeight = swappedMaxHeight
            )
        } else {
            constraints
        }
        val placeable = measurable.measure(childConstraints)
        val layoutWidth = if (swapAxes) placeable.height else placeable.width
        val layoutHeight = if (swapAxes) placeable.width else placeable.height
        layout(layoutWidth, layoutHeight) {
            val offsetX = (layoutWidth - placeable.width) / 2
            val offsetY = (layoutHeight - placeable.height) / 2
            placeable.placeWithLayer(offsetX, offsetY) {
                rotationZ = normalized
            }
        }
    }

/**
 * CameraX/PreviewView own preview crop and orientation transforms.
 * Do not apply a second manual rotation to the preview surface.
 */
@Composable
fun CameraPreview(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    var sessionState by remember {
        mutableStateOf<CameraXSession.State>(CameraXSession.State.Idle)
    }
    var targetRotation by remember { mutableStateOf(Surface.ROTATION_0) }
    var windowRotation by remember { mutableStateOf(Surface.ROTATION_0) }
    val isLandscape = targetRotation == Surface.ROTATION_90 ||
        targetRotation == Surface.ROTATION_270
    // Counter-rotate labels relative to the actual window, not the sensor alone.
    // If Android has already rotated the window, controls must not rotate twice.
    val physicalDegrees = when (targetRotation) {
        Surface.ROTATION_90 -> 270
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 90
        else -> 0
    }
    val windowDegrees = when (windowRotation) {
        Surface.ROTATION_90 -> 270
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 90
        else -> 0
    }
    val gravityDelta = ((windowDegrees - physicalDegrees) % 360 + 360) % 360
    val controlLabelRotation = when (gravityDelta) {
        90 -> 90f
        270 -> -90f
        else -> 0f
    }
    var orientationDiagnostic by remember { mutableStateOf("Sensor belum diuji") }
    var cameraStatus by remember { mutableStateOf<CameraConnectionStatus>(CameraConnectionStatus.Connecting) }
    var flashStatus by remember { mutableStateOf(CameraFlashStatus()) }
    var zoomStatus by remember { mutableStateOf(CameraZoomStatus()) }
    var exposureStatus by remember { mutableStateOf(CameraExposureStatus()) }
    var focusStatus by remember { mutableStateOf<Boolean?>(null) }
    val session = remember(context, lifecycleOwner, previewView) {
        CameraXSession(
            context = context,
            lifecycleOwner = lifecycleOwner,
            previewView = previewView,
            onStateChanged = { sessionState = it },
            onTargetRotationChanged = { targetRotation = it },
            onWindowRotationChanged = { windowRotation = it },
            onOrientationDiagnosticChanged = { orientationDiagnostic = it },
            onCameraStatusChanged = { cameraStatus = it },
            onFlashStatusChanged = { flashStatus = it },
            onZoomStatusChanged = { zoomStatus = it },
            onExposureStatusChanged = { exposureStatus = it },
            onFocusStatusChanged = { focusStatus = it }
        )
    }

    val tapGestureDetector = remember(context, session) {
        GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true

            override fun onSingleTapUp(event: MotionEvent): Boolean {
                session.focusAt(event.x, event.y)
                return true
            }
        })
    }

    DisposableEffect(session, lifecycleOwner, tapGestureDetector) {
        previewView.setOnTouchListener { _, event ->
            tapGestureDetector.onTouchEvent(event)
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    session.start()
                    session.onHostStarted()
                }
                Lifecycle.Event.ON_STOP -> session.onHostStopped()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        // addObserver dispatches the current lifecycle state; this also covers
        // owners that are already STARTED when this composable enters composition.
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            session.start()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            previewView.setOnTouchListener(null)
            session.stop()
        }
    }

    BoxWithConstraints(modifier = modifier.background(Color.Black)) {
        // Keep the host window and controls upright when system auto-rotate is off.
        // In that case, give the camera surface a landscape 4:3 frame instead of
        // asking a portrait-sized PreviewView to crop a landscape target rotation.
        val previewModifier = if (isLandscape && maxHeight > maxWidth) {
            Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
        } else {
            Modifier.fillMaxSize()
        }

        AndroidView(
            factory = { previewView },
            modifier = previewModifier
        )

        Text(
            text = when (val status = cameraStatus) {
                CameraConnectionStatus.Connecting -> "Menghubungkan kamera…"
                CameraConnectionStatus.Ready -> "Kamera siap"
                CameraConnectionStatus.WaitingForOtherApp -> "Kamera sedang digunakan aplikasi lain. Menunggu tersedia…"
                is CameraConnectionStatus.LensUnavailable -> if (
                    status.lensFacing == androidx.camera.core.CameraSelector.LENS_FACING_FRONT
                ) "Kamera depan tidak tersedia pada perangkat ini."
                else "Kamera belakang tidak tersedia pada perangkat ini."
                is CameraConnectionStatus.Unavailable -> when (status.errorCode) {
                    androidx.camera.core.CameraState.ERROR_STREAM_CONFIG ->
                        "Konfigurasi kamera gagal. Coba sambungkan ulang."
                    androidx.camera.core.CameraState.ERROR_CAMERA_DISABLED ->
                        "Kamera dinonaktifkan oleh kebijakan perangkat."
                    androidx.camera.core.CameraState.ERROR_CAMERA_FATAL_ERROR ->
                        "Terjadi error fatal pada layanan kamera. Perangkat mungkin perlu dimulai ulang."
                    androidx.camera.core.CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED ->
                        "Matikan mode Jangan Ganggu, lalu coba sambungkan ulang."
                    androidx.camera.core.CameraState.ERROR_CAMERA_REMOVED ->
                        "Perangkat kamera terputus atau tidak tersedia."
                    else -> "Kamera mengalami error (kode ${status.errorCode})."
                }
            },
            color = if (cameraStatus is CameraConnectionStatus.Ready) Color.Green else Color.White,
            modifier = Modifier.align(Alignment.TopStart).padding(12.dp)
        )

        if (cameraStatus is CameraConnectionStatus.Unavailable) {
            Button(
                onClick = session::retryCamera,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 44.dp)
            ) {
                Text("Coba sambungkan ulang")
            }
        }

        if (cameraStatus is CameraConnectionStatus.LensUnavailable) {
            Button(
                onClick = session::switchCamera,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 44.dp)
            ) {
                Text("Kembali ke kamera sebelumnya")
            }
        }

        if (focusStatus != null) {
            Text(
                text = if (focusStatus == true) "Fokus terkunci" else "Fokus tidak berhasil",
                color = if (focusStatus == true) Color.Green else Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp)
            )
        }

        Text(
            text = "Target ROTATION_${targetRotation * 90}\n$orientationDiagnostic",
            color = Color.White,
            modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)
        )

        when (val state = sessionState) {
            CameraXSession.State.Idle -> Unit
            CameraXSession.State.Starting -> CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = Color.White
            )
            CameraXSession.State.Running -> Unit
            CameraXSession.State.CapturingPhoto -> Text(
                text = "Mengambil foto…",
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp)
            )
            is CameraXSession.State.PhotoSaved -> Text(
                text = "Foto tersimpan: ${state.displayName}",
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
            )
            is CameraXSession.State.PhotoFailed -> Text(
                text = state.message,
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
            )
            CameraXSession.State.StartingVideo -> Text(
                text = "Menyiapkan rekaman…",
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
            )
            CameraXSession.State.RecordingVideo -> Text(
                text = "MEREKAM",
                color = Color.Red,
                modifier = Modifier.align(Alignment.TopCenter).padding(20.dp)
            )
            CameraXSession.State.PausedVideo -> Text(
                text = "REKAMAN DIJEDA",
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(20.dp)
            )
            CameraXSession.State.FinalizingVideo -> Column(
                modifier = Modifier.align(Alignment.TopCenter).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Text("Menyimpan video…", color = Color.White)
            }
            is CameraXSession.State.VideoSaved -> Text(
                text = "Video tersimpan: ${state.displayName}",
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
            )
            is CameraXSession.State.VideoFailed -> Text(
                text = state.message,
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
            )
            is CameraXSession.State.Failed -> Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = state.message,
                    color = Color.White
                )
                Button(onClick = session::start) {
                    Text("Coba lagi")
                }
            }
        }

        val canCapture = cameraStatus is CameraConnectionStatus.Ready &&
            (sessionState is CameraXSession.State.Running ||
                sessionState is CameraXSession.State.PhotoSaved ||
                sessionState is CameraXSession.State.PhotoFailed ||
                sessionState is CameraXSession.State.VideoSaved ||
                sessionState is CameraXSession.State.VideoFailed)

        if (isLandscape) {
            // Keep every interactive camera control together in the landscape
            // side rail. Button surfaces and touch targets stay unrotated.
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .heightIn(max = maxHeight - 16.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.58f))
                    .padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (cameraStatus is CameraConnectionStatus.Ready && exposureStatus.supported) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CameraControlLabel(
                            String.format(java.util.Locale.US, "EV %+.1f", exposureStatus.exposureEv),
                            controlLabelRotation
                        )
                        Box(modifier = Modifier.size(width = 48.dp, height = 104.dp)) {
                            Slider(
                                value = exposureStatus.index.toFloat(),
                                onValueChange = { session.setExposureCompensationIndex(it.toInt()) },
                                valueRange = exposureStatus.minIndex.toFloat()..exposureStatus.maxIndex.toFloat(),
                                steps = (exposureStatus.maxIndex - exposureStatus.minIndex - 1).coerceAtLeast(0),
                                enabled = sessionState != CameraXSession.State.StartingVideo &&
                                    sessionState != CameraXSession.State.FinalizingVideo,
                                modifier = Modifier.rotateLayoutToGravity(90f)
                            )
                        }
                    }
                }

                if (cameraStatus is CameraConnectionStatus.Ready &&
                    zoomStatus.maxZoomRatio > zoomStatus.minZoomRatio
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CameraControlLabel(
                            String.format(java.util.Locale.US, "Zoom %.1fx", zoomStatus.zoomRatio),
                            controlLabelRotation
                        )
                        Box(modifier = Modifier.size(width = 48.dp, height = 104.dp)) {
                            Slider(
                                value = zoomStatus.linearZoom.coerceIn(0f, 1f),
                                onValueChange = session::setLinearZoom,
                                valueRange = 0f..1f,
                                enabled = sessionState != CameraXSession.State.StartingVideo &&
                                    sessionState != CameraXSession.State.FinalizingVideo,
                                modifier = Modifier.rotateLayoutToGravity(90f)
                            )
                        }
                    }
                }

                if (flashStatus.hasFlashUnit &&
                    sessionState !is CameraXSession.State.Starting &&
                    sessionState !is CameraXSession.State.FinalizingVideo &&
                    sessionState !is CameraXSession.State.Failed &&
                    sessionState != CameraXSession.State.Idle
                ) {
                    if (sessionState != CameraXSession.State.RecordingVideo &&
                        sessionState != CameraXSession.State.PausedVideo &&
                        sessionState != CameraXSession.State.CapturingPhoto
                    ) {
                        val flashLabel = when (flashStatus.photoFlashMode) {
                            androidx.camera.core.ImageCapture.FLASH_MODE_AUTO -> "Flash: Auto"
                            androidx.camera.core.ImageCapture.FLASH_MODE_ON -> "Flash: Nyala"
                            else -> "Flash: Mati"
                        }
                        Button(
                            onClick = {
                                val nextMode = when (flashStatus.photoFlashMode) {
                                    androidx.camera.core.ImageCapture.FLASH_MODE_OFF ->
                                        androidx.camera.core.ImageCapture.FLASH_MODE_AUTO
                                    androidx.camera.core.ImageCapture.FLASH_MODE_AUTO ->
                                        androidx.camera.core.ImageCapture.FLASH_MODE_ON
                                    else -> androidx.camera.core.ImageCapture.FLASH_MODE_OFF
                                }
                                session.setPhotoFlashMode(nextMode)
                            }
                        ) { CameraControlLabel(flashLabel, controlLabelRotation) }
                    }
                    Button(onClick = { session.setTorchEnabled(!flashStatus.torchEnabled) }) {
                        CameraControlLabel(
                            if (flashStatus.torchEnabled) "Senter: Nyala" else "Senter: Mati",
                            controlLabelRotation
                        )
                    }
                }

                when (sessionState) {
                    CameraXSession.State.RecordingVideo -> {
                        Button(onClick = session::pauseRecording) {
                            CameraControlLabel("Pause", controlLabelRotation)
                        }
                        Button(onClick = session::stopRecording) {
                            CameraControlLabel("Stop", controlLabelRotation)
                        }
                    }
                    CameraXSession.State.PausedVideo -> {
                        Button(onClick = session::resumeRecording) {
                            CameraControlLabel("Lanjut", controlLabelRotation)
                        }
                        Button(onClick = session::stopRecording) {
                            CameraControlLabel("Stop", controlLabelRotation)
                        }
                    }
                    CameraXSession.State.StartingVideo,
                    CameraXSession.State.FinalizingVideo -> Unit
                    else -> if (canCapture) {
                        Button(onClick = session::switchCamera) {
                            CameraControlLabel("Balik kamera", controlLabelRotation)
                        }
                        Button(onClick = session::takePhoto) {
                            CameraControlLabel("Foto", controlLabelRotation)
                        }
                        Button(onClick = session::startRecording) {
                            CameraControlLabel("Rekam", controlLabelRotation)
                        }
                    }
                }
            }
        } else {
            // Portrait keeps the familiar bottom control strip and horizontal
            // adjustment sliders.
            if (cameraStatus is CameraConnectionStatus.Ready && exposureStatus.supported) {
                Column(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(start = 32.dp, end = 32.dp, bottom = 205.dp)
                ) {
                    CameraControlLabel(
                        String.format(java.util.Locale.US, "EV %+.1f", exposureStatus.exposureEv),
                        controlLabelRotation
                    )
                    Slider(
                        value = exposureStatus.index.toFloat(),
                        onValueChange = { session.setExposureCompensationIndex(it.toInt()) },
                        valueRange = exposureStatus.minIndex.toFloat()..exposureStatus.maxIndex.toFloat(),
                        steps = (exposureStatus.maxIndex - exposureStatus.minIndex - 1).coerceAtLeast(0),
                        enabled = sessionState != CameraXSession.State.StartingVideo &&
                            sessionState != CameraXSession.State.FinalizingVideo
                    )
                }
            }

            if (cameraStatus is CameraConnectionStatus.Ready &&
                zoomStatus.maxZoomRatio > zoomStatus.minZoomRatio
            ) {
                Column(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(start = 32.dp, end = 32.dp, bottom = 150.dp)
                ) {
                    CameraControlLabel(
                        String.format(java.util.Locale.US, "Zoom %.1fx", zoomStatus.zoomRatio),
                        controlLabelRotation
                    )
                    Slider(
                        value = zoomStatus.linearZoom.coerceIn(0f, 1f),
                        onValueChange = session::setLinearZoom,
                        valueRange = 0f..1f,
                        enabled = sessionState != CameraXSession.State.StartingVideo &&
                            sessionState != CameraXSession.State.FinalizingVideo
                    )
                }
            }

            if (flashStatus.hasFlashUnit &&
                sessionState !is CameraXSession.State.Starting &&
                sessionState !is CameraXSession.State.FinalizingVideo &&
                sessionState !is CameraXSession.State.Failed &&
                sessionState != CameraXSession.State.Idle
            ) {
                Row(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 92.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (sessionState != CameraXSession.State.RecordingVideo &&
                        sessionState != CameraXSession.State.PausedVideo &&
                        sessionState != CameraXSession.State.CapturingPhoto
                    ) {
                        val flashLabel = when (flashStatus.photoFlashMode) {
                            androidx.camera.core.ImageCapture.FLASH_MODE_AUTO -> "Flash: Auto"
                            androidx.camera.core.ImageCapture.FLASH_MODE_ON -> "Flash: Nyala"
                            else -> "Flash: Mati"
                        }
                        Button(
                            onClick = {
                                val nextMode = when (flashStatus.photoFlashMode) {
                                    androidx.camera.core.ImageCapture.FLASH_MODE_OFF ->
                                        androidx.camera.core.ImageCapture.FLASH_MODE_AUTO
                                    androidx.camera.core.ImageCapture.FLASH_MODE_AUTO ->
                                        androidx.camera.core.ImageCapture.FLASH_MODE_ON
                                    else -> androidx.camera.core.ImageCapture.FLASH_MODE_OFF
                                }
                                session.setPhotoFlashMode(nextMode)
                            }
                        ) { CameraControlLabel(flashLabel, controlLabelRotation) }
                    }
                    Button(onClick = { session.setTorchEnabled(!flashStatus.torchEnabled) }) {
                        CameraControlLabel(
                            if (flashStatus.torchEnabled) "Senter: Nyala" else "Senter: Mati",
                            controlLabelRotation
                        )
                    }
                }
            }

            when (sessionState) {
                CameraXSession.State.RecordingVideo -> Row(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(onClick = session::pauseRecording) {
                        CameraControlLabel("Pause", controlLabelRotation)
                    }
                    Button(onClick = session::stopRecording) {
                        CameraControlLabel("Stop", controlLabelRotation)
                    }
                }
                CameraXSession.State.PausedVideo -> Row(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(onClick = session::resumeRecording) {
                        CameraControlLabel("Lanjut", controlLabelRotation)
                    }
                    Button(onClick = session::stopRecording) { Text("Stop") }
                }
                CameraXSession.State.StartingVideo,
                CameraXSession.State.FinalizingVideo -> Unit
                else -> if (canCapture) {
                    Row(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(onClick = session::switchCamera) {
                            CameraControlLabel("Balik kamera", controlLabelRotation)
                        }
                        Button(onClick = session::takePhoto) {
                            CameraControlLabel("Foto", controlLabelRotation)
                        }
                        Button(onClick = session::startRecording) {
                            CameraControlLabel("Rekam", controlLabelRotation)
                        }
                    }
                }
            }
        }
    }
}
