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
- Preview, still-photo, and video target rotations follow the active PreviewView display rotation; a display listener updates them when the screen rotates, including during an active recording.
- A small on-preview diagnostic label exposes the current Android display rotation (ROTATION_0/90/180/270) for physical-device orientation checks.
- PreviewView uses FILL_CENTER and COMPATIBLE mode; no manual preview rotation.

## Build
Open this repository in Android Studio with JDK 17 and allow Gradle sync.

## Next milestones
1. Add runtime microphone permission and optional audio recording.
2. Add camera switching, flash/torch controls, and structured capability checks.
3. Validate behavior on physical devices, including Samsung Galaxy A51, across portrait, reverse portrait, and both landscape orientations.

No build, tests, lint, or CI are run automatically as part of this work.
