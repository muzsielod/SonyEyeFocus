# Building Sony EyeFocus

## Target environment

- Sony α7 ILCE-7 (original model), firmware 3.20
- PlayMemories Camera Apps runtime
- Minimum and target Android API: 10
- Compile SDK: Android 25
- Java source/target compatibility: 1.6
- Sony camera API compile stubs: OpenMemories Framework

## Build with Android SDK

The project uses the legacy Android Gradle Plugin 2.2.3 because the target camera runs an Android 2.3-era application environment.

Required developer components:

- JDK 8
- Gradle 2.14.1
- Android SDK platform 25
- Android Build Tools 25.0.2
- Internet access to JitPack for the OpenMemories Sony API stubs

Build:

```bash
gradle assembleDebug
```

The debug APK is written to:

```
app/build/outputs/apk/app-debug.apk
```

A GitHub Actions workflow builds the prototype on pushes to `prototype/**` and publishes the debug APK as a workflow artifact.

## Install on the camera

Use PMCA-RE to install the APK on the camera. The app is designed to run as a PlayMemories camera application; it is not a normal Android phone application.

## Controls

### Main menu

- UP / DOWN: select menu row
- LEFT / RIGHT: change the selected setting
- ENTER: open Live View / activate selected item
- DELETE: exit the app
- **Long-press DELETE: open the built-in diagnostic screen**

### Live View

- FN: temporarily toggle automatic eye magnification
- ENTER: resume automatic eye tracking, or enter manual magnifier mode
- Direction keys: manually move the magnification window
- Half-press shutter: deliberately ignored; EyeFocus does not autofocus
- Full shutter: return to the full frame and request a normal camera capture
- DELETE: return to the menu

The diagnostic screen opens the native camera preview, reports supported face-detection modes and native magnification levels, logs face/eye coordinates, and lets ENTER test the camera's native magnifier. Logs are written to `/SonyEyeFocus/diagnostics.txt` on the memory card when external storage is available.

## Important prototype status

The Sony APIs are present in OpenMemories Framework stubs, but their behavior must be confirmed on the physical ILCE-7. In particular:

- Whether ILCE-7 firmware 3.20 reports face/eye coordinates through `FaceInfo`.
- Whether the reported eye points use the expected camera coordinate space.
- Which preview-magnification levels the ILCE-7 actually supports.
- Whether preview magnification and face detection can run together without affecting shutter operation.

The diagnostic screen is part of the application. No separate diagnostic APK is required.
