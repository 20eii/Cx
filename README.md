# Cx Camera

Clean Android CameraX foundation using Kotlin and Jetpack Compose.

## Current foundation
- Runtime camera permission flow.
- A dedicated `CameraXSession` owns the Preview use case and its lifecycle binding.
- Explicit session states: idle, starting, running, and failed.
- Generation token prevents a late provider callback from binding after session teardown.
- Teardown unbinds only the Preview use case owned by that session.
- PreviewView uses FILL_CENTER and COMPATIBLE mode.
- CameraX and PreviewView own preview orientation and crop transforms; no manual preview rotation.

## Build
Open this repository in Android Studio with JDK 17 and allow Gradle sync.

## Next milestones
1. Add ImageCapture with MediaStore output and capture state.
2. Add VideoCapture/Recorder with recording state and reliable finalization.
3. Handle display rotation for still/video target rotation without manually rotating preview.
4. Add camera switching, flash/torch controls, and structured capability checks.
5. Validate behavior on physical devices, including Samsung Galaxy A51.

No build, tests, lint, or CI are run automatically as part of this work.
