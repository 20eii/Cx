package com.framemark.cx

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MirrorMode
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ZoomState
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Converts a raw physical orientation reading into CameraX's target rotation,
 * retaining the previous quadrant until the sensor has crossed a 50-degree
 * boundary (45 degrees plus 5 degrees of hysteresis), as in Jetpack Camera App.
 */
private fun debouncedTargetRotation(previousTargetRotation: Int, orientationDegrees: Int): Int {
    if (orientationDegrees == OrientationEventListener.ORIENTATION_UNKNOWN) {
        return previousTargetRotation
    }

    val previousPhysicalDegrees = when (previousTargetRotation) {
        Surface.ROTATION_90 -> 270
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 90
        else -> 0
    }
    val rawDistance = kotlin.math.abs(previousPhysicalDegrees - orientationDegrees)
    val distance = minOf(rawDistance, 360 - rawDistance)
    if (distance < 50) return previousTargetRotation

    val snappedPhysicalDegrees = ((orientationDegrees + 45) / 90 * 90) % 360
    return when (snappedPhysicalDegrees) {
        90 -> Surface.ROTATION_270
        180 -> Surface.ROTATION_180
        270 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }
}

/** Connection states reported by the active CameraX session. */
internal sealed interface CameraConnectionStatus {
    data object Connecting : CameraConnectionStatus
    data object Ready : CameraConnectionStatus
    data object WaitingForOtherApp : CameraConnectionStatus
    data class LensUnavailable(val lensFacing: Int) : CameraConnectionStatus
    data class Unavailable(val errorCode: Int) : CameraConnectionStatus
}

internal data class CameraFlashStatus(
    val hasFlashUnit: Boolean = false,
    val torchEnabled: Boolean = false,
    val photoFlashMode: Int = ImageCapture.FLASH_MODE_OFF
)

internal data class CameraZoomStatus(
    val minZoomRatio: Float = 1f,
    val maxZoomRatio: Float = 1f,
    val zoomRatio: Float = 1f,
    val linearZoom: Float = 0f
)

internal data class CameraExposureStatus(
    val supported: Boolean = false,
    val minIndex: Int = 0,
    val maxIndex: Int = 0,
    val index: Int = 0,
    val stepEv: Float = 0f
) {
    val exposureEv: Float get() = index * stepEv
}

/**
 * Owns Preview, ImageCapture, and VideoCapture for one lifecycle/PreviewView pair.
 *
 * All CameraX binding and callbacks are serialized on the main executor.
 * A generation token prevents late callbacks from updating a stopped session.
 */
