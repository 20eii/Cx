package com.framemark.cx

import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Minimal lifecycle-bound CameraX preview.
 * PreviewView owns preview crop/scale; CameraX owns sensor/display rotation.
 * Never add a second manual rotation to the preview surface.
 */
@Composable
fun CameraPreview(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    DisposableEffect(lifecycleOwner, previewView) {
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var preview: Preview? = null
        var disposed = false

        future.addListener({
            // The provider future may complete after this composable is disposed.
            if (disposed) return@addListener

            val cameraProvider = future.get()
            val cameraPreview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            try {
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    cameraPreview
                )
                provider = cameraProvider
                preview = cameraPreview
            } catch (_: Exception) {
                cameraPreview.setSurfaceProvider(null)
            }
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            disposed = true
            val ownedProvider = provider
            val ownedPreview = preview
            if (ownedProvider != null && ownedPreview != null) {
                ownedProvider.unbind(ownedPreview)
            }
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}
