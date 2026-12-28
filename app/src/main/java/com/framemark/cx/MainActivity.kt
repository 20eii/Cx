package com.framemark.cx

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recover the exact journaled photo row before broad stale-pending
        // cleanup. If recovery fails, skip broad cleanup this launch so it
        // cannot delete a READY photo that recovery may still be able to publish.
        MediaStorePhotoOutput.recoverInterrupted(applicationContext) { recovered ->
            if (recovered) {
                MediaStoreRecovery.cleanupStalePending(applicationContext)
            }
        }
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    CameraPermissionGate()
                }
            }
        }
    }
}

@Composable
private fun CameraPermissionGate() {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val preferences = remember(context) {
        context.getSharedPreferences("camera_permissions", 0)
    }
    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }.toTypedArray()
    }

    fun hasAllPermissions(): Boolean = requiredPermissions.all { permission ->
        ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun shouldOpenSettings(): Boolean {
        if (activity == null || !preferences.getBoolean("request_attempted", false)) {
            return false
        }
        return requiredPermissions.any { permission ->
            ContextCompat.checkSelfPermission(context, permission) !=
                PackageManager.PERMISSION_GRANTED &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        }
    }

    var granted by remember { mutableStateOf(hasAllPermissions()) }
    var permanentlyDenied by remember { mutableStateOf(shouldOpenSettings()) }
    var showRationale by remember { mutableStateOf(false) }

    // Re-check permissions when returning from Settings or another foreground transition.
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = hasAllPermissions()
                permanentlyDenied = shouldOpenSettings()
                if (granted) showRationale = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        granted = hasAllPermissions()
        permanentlyDenied = shouldOpenSettings()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        granted = results.values.all { it } && hasAllPermissions()
        permanentlyDenied = !granted && shouldOpenSettings()
        showRationale = !granted && !permanentlyDenied
    }

    fun requestPermissions() {
        preferences.edit().putBoolean("request_attempted", true).apply()
        permissionLauncher.launch(requiredPermissions)
    }

    LaunchedEffect(Unit) {
        if (!granted && !preferences.getBoolean("request_attempted", false)) {
            requestPermissions()
        }
    }

    if (granted) {
        CameraScreen()
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Text(
                    text = when {
                        permanentlyDenied ->
                            "Izin kamera ditolak permanen. Aktifkan izin dari Pengaturan aplikasi."
                        showRationale ->
                            "Cx membutuhkan izin kamera agar fitur foto dan video dapat digunakan."
                        else -> if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            "Izin kamera dan penyimpanan diperlukan untuk menggunakan kamera."
                        } else {
                            "Izin kamera diperlukan untuk menggunakan kamera."
                        }
                    },
                    color = Color.White
                )
                if (permanentlyDenied) {
                    Button(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)
                            )
                            settingsLauncher.launch(intent)
                        }
                    ) {
                        Text("Buka Pengaturan aplikasi")
                    }
                } else {
                    Button(onClick = ::requestPermissions) {
                        Text(if (showRationale) "Izinkan kamera" else "Coba lagi")
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraScreen() {
    CameraPreview(modifier = Modifier.fillMaxSize())
}
