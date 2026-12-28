# Cx Camera

Clean Android CameraX foundation using Kotlin and Jetpack Compose.

## Current foundation
- Runtime camera permission flow.
- CameraX Preview bound to the current LifecycleOwner.
- PreviewView uses FILL_CENTER and COMPATIBLE mode.
- CameraX and PreviewView own preview orientation and crop transforms.
- Preview use case is explicitly unbound when the composable leaves composition.

## Build
Open this repository in Android Studio with JDK 17 and allow Gradle sync.

## Next milestones
1. Extract a dedicated CameraX session/controller with explicit state and error reporting.
2. Add ImageCapture and MediaStore photo output.
3. Add VideoCapture/Recorder and reliable recording finalization.
4. Handle display rotation for still/video target rotation without manually rotating preview.
5. Validate behavior on physical devices, including Samsung Galaxy A51.

No build, tests, lint, or CI are run automatically as part of this initial scaffold.