internal class CameraXSession(
    context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onStateChanged: (State) -> Unit,
    private val onTargetRotationChanged: (Int) -> Unit,
    private val onWindowRotationChanged: (Int) -> Unit,
    private val onOrientationDiagnosticChanged: (String) -> Unit,
    private val onCameraStatusChanged: (CameraConnectionStatus) -> Unit,
    private val onFlashStatusChanged: (CameraFlashStatus) -> Unit,
    private val onZoomStatusChanged: (CameraZoomStatus) -> Unit,
    private val onExposureStatusChanged: (CameraExposureStatus) -> Unit,
    private val onFocusStatusChanged: (Boolean?) -> Unit
) {
    sealed interface State {
        data object Idle : State
        data object Starting : State
        data object Running : State
        data object CapturingPhoto : State
        data class PhotoSaved(val displayName: String) : State
        data class PhotoFailed(val message: String) : State
        data object StartingVideo : State
        data object RecordingVideo : State
        data object PausedVideo : State
        data object FinalizingVideo : State
        data class VideoSaved(val displayName: String) : State
        data class VideoFailed(val message: String) : State
        data class Failed(val message: String) : State
    }

    private val appContext = context.applicationContext
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)
    private val displayManager =
        appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            val previewDisplayId = previewView.display?.displayId ?: Display.DEFAULT_DISPLAY
            if (displayId == previewDisplayId) {
                onWindowRotationChanged(currentDisplayRotation())
                updateTargetRotations()
                // Let the framework finish the orientation/layout pass first.
                previewView.post { checkViewportChanged() }
            }
        }
    }
    private var orientationListenerEnabled = false
    private var orientationTargetRotation: Int? = null
    private var lastOrientationDiagnosticBucket = -1
    private val orientationEventListener = object : OrientationEventListener(appContext) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN || stopped || !hostStarted) return
            val diagnosticBucket = orientation / 15
            if (diagnosticBucket != lastOrientationDiagnosticBucket) {
                lastOrientationDiagnosticBucket = diagnosticBucket
                onOrientationDiagnosticChanged("Sensor aktif · sudut ${orientation}°")
            }

            // Match Jetpack Camera App's 5-degree hysteresis: do not change
            // quadrants until the reading is at least 50 degrees from the
            // previous stable orientation. Sensor noise near 45/135/225/315
            // must not repeatedly tear down and recreate the camera session.
            val previousRotation = orientationTargetRotation ?: currentDisplayRotation()
            val rotation = debouncedTargetRotation(previousRotation, orientation)
            if (orientationTargetRotation == rotation ||
                (orientationTargetRotation == null && currentDisplayRotation() == rotation)
            ) return

            // Keep the newest physical orientation as pending state. The
            // applied use-case rotation and viewport are committed together
            // only after an active photo/recording has safely completed.
            orientationTargetRotation = rotation
            pendingViewportRefresh = true
            applyPendingViewportRefreshIfSafe()
        }
    }

    private var generation = 0
    private var hostStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(
        androidx.lifecycle.Lifecycle.State.STARTED
    )
    private var stopped = true
    private var provider: ProcessCameraProvider? = null
    private var boundCamera: androidx.camera.core.Camera? = null
    private var cameraStateObserver: Observer<CameraState>? = null
    private var torchStateObserver: Observer<Int>? = null
    private var zoomStateObserver: Observer<ZoomState>? = null
    private var photoFlashMode = ImageCapture.FLASH_MODE_OFF
    private var hasFlashUnit = false
    private var ownedPreview: Preview? = null
    private var pendingPreview: Preview? = null
    private var pendingViewportListener: View.OnLayoutChangeListener? = null
    private var ownedImageCapture: ImageCapture? = null
    private var ownedVideoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeRecordingGeneration: Int? = null
    private var pendingVideoFailure: String? = null
    private var teardownPending = false
    private var teardownRecordingGeneration: Int? = null
    private var restartAfterTeardown = false
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var displayListenerRegistered = false
    private var lastBoundViewportSignature: String? = null
    private var pendingViewportRefresh = false
    private var viewportRefreshCheckScheduled = false
    private var viewportRefreshCheckToken = 0
    private var photoCaptureInProgress = false
    private var exposureRequestId = 0
    private var focusRequestId = 0
    private var torchRequestId = 0
    private val viewportLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        checkViewportChanged()
    }

    fun start() {
        if (!stopped) return
        stopped = false
        val requestGeneration = ++generation
        onStateChanged(State.Starting)

        try {
            registerDisplayListener()
            val providerFuture = ProcessCameraProvider.getInstance(appContext)
            providerFuture.addListener({
                if (stopped || requestGeneration != generation) return@addListener

                try {
                    val cameraProvider = providerFuture.get()
                    val rotation = currentTargetRotation()
                    val preview = Preview.Builder()
                        .setTargetRotation(rotation)
                        .build()
                        .also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }
                    val imageCapture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setTargetRotation(rotation)
                        .build()
                    val recorder = Recorder.Builder()
                        .setQualitySelector(
                            QualitySelector.from(
                                Quality.FHD,
                                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                            )
                        )
                        .build()
                    // Match PreviewView's default front-camera mirror behavior.
                    // Rear-camera recordings remain unmirrored.
                    val videoCapture = VideoCapture.Builder(recorder)
                        .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                        .build()
                        .also {
                            it.targetRotation = rotation
                        }

                    pendingPreview = preview
                    val selector = CameraSelector.Builder()
                        .requireLensFacing(lensFacing)
                        .build()

                    // PreviewView only exposes a valid ViewPort after it has
                    // non-zero laid-out dimensions. Wait for layout rather than
                    // binding capture use cases with an unrelated crop region.
                    val bindWhenReady = object : View.OnLayoutChangeListener {
                        override fun onLayoutChange(
                            view: View,
                            left: Int,
                            top: Int,
                            right: Int,
                            bottom: Int,
                            oldLeft: Int,
                            oldTop: Int,
                            oldRight: Int,
                            oldBottom: Int
                        ) {
                            bindUseCasesWhenViewportReady(
                                cameraProvider,
                                selector,
                                preview,
                                imageCapture,
                                videoCapture,
                                requestGeneration
                            )
                        }
                    }
                    pendingViewportListener = bindWhenReady
                    previewView.addOnLayoutChangeListener(bindWhenReady)
                    bindUseCasesWhenViewportReady(
                        cameraProvider,
                        selector,
                        preview,
                        imageCapture,
                        videoCapture,
                        requestGeneration
                    )
                } catch (error: Exception) {
                    failStart(
                        requestGeneration,
                        error.message ?: "Gagal menyiapkan CameraX."
                    )
                }
            }, mainExecutor)
        } catch (error: Exception) {
            failStart(
                requestGeneration,
                error.message ?: "Tidak dapat memulai kamera."
            )
        }
    }

    private fun bindUseCasesWhenViewportReady(
        cameraProvider: ProcessCameraProvider,
        selector: CameraSelector,
        preview: Preview,
        imageCapture: ImageCapture,
        videoCapture: VideoCapture<Recorder>,
        requestGeneration: Int
    ) {
        if (stopped || requestGeneration != generation) return
        // The sensor may report a new quadrant while PreviewView is waiting
        // for its first non-zero layout. Apply one consistent rotation to every
        // use case before deriving the ViewPort; otherwise the group can bind a
        // landscape ViewPort around a Preview still configured for portrait.
        val targetRotation = currentTargetRotation()
        onTargetRotationChanged(targetRotation)

        // If the sensor already reports landscape while the host window remains
        // portrait, let CameraPreview resize AndroidView to its landscape frame
        // before asking PreviewView for a ViewPort. The layout listener above
        // retries this method after the new measured bounds are available.
        val targetIsLandscape = targetRotation == Surface.ROTATION_90 ||
            targetRotation == Surface.ROTATION_270
        if (targetIsLandscape && previewView.height >= previewView.width) return

        preview.targetRotation = targetRotation
        imageCapture.targetRotation = targetRotation
        videoCapture.targetRotation = targetRotation

        // Use the same physical target rotation as the use cases. PreviewView's
        // default ViewPort follows display rotation and can be stale when
        // auto-rotate is disabled or the app handles orientation itself.
        val viewPort = previewView.getViewPort(targetRotation) ?: return

        pendingViewportListener?.let(previewView::removeOnLayoutChangeListener)
        pendingViewportListener = null
        pendingPreview = null

        try {
            val group = UseCaseGroup.Builder()
                .setViewPort(viewPort)
                .addUseCase(preview)
                .addUseCase(imageCapture)
                .addUseCase(videoCapture)
                .build()
            val camera = cameraProvider.bindToLifecycle(
                lifecycleOwner,
                selector,
                group
            )
            provider = cameraProvider
            photoFlashMode = ImageCapture.FLASH_MODE_OFF
            imageCapture.flashMode = photoFlashMode
            observeCameraState(camera)
            // observeCameraState clears any previous lens capability before
            // registering the new camera's observers, so assign this afterward.
            hasFlashUnit = camera.cameraInfo.hasFlashUnit()
            onFlashStatusChanged(
                CameraFlashStatus(
                    hasFlashUnit = hasFlashUnit,
                    torchEnabled = camera.cameraInfo.torchState.value == androidx.camera.core.TorchState.ON,
                    photoFlashMode = photoFlashMode
                )
            )
            ownedPreview = preview
            ownedImageCapture = imageCapture
            ownedVideoCapture = videoCapture
            publishExposureStatus(camera)
            lastBoundViewportSignature = currentViewportSignature()
            pendingViewportRefresh = false
            updateTargetRotations()
            onStateChanged(State.Running)
        } catch (error: Exception) {
            try {
                cameraProvider.unbind(preview, imageCapture, videoCapture)
            } catch (_: Exception) {
                // Best-effort cleanup after a failed grouped bind.
            }
            preview.setSurfaceProvider(null)
            failStart(
                requestGeneration,
                error.message ?: "Tidak dapat mengaktifkan kamera."
            )
        }
    }

    private fun observeCameraState(camera: androidx.camera.core.Camera) {
        removeCameraStateObserver()
        boundCamera = camera
        val observer = Observer<CameraState> { cameraState ->
            // A LiveData delivery already queued by the previous lens must not
            // overwrite the active camera's connection status after a rebind.
            if (stopped || boundCamera !== camera) return@Observer

            val error = cameraState.error
            val errorCode = error?.code

            // CameraState can report an error even while Type is OPEN.
            // Critical errors must take precedence over the connection type.
            if (error?.type == CameraState.ErrorType.CRITICAL) {
                onCameraStatusChanged(CameraConnectionStatus.Unavailable(errorCode!!))
                return@Observer
            }

            when (cameraState.type) {
                CameraState.Type.OPEN -> onCameraStatusChanged(CameraConnectionStatus.Ready)
                CameraState.Type.OPENING -> {
                    if (errorCode == CameraState.ERROR_CAMERA_IN_USE ||
                        errorCode == CameraState.ERROR_MAX_CAMERAS_IN_USE
                    ) {
                        onCameraStatusChanged(CameraConnectionStatus.WaitingForOtherApp)
                    } else {
                        onCameraStatusChanged(CameraConnectionStatus.Connecting)
                    }
                }
                CameraState.Type.PENDING_OPEN ->
                    onCameraStatusChanged(CameraConnectionStatus.WaitingForOtherApp)
                CameraState.Type.CLOSING, CameraState.Type.CLOSED -> {
                    when (errorCode) {
                        CameraState.ERROR_CAMERA_IN_USE,
                        CameraState.ERROR_MAX_CAMERAS_IN_USE ->
                            onCameraStatusChanged(CameraConnectionStatus.WaitingForOtherApp)
                        null -> onCameraStatusChanged(CameraConnectionStatus.Connecting)
                        else -> onCameraStatusChanged(CameraConnectionStatus.Unavailable(errorCode))
                    }
                }
            }
        }
        cameraStateObserver = observer
        camera.cameraInfo.cameraState.observe(lifecycleOwner, observer)

        val torchObserver = Observer<Int> { torchState ->
            if (stopped || boundCamera !== camera) return@Observer
            onFlashStatusChanged(
                CameraFlashStatus(
                    hasFlashUnit = hasFlashUnit,
                    torchEnabled = torchState == androidx.camera.core.TorchState.ON,
                    photoFlashMode = photoFlashMode
                )
            )
        }
        torchStateObserver = torchObserver
        camera.cameraInfo.torchState.observe(lifecycleOwner, torchObserver)

        val zoomObserver = Observer<ZoomState> { zoomState ->
            if (stopped || boundCamera !== camera) return@Observer
            onZoomStatusChanged(
                CameraZoomStatus(
                    minZoomRatio = zoomState.minZoomRatio,
                    maxZoomRatio = zoomState.maxZoomRatio,
                    zoomRatio = zoomState.zoomRatio,
                    linearZoom = zoomState.linearZoom
                )
            )
        }
        zoomStateObserver = zoomObserver
        camera.cameraInfo.zoomState.observe(lifecycleOwner, zoomObserver)
    }

    private fun removeCameraStateObserver() {
        val camera = boundCamera
        val observer = cameraStateObserver
        if (camera != null && observer != null) {
            camera.cameraInfo.cameraState.removeObserver(observer)
        }
        cameraStateObserver = null
        val torchObserver = torchStateObserver
        if (camera != null && torchObserver != null) {
            camera.cameraInfo.torchState.removeObserver(torchObserver)
        }
        torchStateObserver = null
        val zoomObserver = zoomStateObserver
        if (camera != null && zoomObserver != null) {
            camera.cameraInfo.zoomState.removeObserver(zoomObserver)
        }
        zoomStateObserver = null
        boundCamera = null
        hasFlashUnit = false
        onFlashStatusChanged(CameraFlashStatus())
        onZoomStatusChanged(CameraZoomStatus())
        onExposureStatusChanged(CameraExposureStatus())
        onFocusStatusChanged(null)
        exposureRequestId++
        focusRequestId++
        torchRequestId++
    }

    /**
     * Recreate this session's use cases after the user addresses a critical
     * camera error. If a clip is active, teardown waits for its Finalize event.
     */
    fun retryCamera() {
        if (!hostStarted || photoCaptureInProgress) return
        if (stopped) {
            start()
            return
        }
        restartAfterTeardown = true
        onCameraStatusChanged(CameraConnectionStatus.Connecting)
        stop()
    }

    /**
     * Switch lenses by tearing down this session and rebinding its use cases.
     * CameraX never has two competing bindings from this session.
     */
    fun switchCamera() {
        if (stopped || !hostStarted || activeRecording != null || photoCaptureInProgress || pendingViewportRefresh) return
        val currentProvider = provider ?: return
        val targetLens = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        val targetSelector = CameraSelector.Builder()
            .requireLensFacing(targetLens)
            .build()

        val available = try {
            currentProvider.hasCamera(targetSelector)
        } catch (_: Exception) {
            false
        }
        if (!available) {
            // Remember the requested lens so the UI can offer a switch back
            // to the previously active lens instead of trapping the user.
            lensFacing = targetLens
            onCameraStatusChanged(CameraConnectionStatus.LensUnavailable(targetLens))
            return
        }

        lensFacing = targetLens
        restartAfterTeardown = true
        onCameraStatusChanged(CameraConnectionStatus.Connecting)
        stop()
    }

    /**
     * Return a failed startup to a retryable state and reject every callback
     * created by the failed attempt.
     */
    private fun failStart(requestGeneration: Int, message: String) {
        if (stopped || requestGeneration != generation) return

        stopped = true
        generation++
        unregisterDisplayListener()
        pendingViewportListener?.let(previewView::removeOnLayoutChangeListener)
        pendingViewportListener = null
        pendingPreview?.setSurfaceProvider(null)
        pendingPreview = null

        removeCameraStateObserver()
        val currentProvider = provider
        val currentPreview = ownedPreview
        val currentImageCapture = ownedImageCapture
        val currentVideoCapture = ownedVideoCapture
        provider = null
        ownedPreview = null
        ownedImageCapture = null
        ownedVideoCapture = null

        currentPreview?.setSurfaceProvider(null)
        if (currentProvider != null) {
            val ownedUseCases = listOfNotNull(
                currentPreview,
                currentImageCapture,
                currentVideoCapture
            )
            if (ownedUseCases.isNotEmpty()) {
                try {
                    currentProvider.unbind(*ownedUseCases.toTypedArray())
                } catch (_: Exception) {
                    // Startup cleanup is best-effort; do not unbind other sessions.
                }
            }
        }
        onStateChanged(State.Failed(message))
    }

    private fun registerDisplayListener() {
        if (!displayListenerRegistered) {
            displayManager.registerDisplayListener(
                displayListener,
                Handler(Looper.getMainLooper())
            )
            previewView.addOnLayoutChangeListener(viewportLayoutListener)
            displayListenerRegistered = true
        }
        onWindowRotationChanged(currentDisplayRotation())
        registerOrientationListener()
    }

    private fun unregisterDisplayListener() {
        if (displayListenerRegistered) {
            displayManager.unregisterDisplayListener(displayListener)
            previewView.removeOnLayoutChangeListener(viewportLayoutListener)
            displayListenerRegistered = false
        }
        unregisterOrientationListener()
    }

    private fun registerOrientationListener() {
        if (orientationListenerEnabled || !hostStarted || stopped) return
        if (!orientationEventListener.canDetectOrientation()) {
            onOrientationDiagnosticChanged("Sensor orientasi tidak tersedia")
            return
        }
        orientationEventListener.enable()
        orientationListenerEnabled = true
        onOrientationDiagnosticChanged("Sensor aktif · menunggu sudut")
    }

    private fun unregisterOrientationListener() {
        if (orientationListenerEnabled) {
            orientationEventListener.disable()
            orientationListenerEnabled = false
        }
        // Keep the last physical orientation across internal camera rebinds.
        // Clearing this here makes a sensor-driven viewport refresh restart with
        // display rotation (often still portrait when system auto-rotate is off).
        lastOrientationDiagnosticBucket = -1
        onOrientationDiagnosticChanged("Sensor nonaktif")
    }

    /** Keep the session alive while CameraX follows the owner lifecycle. */
    fun onHostStarted() {
        if (stopped) return
        hostStarted = true
        registerDisplayListener()
        updateTargetRotations()
        checkViewportChanged()
        applyPendingViewportRefreshIfSafe()
    }

    /**
     * End an active clip before the host leaves the foreground. CameraX remains
     * lifecycle-bound and will resume its use cases when the owner starts again.
     */
    fun onHostStopped() {
        hostStarted = false
        unregisterDisplayListener()
        // A real background transition is different from an internal rebind:
        // discard the old sensor reading so resume starts from the current
        // display rotation until the orientation listener reports a fresh angle.
        orientationTargetRotation = null
        if (activeRecording != null) {
            stopRecording()
        }
    }

    private fun currentDisplayRotation(): Int =
        previewView.display?.rotation ?: Surface.ROTATION_0

    private fun currentTargetRotation(): Int =
        orientationTargetRotation ?: currentDisplayRotation()

    private fun currentViewportSignature(): String =
        "${previewView.width}x${previewView.height}@" +
            "target=${currentTargetRotation()},display=${currentDisplayRotation()}:" +
            "${previewView.scaleType}:${previewView.layoutDirection}"

    /**
     * A UseCaseGroup's ViewPort is fixed at bind time. Rebind after a layout/
     * rotation change, but never tear down an active photo or video operation.
     */
    private fun checkViewportChanged() {
        if (stopped || ownedPreview == null) return
        val signature = currentViewportSignature()
        if (signature == lastBoundViewportSignature) return
        pendingViewportRefresh = true
        applyPendingViewportRefreshIfSafe()
    }

    private fun applyPendingViewportRefreshIfSafe() {
        if (!pendingViewportRefresh || stopped || ownedPreview == null) return
        if (activeRecording != null || photoCaptureInProgress) return
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(
                androidx.lifecycle.Lifecycle.State.STARTED
            )
        ) return

        // Apply targetRotation only when no capture transaction is using the
        // previous viewport. This also publishes the new physical orientation
        // to the UI so Compose can resize the viewfinder before it is rebound.
        updateTargetRotations()
        if (viewportRefreshCheckScheduled) return
        viewportRefreshCheckScheduled = true
        val checkToken = ++viewportRefreshCheckToken

        // Wait two frames for the orientation state to reach Compose and for
        // AndroidView to receive its final measured bounds. Binding a ViewPort
        // against the old portrait dimensions during a sensor-driven landscape
        // transition produces a stale crop even if the next layout is landscape.
        previewView.postOnAnimation {
            previewView.postOnAnimation {
                if (checkToken == viewportRefreshCheckToken) {
                    viewportRefreshCheckScheduled = false
                    performPendingViewportRefreshIfSafe()
                }
            }
        }
    }

    private fun performPendingViewportRefreshIfSafe() {
        if (!pendingViewportRefresh || stopped) return
        if (activeRecording != null || photoCaptureInProgress) return
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(
                androidx.lifecycle.Lifecycle.State.STARTED
            )
        ) return

        val signature = currentViewportSignature()
        if (signature == lastBoundViewportSignature) {
            pendingViewportRefresh = false
            return
        }

        pendingViewportRefresh = false
        restartAfterTeardown = true
        onCameraStatusChanged(CameraConnectionStatus.Connecting)
        stop()
    }

    /**
     * Keep use-case target rotations aligned with physical device orientation,
     * falling back to the display when orientation sensing is unavailable.
     * For Recorder output, CameraX applies a changed target rotation only to
     * recordings started after the change; an active clip keeps its start rotation.
     */
    private fun updateTargetRotations(rotationOverride: Int? = null) {
        if (stopped || activeRecording != null || photoCaptureInProgress) return
        val rotation = rotationOverride
            ?: orientationTargetRotation
            ?: currentDisplayRotation()
        onTargetRotationChanged(rotation)
        ownedPreview?.targetRotation = rotation
        // takePicture() snapshots ImageCapture.targetRotation when it is invoked.
        // Keep that value stable while the async MediaStore transaction is being
        // prepared and written so the photo uses the viewport it was captured with.
        if (!photoCaptureInProgress) {
            ownedImageCapture?.targetRotation = rotation
        }
        ownedVideoCapture?.targetRotation = rotation
    }

    /** Set flash behavior for subsequent still-photo captures. */
    fun setPhotoFlashMode(mode: Int) {
        if (stopped || !hostStarted || !hasFlashUnit) return
        if (mode != ImageCapture.FLASH_MODE_OFF &&
            mode != ImageCapture.FLASH_MODE_AUTO &&
            mode != ImageCapture.FLASH_MODE_ON
        ) return
        val imageCapture = ownedImageCapture ?: return
        try {
            imageCapture.flashMode = mode
            photoFlashMode = mode
            onFlashStatusChanged(
                CameraFlashStatus(
                    hasFlashUnit = hasFlashUnit,
                    torchEnabled = boundCamera?.cameraInfo?.torchState?.value ==
                        androidx.camera.core.TorchState.ON,
                    photoFlashMode = photoFlashMode
                )
            )
        } catch (_: IllegalArgumentException) {
            // Keep the last valid mode if a device rejects the requested mode.
        }
    }

    /** Toggle continuous torch; CameraX reports the applied state via TorchState LiveData. */
    fun setTorchEnabled(enabled: Boolean) {
        if (stopped || !hostStarted || !hasFlashUnit) return
        val camera = boundCamera ?: return
        val requestGeneration = generation
        val requestId = ++torchRequestId
        try {
            val torchFuture = camera.cameraControl.enableTorch(enabled)
            torchFuture.addListener(
                {
                    if (stopped || requestGeneration != generation ||
                        boundCamera !== camera || requestId != torchRequestId
                    ) return@addListener
                    try {
                        // Read the same future so unsupported/closed-camera failures are handled.
                        torchFuture.get()
                    } catch (_: Exception) {
                        val currentTorch = camera.cameraInfo.torchState.value ==
                            androidx.camera.core.TorchState.ON
                        onFlashStatusChanged(
                            CameraFlashStatus(hasFlashUnit, currentTorch, photoFlashMode)
                        )
                    }
                },
                mainExecutor
            )
        } catch (_: Exception) {
            if (!stopped && requestGeneration == generation &&
                boundCamera === camera && requestId == torchRequestId
            ) {
                onFlashStatusChanged(
                    CameraFlashStatus(
                        hasFlashUnit,
                        camera.cameraInfo.torchState.value == androidx.camera.core.TorchState.ON,
                        photoFlashMode
                    )
                )
            }
        }
    }

    /** Apply normalized zoom (0..1), clamped to CameraX's supported range. */
    fun setLinearZoom(linearZoom: Float) {
        if (stopped || !hostStarted || !linearZoom.isFinite()) return
        val camera = boundCamera ?: return
        val requested = linearZoom.coerceIn(0f, 1f)
        try {
            val zoomFuture = camera.cameraControl.setLinearZoom(requested)
            zoomFuture.addListener(
                {
                    try {
                        zoomFuture.get()
                    } catch (_: Exception) {
                        // ZoomState remains the source of truth for the UI.
                    }
                },
                mainExecutor
            )
        } catch (_: Exception) {
            // The camera may be closing during lifecycle or lens transitions.
        }
    }

    private fun publishExposureStatus(camera: androidx.camera.core.Camera) {
        val exposure = camera.cameraInfo.exposureState
        val range = exposure.exposureCompensationRange
        onExposureStatusChanged(
            CameraExposureStatus(
                supported = exposure.isExposureCompensationSupported && range.lower < range.upper,
                minIndex = range.lower,
                maxIndex = range.upper,
                index = exposure.exposureCompensationIndex.coerceIn(range.lower, range.upper),
                stepEv = exposure.exposureCompensationStep.toFloat()
            )
        )
    }

    /** Set a device-supported exposure index; CameraX applies only the latest pending request. */
    fun setExposureCompensationIndex(index: Int) {
        if (stopped || !hostStarted) return
        val camera = boundCamera ?: return
        val exposure = camera.cameraInfo.exposureState
        val range = exposure.exposureCompensationRange
        if (!exposure.isExposureCompensationSupported || !range.contains(index)) return
        val requestGeneration = generation
        val requestId = ++exposureRequestId
        try {
            val exposureFuture = camera.cameraControl.setExposureCompensationIndex(index)
            exposureFuture.addListener(
                {
                    if (stopped || requestGeneration != generation ||
                        boundCamera !== camera || requestId != exposureRequestId
                    ) {
                        return@addListener
                    }
                    try {
                        exposureFuture.get()
                    } catch (_: Exception) {
                        // The latest request may fail; restore the camera's reported state.
                    }
                    publishExposureStatus(camera)
                },
                mainExecutor
            )
        } catch (_: Exception) {
            if (!stopped && requestGeneration == generation &&
                boundCamera === camera && requestId == exposureRequestId
            ) {
                publishExposureStatus(camera)
            }
        }
    }

    /**
     * Focus at PreviewView coordinates. Its MeteringPointFactory accounts for
     * the visible preview crop and transform; wait until the stream is active
     * so a tap cannot create an invalid point during startup or a rebind.
     */
    fun focusAt(x: Float, y: Float) {
        if (stopped || !hostStarted || sessionNotReady() || pendingViewportRefresh) return
        if (previewView.width <= 0 || previewView.height <= 0) return
        if (previewView.previewStreamState.value != PreviewView.StreamState.STREAMING) return
        val camera = boundCamera ?: return
        if (x < 0f || y < 0f || x >= previewView.width || y >= previewView.height) return
        val requestGeneration = generation
        val requestId = ++focusRequestId
        try {
            val point = previewView.meteringPointFactory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF
            )
                .addPoint(point, FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()
            if (!camera.cameraInfo.isFocusMeteringSupported(action)) {
                if (!stopped && requestGeneration == generation && boundCamera === camera && requestId == focusRequestId) onFocusStatusChanged(false)
                return
            }
            onFocusStatusChanged(null)
            val focusFuture = camera.cameraControl.startFocusAndMetering(action)
            focusFuture.addListener(
                {
                    if (stopped || requestGeneration != generation || boundCamera !== camera || requestId != focusRequestId) return@addListener
                    try {
                        onFocusStatusChanged(focusFuture.get().isFocusSuccessful)
                    } catch (_: Exception) {
                        onFocusStatusChanged(false)
                    }
                },
                mainExecutor
            )
        } catch (_: Exception) {
            if (!stopped && requestGeneration == generation && boundCamera === camera && requestId == focusRequestId) {
                onFocusStatusChanged(false)
            }
        }
    }

    private fun sessionNotReady(): Boolean =
        ownedPreview == null || ownedImageCapture == null || ownedVideoCapture == null

    fun takePhoto() {
        val imageCapture = ownedImageCapture ?: return
        if (stopped || !hostStarted || activeRecording != null || photoCaptureInProgress || pendingViewportRefresh) return

        updateTargetRotations()
        val displayName = "CX_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().replace("-", "")}.jpg"
        val requestGeneration = generation
        val photoMetadata = ImageCapture.Metadata().apply {
            setReversedHorizontal(lensFacing == CameraSelector.LENS_FACING_FRONT)
        }

        photoCaptureInProgress = true
        onStateChanged(State.CapturingPhoto)

        // Keep teardown pending until this transaction has either published or
        // discarded its exact MediaStore row. This also covers a prepare callback
        // that arrives after stop() invalidates the session generation.
        MediaStorePhotoOutput.prepare(
            context = appContext,
            displayName = displayName,
            callbackExecutor = mainExecutor
        ) { transaction, prepareError ->
            if (transaction == null) {
                completePhotoOperation(
                    requestGeneration,
                    if (!stopped && hostStarted && requestGeneration == generation) {
                        State.PhotoFailed(MediaStorePhotoOutput.describeFailure(prepareError))
                    } else {
                        null
                    }
                )
                return@prepare
            }

            // The host may leave the foreground while the MediaStore row
            // is being prepared. Do not start a new camera capture in background;
            // discard the prepared row and let the next foreground session recover.
            if (stopped || !hostStarted || requestGeneration != generation) {
                MediaStorePhotoOutput.finish(
                    appContext,
                    transaction,
                    publish = false,
                    callbackExecutor = mainExecutor
                ) { _, _ ->
                    completePhotoOperation(requestGeneration)
                }
                return@prepare
            }

            try {
                val outputOptions = ImageCapture.OutputFileOptions.Builder(
                    transaction.outputStream
                )
                    .setMetadata(photoMetadata)
                    .build()

                imageCapture.takePicture(
                    outputOptions,
                    mainExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                            MediaStorePhotoOutput.finish(
                                appContext,
                                transaction,
                                publish = true,
                                callbackExecutor = mainExecutor
                            ) { saved, finishError ->
                                completePhotoOperation(
                                    requestGeneration,
                                    if (saved) {
                                        State.PhotoSaved(displayName)
                                    } else {
                                        State.PhotoFailed(
                                            MediaStorePhotoOutput.describeFailure(finishError)
                                        )
                                    }
                                )
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            MediaStorePhotoOutput.finish(
                                appContext,
                                transaction,
                                publish = false,
                                callbackExecutor = mainExecutor
                            ) { _, _ ->
                                completePhotoOperation(
                                    requestGeneration,
                                    State.PhotoFailed(
                                        MediaStorePhotoOutput.describeFailure(exception)
                                    )
                                )
                            }
                        }
                    }
                )
            } catch (error: Exception) {
                MediaStorePhotoOutput.finish(
                    appContext,
                    transaction,
                    publish = false,
                    callbackExecutor = mainExecutor
                ) { _, _ ->
                    completePhotoOperation(
                        requestGeneration,
                        State.PhotoFailed(MediaStorePhotoOutput.describeFailure(error))
                    )
                }
            }
        }
    }

    /**
     * Completes the photo transaction even when stop() has invalidated its
     * generation. A stopped session must release its use cases only after the
     * MediaStore stream has been closed and the row has been published/deleted.
     */
    private fun completePhotoOperation(
        requestGeneration: Int,
        resultState: State? = null
    ) {
        photoCaptureInProgress = false
        if (stopped) {
            finishTeardown()
            return
        }
        if (requestGeneration != generation) return

        resultState?.let(onStateChanged)
        applyPendingViewportRefreshIfSafe()
    }

    fun startRecording() {
        val videoCapture = ownedVideoCapture ?: return
        if (stopped || !hostStarted || activeRecording != null || photoCaptureInProgress || pendingViewportRefresh) return

        updateTargetRotations()
        val displayName = "CX_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().replace("-", "")}.mp4"
        val legacyMoviesDirectory = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            java.io.File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "Cx"
            ).also { directory ->
                if (!directory.isDirectory && !directory.mkdirs()) {
                    onStateChanged(
                        State.VideoFailed("Tidak dapat membuat folder Movies/Cx.")
                    )
                    return
                }
            }
        } else {
            null
        }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/Cx"
                )
            } else {
                // Legacy MediaStore does not support RELATIVE_PATH.
                put(
                    MediaStore.Video.Media.DATA,
                    java.io.File(legacyMoviesDirectory, displayName).absolutePath
                )
            }
        }
        val requestGeneration = generation
        activeRecordingGeneration = requestGeneration
        pendingVideoFailure = null
        onStateChanged(State.StartingVideo)
        try {
            // Include output-option construction in the guarded startup path:
            // invalid provider options must become a UI failure, not escape the
            // recording action as an uncaught exception.
            val outputOptions = MediaStoreOutputOptions.Builder(
                appContext.contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()

            activeRecording = videoCapture.output
                .prepareRecording(appContext, outputOptions)
                .start(mainExecutor) { event ->
                    if (stopped || requestGeneration != generation) {
                        val isTeardownFinalize = teardownPending &&
                            event is VideoRecordEvent.Finalize &&
                            requestGeneration == teardownRecordingGeneration
                        if (isTeardownFinalize) {
                            activeRecording = null
                            activeRecordingGeneration = null
                            pendingVideoFailure = null
                            finishTeardown()
                        }
                        return@start
                    }
                    when (event) {
                        is VideoRecordEvent.Start -> onStateChanged(State.RecordingVideo)
                        is VideoRecordEvent.Pause -> onStateChanged(State.PausedVideo)
                        is VideoRecordEvent.Resume -> onStateChanged(State.RecordingVideo)
                        is VideoRecordEvent.Finalize -> {
                            activeRecording = null
                            activeRecordingGeneration = null
                            val failure = pendingVideoFailure
                            pendingVideoFailure = null
                            val outputUri = event.outputResults.outputUri
                            // Invalid muxer/recorder outputs must be cleaned even
                            // when an earlier stop/pause/resume failure is pending.
                            if (event.error == VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED ||
                                event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ||
                                event.error == VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR ||
                                event.error == VideoRecordEvent.Finalize.ERROR_UNKNOWN
                            ) {
                                MediaStoreRecovery.cleanupInvalidVideoOutput(appContext, outputUri)
                            }
                            when {
                                failure != null -> onStateChanged(State.VideoFailed(failure))
                                event.hasError() -> {
                                    when (event.error) {
                                        VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                                        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
                                        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> {
                                            // CameraX guarantees that the frames recorded before
                                            // these limits/source shutdown are written to output.
                                            onStateChanged(State.VideoSaved(displayName))
                                        }
                                        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> {
                                            val message = if (outputUri != android.net.Uri.EMPTY) {
                                                "Penyimpanan penuh. Video mungkin tersimpan sebagian " +
                                                    "sebagai $displayName, tetapi belum tentu dapat diputar. Periksa Galeri."
                                            } else {
                                                "Penyimpanan penuh sebelum file video dapat dibuat. " +
                                                    "Kosongkan ruang lalu coba lagi."
                                            }
                                            onStateChanged(State.VideoFailed(message))
                                        }
                                        VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED,
                                        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA,
                                        VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR,
                                        VideoRecordEvent.Finalize.ERROR_UNKNOWN -> {
                                            val message = when (event.error) {
                                                VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED ->
                                                    "Pengodean video gagal. Pembersihan file yang tidak valid sedang dicoba."
                                                VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ->
                                                    "Tidak ada data video valid. Pembersihan file yang tidak valid sedang dicoba."
                                                VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR ->
                                                    "Perekam mengalami kesalahan. Pembersihan file yang tidak valid sedang dicoba."
                                                else ->
                                                    "Perekaman gagal (kode ${event.error}). Pembersihan file keluaran dicoba bila tersedia."
                                            }
                                            onStateChanged(State.VideoFailed(message))
                                        }
                                        VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS -> {
                                            onStateChanged(
                                                State.VideoFailed(
                                                    "Pengaturan lokasi penyimpanan video tidak valid."
                                                )
                                            )
                                        }
                                        else -> onStateChanged(
                                            State.VideoFailed(
                                                "Video gagal diselesaikan (kode ${event.error})."
                                            )
                                        )
                                    }
                                }
                                else -> onStateChanged(State.VideoSaved(displayName))
                            }
                            applyPendingViewportRefreshIfSafe()
                        }
                        is VideoRecordEvent.Status -> Unit
                        else -> Unit
                    }
                }
        } catch (error: Exception) {
            activeRecording = null
            activeRecordingGeneration = null
            pendingVideoFailure = null
            onStateChanged(
                State.VideoFailed(error.message ?: "Tidak dapat memulai rekaman.")
            )
        }
    }

    /** Stop an active recording after a pause/resume failure and wait for Finalize. */
    private fun failActiveRecording(message: String) {
        val recording = activeRecording
        if (recording == null) {
            pendingVideoFailure = null
            onStateChanged(State.VideoFailed(message))
            return
        }

        pendingVideoFailure = message
        onStateChanged(State.FinalizingVideo)
        try {
            recording.stop()
        } catch (stopError: Exception) {
            val stopMessage = "$message Tidak dapat menghentikan rekaman: " +
                (stopError.message ?: "kesalahan tidak diketahui.")
            pendingVideoFailure = stopMessage
            // close() is the documented equivalent of stop() and is idempotent.
            // Keep the Recording reference until Finalize confirms the final state.
            try {
                recording.close()
            } catch (closeError: Exception) {
                pendingVideoFailure = "$stopMessage Gagal menutup rekaman: " +
                    (closeError.message ?: "kesalahan tidak diketahui.")
            }
            onStateChanged(State.FinalizingVideo)
        }
    }

    fun pauseRecording() {
        if (stopped || !hostStarted) return
        try {
            activeRecording?.pause()
        } catch (error: Exception) {
            failActiveRecording(error.message ?: "Tidak dapat menjeda rekaman.")
        }
    }

    fun resumeRecording() {
        if (stopped || !hostStarted) return
        try {
            activeRecording?.resume()
        } catch (error: Exception) {
            failActiveRecording(error.message ?: "Tidak dapat melanjutkan rekaman.")
        }
    }

    fun stopRecording() {
        if (stopped) return
        val recording = activeRecording ?: return
        onStateChanged(State.FinalizingVideo)
        try {
            recording.stop()
        } catch (error: Exception) {
            val message = "Tidak dapat menghentikan rekaman: " +
                (error.message ?: "kesalahan tidak diketahui.")
            pendingVideoFailure = message
            // Retain the active reference until Finalize; close() is safe to retry.
            try {
                recording.close()
            } catch (closeError: Exception) {
                pendingVideoFailure = "$message Gagal menutup rekaman: " +
                    (closeError.message ?: "kesalahan tidak diketahui.")
            }
            onStateChanged(State.FinalizingVideo)
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        generation++
        // A photo transaction owns an open MediaStore stream until its callback
        // closes and publishes/deletes the row. Keep teardown pending meanwhile.
        pendingViewportRefresh = false
        viewportRefreshCheckToken++
        viewportRefreshCheckScheduled = false
        unregisterDisplayListener()
        pendingViewportListener?.let(previewView::removeOnLayoutChangeListener)
        pendingViewportListener = null
        pendingPreview?.setSurfaceProvider(null)
        pendingPreview = null

        val recording = activeRecording
        if (recording != null || photoCaptureInProgress) {
            teardownPending = true
            if (recording != null) {
                teardownRecordingGeneration = activeRecordingGeneration ?: (generation - 1)
                pendingVideoFailure = null
                try {
                    // Keep the use cases bound until CameraX delivers Finalize.
                    recording.stop()
                } catch (stopError: Exception) {
                    pendingVideoFailure = "Penghentian rekaman mengalami kendala: " +
                        (stopError.message ?: "kesalahan tidak diketahui.")
                    // Do not unbind the VideoCapture while its Recording is unresolved.
                    // close() is equivalent to stop(); Finalize remains authoritative.
                    try {
                        recording.close()
                    } catch (closeError: Exception) {
                        pendingVideoFailure = pendingVideoFailure +
                            " Penutupan rekaman juga gagal: " +
                            (closeError.message ?: "kesalahan tidak diketahui.")
                    }
                }
            }
            return
        }

        finishTeardown()
    }

    /** Release only this session's use cases after any active recording finalizes. */
    private fun finishTeardown() {
        if (!stopped || teardownPending &&
            (activeRecording != null || photoCaptureInProgress)
        ) return
        removeCameraStateObserver()
        teardownPending = false
        teardownRecordingGeneration = null

        val currentProvider = provider
        val currentPreview = ownedPreview
        val currentImageCapture = ownedImageCapture
        val currentVideoCapture = ownedVideoCapture
        provider = null
        ownedPreview = null
        ownedImageCapture = null
        ownedVideoCapture = null

        currentPreview?.setSurfaceProvider(null)
        if (currentProvider != null) {
            try {
                val ownedUseCases = listOfNotNull(
                    currentPreview,
                    currentImageCapture,
                    currentVideoCapture
                )
                if (ownedUseCases.isNotEmpty()) {
                    currentProvider.unbind(*ownedUseCases.toTypedArray())
                }
            } catch (_: Exception) {
                // Teardown is best-effort; never unbind use cases owned by another session.
            }
        }
        onStateChanged(State.Idle)
        if (restartAfterTeardown) {
            restartAfterTeardown = false
            start()
        }
    }
}
