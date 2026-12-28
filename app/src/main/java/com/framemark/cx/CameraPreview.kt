package com.framemark.cx

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner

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
    val session = remember(context, lifecycleOwner, previewView) {
        CameraXSession(
            context = context,
            lifecycleOwner = lifecycleOwner,
            previewView = previewView,
            onStateChanged = { sessionState = it }
        )
    }

    DisposableEffect(session) {
        session.start()
        onDispose { session.stop() }
    }

    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize()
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
            is CameraXSession.State.Failed -> Text(
                text = state.message,
                color = Color.White,
                modifier = Modifier.align(Alignment.Center).padding(24.dp)
            )
        }

        if (sessionState is CameraXSession.State.Running ||
            sessionState is CameraXSession.State.PhotoSaved ||
            sessionState is CameraXSession.State.PhotoFailed
        ) {
            Button(
                onClick = session::takePhoto,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp)
            ) {
                Text("Ambil foto")
            }
        }
    }
}
