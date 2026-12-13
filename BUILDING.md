# Building Sony EyeFocus

## Target environment

- Sony α7 ILCE-7 (original model), firmware 3.20
- PlayMemories Camera Apps runtime
- Minimum and target Android API: 10
- Compile SDK: Android 25
- Java source/target compatibility: 1.6
- Sony camera API compile stubs: OpenMemories Framework

The build uses Android Gradle Plugin 3.2.1 and Gradle 4.6. This is a newer host-side build toolchain than the original PMCA demo projects; it does not raise the app's minimum/target SDK or change its Java source compatibility.

## Build with Android SDK

Required developer components:

- JDK 8 for Gradle/Android Gradle Plugin
- Gradle 4.6
- Android SDK platform 25
- Android SDK Build Tools 28.0.3
- Internet access to Google Maven and JitPack for the OpenMemories Sony API stubs

Build:

```bash
gradle assembleDebug
```

The debug APK is written to:

```
app/build/outputs/apk/debug/app-debug.apk
```

The GitHub Actions workflow uses a dedicated clean SDK directory containing only Android platform 25 and Build Tools 28.0.3. This avoids incompatibilities between the older Android Gradle Plugin and new SDK package metadata installed on current hosted runners. The workflow publishes the debug APK as an artifact.

## Controls

### Main menu

- Detection mode: HUMAN (Sony CameraEx FaceInfo) or PET (dog-face cascade with optional eye refinement). There is no AUTO detection mode; HUMAN is the default.
- Shutter button from the menu: launch Live View immediately; START LIVE VIEW remains available through ENTER
- UP / DOWN: select menu row (the highlighted row scrolls into view without taking focus away from the activity)
- LEFT / RIGHT: change the selected setting
- ENTER: open Live View / activate selected item
- Select EXIT APP and confirm to exit; alternatively, press DELETE twice within one second
- **Long-press DELETE: open the built-in diagnostic screen**
- VIEW LAST PHOTO: open the camera-generated preview; return to Live View
- Magnification options: 2.0x, 4.0x, 5.9x and MAX (highest ratio reported by the camera)
- Eye-loss hold: 4 seconds (default), 3 seconds, 5 seconds, or Unlimited (keep the last magnified position until shutter)

### Live View

- FN: temporarily toggle automatic eye magnification
- ENTER: resume automatic eye tracking, or enter manual magnifier mode
- Long-press ENTER or press PLAY (if delivered to the app): view the latest photo; return to Live View
- Direction keys: manually move the magnification window
- Half-press shutter: deliberately ignored; EyeFocus does not autofocus
- Full shutter: return to the full frame and request a normal camera capture
- DELETE: return to the menu; a second DELETE within one second opens the exit confirmation

PET mode uses the bundled dog-face Haar cascade on the Sony JPEG preview stream. The user must select PET explicitly; Sony human FaceInfo detection is bypassed in this mode. A face region must remain stable for three preview frames for initial acquisition and five frames before switching to another face. The paired-dark-centre / brighter-surround eye refinement is then restricted to the upper area of that detected face. Eye pairs require four stable frames for initial acquisition and six before switching; if a reliable pair is unavailable, the native magnifier targets the detected face centre instead. The face-centre fallback draws no eye markers. This is a compact classical Haar classifier, not a neural-network detector; it can still miss small, side-on, occluded, or poorly lit dogs. The model's BSD 3-Clause notice is included in `app/src/main/assets/DOG_FACE_MODEL_LICENSE.txt`. HUMAN continues to use the existing Sony FaceInfo landmarks and magnification path. The overlay uses equally sized compact markers for both eyes and is hidden completely while magnification is active. The numeric sharpness scores and eye labels are not displayed; marker colour alone indicates the local sharpness estimate (green = near the best recent score, amber = detected/tracking, purple = secondary eye, cyan = manual selection). This is not Sony AF-lock confirmation. The app explicitly opens CameraEx with preview enabled and the camera's current settings inherited. The physical MENU key is passed through to the camera firmware; while the native menu is open, EyeFocus temporarily passes directional/navigation keys through as well. The configurable eye-loss hold now defaults to 4 seconds; 3 seconds, 5 seconds, and Unlimited remain available.

VIEW LAST PHOTO, delivered PLAY, and long-press ENTER open EyeFocus's playback screen for the newest image. PLAY, ENTER, full shutter, DELETE, or BACK returns to Live View. The physical PLAY key may be firmware-owned; use the menu or long-press ENTER if it is not delivered to EyeFocus.

Playback uses the public OpenMemories `MediaManager` / `ImageInfo` API to load the camera's screen-nail preview. Some Scalar firmware/image states can return a null screen-nail; the framework currently wraps that null and throws internally, so EyeFocus catches the failure and falls back to a sampled full JPEG stream (JPEG captures) or the camera thumbnail (when available for RAW captures). The full JPEG is sampled to screen dimensions and decoded as RGB_565 to avoid a full-resolution 24 MP Bitmap allocation. The Live View Activity remains beneath the playback Activity, releases CameraEx when paused, and reacquires it on resume. This is app-owned playback UI, not Sony's native playback screen; no private Sony playback classes or state constants are used.

The diagnostic screen opens the native camera preview, reports supported face-detection modes and native magnification levels, logs face/eye coordinates, and lets ENTER test the camera's native magnifier. Logs are written to `/SonyEyeFocus/diagnostics.txt` on the memory card when external storage is available.

## Important prototype status

The Sony APIs are present in OpenMemories Framework stubs, but their behavior must be confirmed on the physical ILCE-7. In particular:

- Whether ILCE-7 firmware 3.20 reports face/eye coordinates through `FaceInfo`.
- Whether the reported eye points use the expected camera coordinate space.
- Which preview-magnification levels the ILCE-7 actually supports. MAX cannot exceed the highest native level reported by the body.
- Whether preview magnification and face detection can run together without affecting shutter operation.
- Whether the local preview sharpness score correlates well with manual eye focus under different lighting and eye detail.

The diagnostic screen is part of the application. No separate diagnostic APK is required.


## Photo viewing and return to EyeFocus

The photo-view path is an EyeFocus-owned Activity using the public OpenMemories preview-image API. It displays the latest screen-nail, keeps Live View in the task back stack, and finishes back to shooting so Live View can reacquire CameraEx. It does not enter Sony's private playback framework. Verify viewer rendering, PLAY key delivery, and CameraEx reacquisition on the target ILCE-7 firmware.
