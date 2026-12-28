# Cx Camera

Clean Android CameraX foundation using Kotlin and Jetpack Compose.

## Current foundation
- Runtime permission flow for camera access and legacy external storage on Android 9 and older.
- A dedicated `CameraXSession` owns Preview, ImageCapture, and VideoCapture use cases.
- Still photos are saved as JPEG files in the device Pictures/Cx collection through MediaStore.
- Video is saved as MP4 in Movies/Cx through MediaStore.
- Video controls support start, pause, resume, and stop.
- The UI waits for CameraX's Finalize event before reporting a video as saved.
- Video capture is currently silent; microphone access and audio recording will be added as a separate opt-in step.
- Generation token prevents late provider/capture callbacks from updating a stopped session.
- Teardown stops the active recording and unbinds only use cases owned by this session.
- Still and video target rotations are refreshed from the PreviewView display rotation when capture/recording starts.
- PreviewView uses FILL_CENTER and COMPATIBLE mode; no manual preview rotation.

## Build
Open this repository in Android Studio with JDK 17 and allow Gradle sync.

## Next milestones
1. Add runtime microphone permission and optional audio recording.
2. Handle display rotation changes throughout an active session for still/video target rotation.
3. Add camera switching, flash/torch controls, and structured capability checks.
4. Validate behavior on physical devices, including Samsung Galaxy A51.

No build, tests, lint, or CI are run automatically as part of this work.
