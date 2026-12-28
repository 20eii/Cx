package com.framemark.cx

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executor

/**
 * Owns the Preview and ImageCapture use cases for one lifecycle/PreviewView pair.
 *
 * All CameraX binding and callbacks are serialized on the main executor.
 * A generation token prevents a late provider callback from binding after stop().
 */
internal class CameraXSession(
    context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onStateChanged: (State) -> Unit
) {
    sealed interface State {
        data object Idle : State
        data object Starting : State
        data object Running : State
        data object CapturingPhoto : State
        data class PhotoSaved(val displayName: String) : State
        data class PhotoFailed(val message: String) : State
        data class Failed(val message: String) : State
    }

    private val appContext = context.applicationContext
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)

    private var generation = 0
    private var stopped = true
    private var provider: ProcessCameraProvider? = null
    private var ownedPreview: Preview? = null
    private var ownedImageCapture: ImageCapture? = null

    fun start() {
        if (!stopped) return
        stopped = false
        val requestGeneration = ++generation
        onStateChanged(State.Starting)

        try {
            val providerFuture = ProcessCameraProvider.getInstance(appContext)
            providerFuture.addListener({
                if (stopped || requestGeneration != generation) return@addListener

                try {
                    val cameraProvider = providerFuture.get()
                    val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val imageCapture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setTargetRotation(rotation)
                        .build()

                    try {
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageCapture
                        )
                        provider = cameraProvider
                        ownedPreview = preview
                        ownedImageCapture = imageCapture
                        onStateChanged(State.Running)
                    } catch (error: Exception) {
                        preview.setSurfaceProvider(null)
                        onStateChanged(
                            State.Failed(error.message ?: "Tidak dapat mengaktifkan kamera.")
                        )
                    }
                } catch (error: Exception) {
                    onStateChanged(
                        State.Failed(error.message ?: "Gagal menyiapkan CameraX.")
                    )
                }
            }, mainExecutor)
        } catch (error: Exception) {
            onStateChanged(
                State.Failed(error.message ?: "Tidak dapat memulai kamera.")
            )
        }
    }

    fun takePhoto() {
        val imageCapture = ownedImageCapture ?: return
        if (stopped) return

        imageCapture.targetRotation = previewView.display?.rotation ?: imageCapture.targetRotation
        val resolver = appContext.contentResolver
        val displayName = "CX_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/Cx"
                )
            }
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            resolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ).build()

        val requestGeneration = generation
        onStateChanged(State.CapturingPhoto)
        try {
            imageCapture.takePicture(
                outputOptions,
                mainExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        if (stopped || requestGeneration != generation) return
                        onStateChanged(State.PhotoSaved(displayName))
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (stopped || requestGeneration != generation) return
                        onStateChanged(
                            State.PhotoFailed(exception.message ?: "Gagal menyimpan foto.")
                        )
                    }
                }
            )
        } catch (error: Exception) {
            onStateChanged(
                State.PhotoFailed(error.message ?: "Tidak dapat mengambil foto.")
            )
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        generation++

        val currentProvider = provider
        val currentPreview = ownedPreview
        val currentImageCapture = ownedImageCapture
        provider = null
        ownedPreview = null
        ownedImageCapture = null

        if (currentProvider != null) {
            try {
                val ownedUseCases = listOfNotNull(currentPreview, currentImageCapture)
                if (ownedUseCases.isNotEmpty()) {
                    currentProvider.unbind(*ownedUseCases.toTypedArray())
                }
            } catch (_: Exception) {
                // Teardown is best-effort; never unbind use cases owned by another session.
            }
        }
        onStateChanged(State.Idle)
    }
}
