# Cx Camera

Clean Android CameraX foundation using Kotlin and Jetpack Compose.

## Current foundation
- Runtime permission flow for camera access and legacy external storage on Android 9 and older.
- Camera permission is re-checked on every `ON_RESUME`, so revoking it in system Settings removes the camera screen instead of continuing with stale permission state.
- Permission requests persist whether a request has already been attempted. When Android no longer offers the permission rationale, the gate directs the user to this app's system settings instead of repeatedly launching a request that cannot succeed.
- On Android 10 and newer, startup recovery asynchronously removes only this app's pending MediaStore rows in `Pictures/Cx/` and `Movies/Cx/` that are older than 24 hours. The query explicitly includes pending rows (Android 11+ uses `QUERY_ARG_MATCH_PENDING` with `MATCH_ONLY`); deletion is similarly scoped to pending rows. Recent pending items are preserved; cleanup failures are non-fatal. Android 9 and older are skipped because this recovery uses scoped-storage pending-item semantics.
- CameraX artifacts are pinned to 1.5.3. This stable line includes improved `VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE` reporting; the UI explains that a video output may exist after a storage failure but is not guaranteed to be complete or playable. Storage-full behavior still requires physical-device validation.
- Camera session state is intentionally transient: after Android recreates the app process, a fresh `CameraXSession` and provider binding are created; an in-progress recording is not resumed automatically.
- A force-stop, process kill, or device shutdown during recording may prevent CameraX from delivering `VideoRecordEvent.Finalize`; only a successful Finalize is treated as a saved clip. Video output-option construction is guarded so setup exceptions become an in-app recording failure. If CameraX/provider creates a MediaStore row and then fails before delivering a URI-bearing Finalize event, Android 10+ pending-row recovery can remove it after 24 hours; Android 9 has no equivalent pending marker or exact-URI recovery for that narrow startup-failure case. Startup recovery removes abandoned pending rows after 24 hours but cannot reconstruct or guarantee playback of an interrupted MP4. On Android 10+ this recovery can remove CameraX's abandoned pending video row. Android 9 and older have no `IS_PENDING` transaction state for this output path, so an interrupted legacy video row may remain; the app deliberately does not delete old `CX_` videos by age because it cannot safely distinguish an incomplete recording from a valid clip.
- A dedicated `CameraXSession` owns Preview, ImageCapture, and VideoCapture use cases.
- Still photos are saved as JPEG files in the device Pictures/Cx collection through an app-owned MediaStore output transaction.
- On Android 9 and older, the legacy MediaStore `DATA` path is explicitly set to `Pictures/Cx/` and the directory is created before insertion; Android 10+ uses `RELATIVE_PATH` and `IS_PENDING`.
- Photo capture creates a uniquely owned MediaStore row and gives CameraX its output stream. On Android 10 and newer the row remains `IS_PENDING=1` until CameraX reports success; only then is it published. Failed capture, failed stream close, or failed publication triggers best-effort deletion of that exact row, without filename/time-based matching.
- Photo storage errors inspect nested `ENOSPC` and SQLite-full causes and show a specific Indonesian storage-full message instead of a generic capture failure. Stream-close and publication failures are also surfaced as save failures; cleanup keeps the journal until deletion is confirmed.
- Photo publication recovery is idempotent: if the app is killed after MediaStore publication but before journal clearing, startup verifies whether the row is already published (or already absent) before clearing the journal.
- Photo output writes a durable SharedPreferences journal containing the exact MediaStore URI and transaction phase before CameraX receives the stream. On startup, an interrupted `writing` transaction is deleted by exact URI; a `ready` transaction is preserved and, on Android 10+, its pending row is published. This also provides immediate recovery for an interrupted Android 9 write, where `IS_PENDING` is unavailable. The journal is a single active-photo slot, matching the session's one-photo-at-a-time guard. Because MediaStore insertion and SharedPreferences commits are separate provider operations, a narrow process-death window remains between row insertion and the URI journal commit; on Q+ the existing 24-hour pending-row recovery covers that case, while Android 9 cannot guarantee recovery if death occurs inside that tiny window.
- CameraX's `OutputStream` option returns no saved URI in `OutputFileResults`; the app retains the URI it inserted and owns the stream lifecycle.
- Video is saved as MP4 in Movies/Cx through MediaStore. Android 10+ uses `RELATIVE_PATH`; Android 9 and older create the legacy Movies/Cx directory and set the exact MediaStore `DATA` path before CameraX inserts the video row.
- Video controls support start, pause, resume, and stop.
- The UI waits for CameraX's Finalize event before reporting a video as saved.
- Video finalization distinguishes valid partial outputs (file-size limit, duration limit, or inactive source) from malformed outputs. For insufficient storage, the app checks CameraX's output URI to explain whether a media row was produced; malformed outputs are submitted for best-effort asynchronous deletion, and the UI does not claim deletion succeeded.
- Video capture is currently silent; microphone access and audio recording will be added as a separate opt-in step.
- Generation token prevents late provider/capture callbacks from updating a stopped session.
- CameraX use cases remain lifecycle-bound across background/foreground transitions; host start refreshes display/viewport state, while host stop unregisters display listeners and requests finalization of an active video clip. If `Recording.stop()` throws, the app tries the documented idempotent `Recording.close()` fallback and retains the recording reference until `VideoRecordEvent.Finalize` confirms the outcome.
- User camera actions (capture, record, focus, zoom, exposure, flash/torch, retry, and lens switching) are gated while the host is stopped; an in-flight recording can still be stopped/finalized during the stop transition.
- Teardown stops the active recording and unbinds only use cases owned by this session.
- Preview, still-photo, and video target rotations follow the active PreviewView display rotation; a display listener updates them when the screen rotates, including during an active recording.
- A small on-preview diagnostic label exposes the current Android display rotation (ROTATION_0/90/180/270) for physical-device orientation checks.
- PreviewView uses FILL_CENTER and COMPATIBLE mode; no manual preview rotation.
- Preview, ImageCapture, and VideoCapture are bound in one UseCaseGroup using PreviewView.viewPort, so CameraX applies a shared sensor crop for the initial laid-out preview viewport.
- Initial binding waits until PreviewView has a valid non-zero viewport; pending layout callbacks are removed on successful bind, startup failure, or teardown.
- Camera retry and lens switching are blocked while a still photo is in flight; session teardown waits for the photo callback and MediaStore transaction to close/publish/delete its exact row before unbinding use cases. Late callbacks still complete transaction cleanup after the session generation is invalidated.
- Layout-size and display-rotation changes are detected against the last bound viewport. CameraX use cases are rebound with a fresh ViewPort only when safe; refresh is deferred until an active photo/video operation completes, and until the host is STARTED.
- Display target rotations continue to update immediately, including during recording. If the viewport changes mid-recording, the active clip is not interrupted; the shared crop is refreshed after Finalize.
- VideoCapture uses MIRROR_MODE_ON_FRONT_ONLY so front-camera video follows the default mirrored PreviewView while rear-camera video remains unmirrored.
- Front-camera photos set ImageCapture.Metadata.reversedHorizontal in JPEG EXIF so compatible image viewers display them mirrored like PreviewView; rear-camera photos keep this flag disabled. This is EXIF orientation metadata, not a pixel-level rewrite, so viewers that ignore EXIF may display the unmirrored sensor image.
- Flash and torch controls are capability-gated per bound lens using CameraInfo.hasFlashUnit(); still-photo flash cycles Off/Auto/On, while continuous torch uses CameraControl.enableTorch() and CameraInfo.torchState for UI state. Torch remains available during video capture when the active camera reports a flash unit.
- Zoom uses CameraInfo.zoomState as the source of truth and CameraControl.setLinearZoom() for a normalized slider; the displayed ratio and supported range update when the active lens changes.
- Tap-to-focus uses PreviewView.meteringPointFactory with FocusMeteringAction AF/AE regions, checks CameraInfo.isFocusMeteringSupported() before dispatch, and applies a short auto-cancel window. CameraX applies the preview's crop/rotation transform; request IDs ensure only the latest tap can publish a result, and teardown/lens changes invalidate outstanding focus callbacks.
- Torch and focus command completions are guarded by camera identity, session generation, and request order so late results from a previous lens cannot overwrite the active lens UI state.
- Exposure compensation is shown only when the active lens supports it; the slider uses that lens's actual compensation index range and step size, displays the resulting EV, and reads back CameraInfo.exposureState after each completed request.

## Build
Open this repository in Android Studio with JDK 17 and allow Gradle sync.

## Next milestones
1. Add runtime microphone permission and optional audio recording.
2. Validate flash/torch behavior on physical devices, including lenses with and without flash hardware.
3. Validate front-camera photo EXIF mirroring and front-camera video mirroring on physical devices; confirm how the target gallery handles EXIF orientation.
4. Validate behavior on physical devices, including Samsung Galaxy A51, across portrait, reverse portrait, and both landscape orientations.
5. Validate photo and video capture with nearly-full and completely-full storage on Android 9, 10, 13, and 15; confirm partial-output handling and MediaStore cleanup.

No build, tests, lint, or CI are run automatically as part of this work.
