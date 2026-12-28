# Cx Camera

Clean Android CameraX foundation using Kotlin and Jetpack Compose.

## Current foundation
- Runtime permission flow for camera access and legacy external storage on Android 9 and older.
- A dedicated `CameraXSession` owns Preview and ImageCapture use cases.
- Explicit session states: idle, starting, running, capturing, photo saved, photo failed, and camera failed.
- Generation token prevents late provider/capture callbacks from updating a stopped session.
- Teardown unbinds only the use cases owned by this session.
- Still photos are saved as JPEG files in the device Pictures/Cx collection through MediaStore.
- ImageCapture target rotation is refreshed from the current PreviewView display rotation before capture.
- Capture failures leave the shutter available for retry.
- PreviewView uses FILL_CENTER and COMPATIBLE mode.
- CameraX and PreviewView own preview orientation and crop transforms; no manual preview rotation.

## Build
Open this repository in Android Studio with JDK 17 and allow Gradle sync.

## Next milestones
1. Add VideoCapture/Recorder with recording state, pause/resume, and reliable finalization.
2. Handle display rotation changes throughout an active session for still/video target rotation.
3. Add camera switching, flash/torch controls, and structured capability checks.
4. Validate behavior on physical devices, including Samsung Galaxy A51.

No build, tests, lint, or CI are run automatically as part of this work.
