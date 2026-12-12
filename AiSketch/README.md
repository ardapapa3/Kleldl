# AI Sketch Drawing

Android app (Kotlin, Gradle Kotlin DSL, minSdk 29, targetSdk 35). Pick a photo and watch it being
redrawn on a blank white page, stroke by stroke, like a pencil sketch. Gemini analyses the photo
first; the strokes themselves are computed on the phone.

## Verification status (please read)

| What | Status |
|---|---|
| Drawing engine, JSON parsing, Gemini client logic (`engine/`, `ai/`) | Compiled with Kotlin 2.0.21 and covered by 34 JUnit tests, which passed. The Gemini client was tested against a local fake server only. |
| Rendering quality of the engine | Checked by eye on three sample photos on a desktop JVM. |
| Android code (UI, overlay, storage, picker, services) | **Written but not run on a device or emulator.** It is compiled by the GitHub Actions workflow in `.github/workflows/build.yml`. |
| Real Gemini API with a real key | **Not tested.** Requests follow the current public REST docs (see below). |

Do not treat the app as verified until the workflow is green and you have tried it on a phone.

## Build

* Android Studio (Ladybug or newer): open this folder, let Gradle sync, run the `app` configuration.
* Command line (JDK 17): `./gradlew testDebugUnitTest assembleDebug assembleRelease`
  APKs: `app/build/outputs/apk/debug/` and `app/build/outputs/apk/release/`.
* GitHub: the workflow builds on every push and uploads both APKs as the `AiSketch-apk` artifact.

The release APK is signed with the **debug key** so it installs. Add your own `signingConfig` before
distributing it.

## Install and first run

1. Install the APK (allow "install unknown apps" for your file manager or browser).
2. Create a Gemini API key at https://aistudio.google.com/apikey and paste it into the first screen.
   **Connect and Save** validates it with Google first; **Test API Connection** only checks it.
3. Allow **Display over other apps** when asked. The floating pencil button then appears.
4. Tap the button, then **Upload Image**. The Photo Picker needs no storage permission.

Without the overlay permission, **Open drawing page in app** still works.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` | Reach the Gemini API; detect "offline" |
| `SYSTEM_ALERT_WINDOW` | Draw the button, panel and white page over other apps (only the app's own windows; nothing is read) |
| `FOREGROUND_SERVICE` + `_SPECIAL_USE` | Keep the floating menu alive (Android 14 requires a declared type) |
| `POST_NOTIFICATIONS` (Android 13+) | Show the "floating menu is on" notice with Show/hide and Stop actions |

Not used: storage/media permissions, AccessibilityService, camera, location.

## Gemini setup

* Endpoint: `https://generativelanguage.googleapis.com/v1beta` (`models.list`, `models:generateContent`).
* The key goes in the `x-goog-api-key` header, never in a URL.
* The model is chosen from `models.list` (newest Flash first), so a retired model name does not break the app.
* The answer is requested as JSON against a schema, then parsed strictly and clamped before use.
  If the structured-output field layout is rejected, the client retries with older layouts.
* If Gemini is unreachable, the key is bad, the quota is used up or the answer is unusable, the
  drawing continues with local edge detection and the panel says so.

## How the API key is stored, and the limits

* Encrypted with AES-256-GCM using a key held in the Android Keystore (StrongBox when available).
  Only IV + ciphertext are stored. Never hard-coded, never logged, excluded from backups.
* The key screen is `FLAG_SECURE` (no screenshots / recents thumbnail).
* The key can be replaced or deleted any time; deleting it locks the app and stops the floating menu.
* **Limit:** any key used on the device can be extracted from a rooted or compromised phone, and the
  plaintext exists in memory while a request is made. Use a key with a small quota. A published app
  should call Gemini through its own backend instead.

## Drawing engine

Image → grayscale → blur → Sobel gradients → non-maximum suppression → hysteresis (threshold scaled
per region by Gemini's detail map) → thinning → chains → smoothing → strokes, plus tonal hatching.
Stroke order: temporary guide and construction lines, outlines, detail, then shading.

* **Automatic Sketch Cleanup** fades only the temporary layer (guides and construction lines) near
  the end. The two layers are separate bitmaps, so the final drawing is never erased.
* Speeds: Slow / Medium / Fast (about 120 / 60 / 25 s for a typical image); pause and resume keep
  the exact position. Quality changes the working resolution and the amount of detail.
* OpenCV is **not** used. The pipeline is pure Kotlin so it can be unit-tested on a plain JVM and
  adds no native libraries or per-ABI APK splits.

## Project layout

`MainActivity` (key setup, home) · `DrawingActivity` (in-app page) · `overlay/FloatingOverlayService`,
`FloatingMenuView` · `draw/DrawingController`, `DrawingCanvasView` · `engine/*` (image processing,
path generation, animation, cleanup) · `ai/*` (`GeminiApiManager`, `ImageAnalysisManager`) ·
`security/*` (`SecureStorageManager`, `ApiKeyManager`) · `settings/SettingsManager` ·
`permissions/PermissionManager` · `image/ImagePickerManager`.

## Known simplifications

* The UI is built in code (no XML layouts, no Compose) to keep the dependency list to AndroidX core/activity/lifecycle and coroutines.
* Pencil rendering is vector strokes with varying pressure and slight wobble, not texture bitmaps.
* The in-memory drawing is rebuilt from the cached photo after the process dies ("Restart"); the animation position itself is not saved.
