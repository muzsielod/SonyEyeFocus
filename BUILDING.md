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

- Detection mode: HUMAN (Sony landmarks), PET (experimental local paired-eye heuristic), AUTO (human first, pet fallback)
- Shutter button from the menu: launch Live View immediately; START LIVE VIEW remains available through ENTER
- UP / DOWN: select menu row (the highlighted row scrolls into view without taking focus away from the activity)
- LEFT / RIGHT: change the selected setting
- ENTER: open Live View / activate selected item
- Select EXIT APP and confirm to exit; alternatively, press DELETE twice within one second
- **Long-press DELETE: open the built-in diagnostic screen**
- Magnification options: 2.0x, 4.0x, 5.9x and MAX (highest ratio reported by the camera)
- Eye-loss hold: 4 seconds (default), 3 seconds, 5 seconds, or Unlimited (keep the last magnified position until shutter)

### Live View

- FN: temporarily toggle automatic eye magnification
- ENTER: resume automatic eye tracking, or enter manual magnifier mode
- Direction keys: manually move the magnification window
- Half-press shutter: deliberately ignored; EyeFocus does not autofocus
- Full shutter: return to the full frame and request a normal camera capture
- DELETE: return to the menu; a second DELETE within one second opens the exit confirmation

Pet-eye mode uses a conservative local paired-dark-pupil / brighter-surround heuristic on the Sony JPEG preview stream. It is experimental and may miss animals, poses or difficult lighting; it is not a trained animal detector. HUMAN uses Sony FaceInfo landmarks; AUTO prefers human landmarks and falls back to the pet heuristic after human tracking is absent. The overlay uses equally sized compact markers for both eyes and is hidden completely while magnification is active. The numeric sharpness scores and eye labels are not displayed; marker colour alone indicates the local sharpness estimate (green = near the best recent score, amber = detected/tracking, purple = secondary eye, cyan = manual selection). This is not Sony AF-lock confirmation. The app explicitly opens CameraEx with preview enabled and the camera's current settings inherited. The physical MENU key is passed through to the camera firmware; while the native menu is open, EyeFocus temporarily passes directional/navigation keys through as well. PLAY is passed through to Sony's native playback rather than opening an in-app photo viewer. The configurable eye-loss hold now defaults to 4 seconds; 3 seconds, 5 seconds, and Unlimited remain available.

The diagnostic screen opens the native camera preview, reports supported face-detection modes and native magnification levels, logs face/eye coordinates, and lets ENTER test the camera's native magnifier. Logs are written to `/SonyEyeFocus/diagnostics.txt` on the memory card when external storage is available.

## Important prototype status

The Sony APIs are present in OpenMemories Framework stubs, but their behavior must be confirmed on the physical ILCE-7. In particular:

- Whether ILCE-7 firmware 3.20 reports face/eye coordinates through `FaceInfo`.
- Whether the reported eye points use the expected camera coordinate space.
- Which preview-magnification levels the ILCE-7 actually supports. MAX cannot exceed the highest native level reported by the body.
- Whether preview magnification and face detection can run together without affecting shutter operation.
- Whether the local preview sharpness score correlates well with manual eye focus under different lighting and eye detail.

The diagnostic screen is part of the application. No separate diagnostic APK is required.


## Native playback and return to EyeFocus

The PLAY key is left to Sony's native firmware playback. When EyeFocus loses its Activity focus, it releases CameraEx and restarts it when Android resumes the Activity. A foreground service with an ongoing notification polls Sony's `ScalarInput.getKeyStatus()` for PLAY, PREVIEW, and shutter keys; a new press asks Android to bring EyeFocus back, restoring Live View if that was the last active screen. The service is normally stopped after the user confirms EXIT APP or the double-DELETE shortcut.

Background key polling depends on Sony firmware exposing `ScalarInput` statuses to a background service, which is not guaranteed by the public stubs and must be tested on the ILCE-7. Android or Sony firmware may still stop the service or block a background Activity launch. If PLAY or shutter does not return to EyeFocus on the camera, reopen it from the PlayMemories camera-app launcher. `android:alwaysRetainTaskState` preserves the app task where Android permits, but cannot override firmware that terminates the task.
