package com.framemark.cx

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executor

/**
 * Owns exactly one Preview use case for one lifecycle/PreviewView pair.
 *
 * All state transitions and CameraX binding happen on the main executor.
 * A generation token prevents an old provider callback from binding after stop().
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
        data class Failed(val message: String) : State
    }

    private val appContext = context.applicationContext
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)

    private var generation = 0
    private var stopped = true
    private var provider: ProcessCameraProvider? = null
    private var ownedPreview: Preview? = null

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
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }

                    try {
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview
                        )
                        provider = cameraProvider
                        ownedPreview = preview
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

    fun stop() {
        if (stopped) return
        stopped = true
        generation++

        val currentProvider = provider
        val currentPreview = ownedPreview
        provider = null
        ownedPreview = null

        if (currentProvider != null && currentPreview != null) {
            try {
                currentProvider.unbind(currentPreview)
            } catch (_: Exception) {
                // Teardown is best-effort; never unbind use cases owned by another session.
            }
        }
        onStateChanged(State.Idle)
    }
}
