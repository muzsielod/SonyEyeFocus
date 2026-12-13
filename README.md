# Sony EyeFocus

Sony EyeFocus is a native PlayMemories camera-app prototype for the original Sony α7 (ILCE-7). It uses the camera's built-in Sony CameraEx human face-detection metadata to locate eyes and provides native preview magnification plus local sharpness feedback as a **manual-focus aid**.

The target camera is the original ILCE-7 running firmware 3.20 in the Sony PlayMemories / Scalar Android runtime. The app is designed around the APIs exposed by that camera generation.

## Target and release

- **Camera:** Sony α7 ILCE-7 (first generation)
- **Target firmware:** 3.20
- **Runtime:** Sony PlayMemories / Scalar Android environment
- **Installation:** PMCA-RE
- **Current app version:** 0.9.39 (version code 50)

Compatibility with other camera models or firmware versions is not guaranteed.

## Features

### Live View and eye tracking

- Opens the camera's native live view through Sony `CameraEx`.
- Uses Sony's built-in **human face and eye metadata** (`FaceInfo`) to locate the subject's left and right eyes.
- Tracks the best detected face and updates the eye positions as the subject moves.
- Provides three eye-selection modes:
  - **AUTO:** selects the detected eye nearer the centre of the frame, falling back to the other eye if one is unavailable.
  - **SUBJECT LEFT**
  - **SUBJECT RIGHT**
- Provides **LOW**, **MEDIUM**, and **HIGH** tracking-sensitivity settings. These adjust how quickly the magnifier follows eye-position changes.
- Provides an optional **SUBJECT LOCK** setting. When enabled, the first selected FaceInfo subject is retained by its Sony face ID; EyeFocus will not jump to another detected person until the locked face returns or the configured eye-loss hold interval expires. It is OFF by default.
- Provides an **eye-loss hold time** of 3, 4, or 5 seconds. **UNLIMITED (UNTIL SHUTTER)** keeps the last magnified position until the shutter is pressed.
- The app currently uses Sony's human face-detection metadata only. Software pet-eye detection is not included.

### Native eye magnification

- When Android delivers the physical S1 half-press key events, those press/release events are authoritative. ScalarInput key-status polling is used only as a fallback when no Android S1 event stream is available, avoiding stale or temporarily invalid poll states overriding a real half-press.
- If Sony's asynchronous magnification callback times out, the app retains an "may be active" state instead of assuming the camera rejected the request. Releasing S1 or losing the tracked eye still sends an explicit native magnification stop, so a missed callback cannot leave the preview stuck zoomed.
- If a magnification request receives no callback within one second, EyeFocus makes at most one automatic reassertion while S1 is still held and a fresh eye or face-centre target is available; it does not depend solely on another eye-landmark callback to trigger that retry.
- Eye markers clear after 600 ms without fresh eye coordinates, independently of the configurable 3–5 second magnification/subject hold. Missing eye points also reset the eye-position filters so a reacquired subject does not inherit stale coordinates.
- When Sony supplies a face rectangle but temporarily omits both eye landmarks, native magnification can use the fresh face-rectangle centre as a temporary zoom target. This does not draw an eye marker; real eye coordinates take over as soon as they return. The fallback target expires 1.4 seconds after the last face detection.
- Diagnostic log entries use local date/time with milliseconds and timezone when the A7 clock is set, followed by readable boot elapsed time (`HH:mm:ss.SSS`). If the camera clock is unset, entries are labelled `CLOCK-UNSET` and retain the readable boot elapsed time instead of showing an incorrect 1970 date. Private-storage fallback logs use the same format.
- The temporary face-centre magnification target remains eligible for up to 2.2 seconds after the last face detection to bridge brief gaps in Sony eye metadata. S1 diagnostics report whether the request used an eye landmark, a face centre, or had no fresh target, including target age.
- ScalarInput polling distinguishes an unavailable key status from a released key; an unavailable status is not interpreted as a release.
- Native magnification levels and ratios are queried once per camera session and cached, keeping repeated face-tracking updates off the camera capability-query path.

The **MAGNIFICATION MODE** setting offers two behaviours:

- **AUTO:** automatically magnifies and tracks the selected detected eye when an eye is available.
- **HALF-PRESS ONLY:** keeps the preview at full frame until the shutter is half-pressed (S1). While S1 is held, the app magnifies and tracks the selected eye. Releasing S1 returns to the full-frame preview.

The magnification level can be selected as **2.0x**, **4.0x**, **5.9x**, or **MAX (body limit)**, depending on the levels reported by the camera.

Magnification is performed by the camera's native preview-magnification API. The eye markers are intentionally hidden while the preview is magnified because the camera's zoomed-preview coordinates do not provide a consistently reliable overlay transform on every orientation.

**Half-press is used as a magnification trigger only. EyeFocus does not command lens autofocus.**

### Per-eye sharpness feedback

- Estimates local sharpness around each detected eye from preview-frame luminance.
- Uses a gradient-energy (Tenengrad-style) measurement over a small region around the eye.
- Uses the Android camera preview callback when supported and a Sony `CameraSequence` JPEG-preview path as a fallback when the Android callback does not deliver frames.
- The Sony preview worker reuses its compressed-frame buffer and a small eye-region pixel buffer to reduce per-frame allocation and JNI pixel-read overhead.
- If Android recreates the preview surface while CameraEx remains open, EyeFocus restarts the preview after the previous asynchronous preview-reader shutdown completes.
- The Sony sharpness-preview fallback is re-armed after each still-capture preview restart, so a body that omits Android preview callbacks can resume eye-sharpness feedback after a photograph.
- Displays separate left- and right-eye sharpness scores in the Live View status area.
- Colour-codes the eye markers: green indicates the current sharpness estimate has reached the app's threshold; amber indicates tracking / not currently classified as sharp; purple marks the secondary eye.

This is a live-preview estimate, not a guarantee of focus on the final photograph. It can be affected by subject detail, motion, lighting, preview compression, and the camera's preview pipeline.

### Camera-native minimum shutter-speed limit

The menu item **AUTO ISO MIN SHUTTER** provides the camera-native minimum-shutter limit used by the standalone MinShutter app supplied during development.

Available settings:

- **AUTO**
- **1/30**
- **1/60**
- **1/125**
- **1/250**
- **1/500**
- **1/1000**

Implementation details:

- Uses the legacy CameraEx `isSupportedAutoShutterSpeedLowLimit()`, `getAutoShutterSpeedLowLimit()`, and `setAutoShutterSpeedLowLimit(int)` API exposed by the original α7 runtime.
- Applies the value through `CameraEx.createEmptyParameters()` and `Camera.setParameters()`, matching the standalone MinShutter app's update method.
- Reads the value back from the camera and records whether the requested value was confirmed.
- The setting is held by the camera rather than restored when the EyeFocus Live View session closes. Select **AUTO** to clear the limit.
- Like the standalone implementation, the camera may reset this value after sleep or a power cycle.

This is **not** the newer ISO Auto Min. SS V12 API, which is not available in the original α7 CameraEx runtime. The actual exposure response remains subject to the camera's own exposure mode, metering, ISO limits, and other camera settings.

### Still capture and continuous shooting

- Uses Sony `CameraEx.startDirectShutter()` when the camera firmware exposes it, allowing the camera's own drive mode to handle physical S2 capture and continuous bursts.
- While S2 is held, EyeFocus pauses face/eye tracking and preview-analysis work without restarting the camera preview between individual exposures.
- After S2 is released and the final shutter callback has settled, EyeFocus restarts face detection and resumes face/eye acquisition.
- Android S2 press/release events are authoritative once delivered; ScalarInput key-status polling is retained only as a fallback when the Android event stream is unavailable. This prevents a stale poll from ending a continuous-shutter burst early or handling the same release twice.
- If native direct-shutter mode is unavailable, the app falls back to the EyeFocus-managed `CameraEx.burstableTakePicture()` capture loop.
- Managed still capture waits asynchronously for the Sony preview reader to release its sequence before requesting the exposure. CameraSequence shutdown is owned by its worker and does not block the camera/UI thread.
- Native magnification requests have a bounded callback watchdog. If Sony fails to deliver a state-change callback, EyeFocus clears the stale pending flag so later valid eye updates can retry rather than getting permanently blocked.
- Records the requested and read-back minimum-shutter value, ISO, and shutter-speed information around capture for diagnostics.

### Latest-photo preview

- The physical **PLAY** button opens EyeFocus's photo-preview screen.
- The viewer retrieves the newest image through the OpenMemories `MediaManager` and displays the camera-provided screen-nail / preview image.
- A new PLAY press, half-press of the shutter, ENTER, DELETE, full shutter, or BACK returns to the shooting screen as applicable.
- The main menu also includes **VIEW LAST PHOTO**.

The in-app viewer displays the camera-provided preview, not a full-resolution editor or replacement for the camera's normal playback application.

### Live View status display

The compact three-line status HUD shows the current state message, left/right sharpness scores, eye-loss hold time, selected minimum-shutter value, preview-source status, and the physical-control hints. Its reduced text size and bottom inset are intended to keep the full footer visible on the camera display.

Pressing the camera's **MENU** key opens the camera menu. EyeFocus hides its overlay and status HUD while the native menu is open, then restores them when the menu is closed.

### Automatic diagnostic logging

- A new diagnostic file is created automatically every time EyeFocus is launched from its main launcher screen. Filenames are strictly sequential: **`log001.txt`**, **`log002.txt`**, **`log003.txt`**, and so on. They contain only letters and digits plus the `.txt` extension; no underscores or hyphens are used.
- The files are stored under **`/mnt/sdcard/SonyEye/`** when shared storage is writable. The app writes and syncs the session header immediately during startup, before returning to the main menu, so the file does not depend on a later confirmation or delayed log-queue flush.
- Each launch gets its own file. The logger checks existing files, including its rotated segment and private-storage fallback, before selecting the next available number. Existing logs are never appended to or overwritten.
- Automatic logging records application lifecycle, camera, face/eye tracking, preview, sharpness, magnification, exposure, shutter, performance, warnings, exceptions and crash diagnostics.
- Hold **DELETE for about 850 ms** in the main menu or Live View to open the logging control. When logging is active, it asks **“Do you want to STOP logging?”**; after a manual stop, it offers **“Do you want to START logging?”**. **YES is focused by default** for the camera's directional controls.
- Stopping writes a session-end marker, flushes pending entries and syncs the active file before disabling the writer and restoring the previous uncaught-exception handler. Confirmed application exit also requests a final flush and stop.
- If shared storage cannot be written, the logger uses a per-launch private app-storage fallback. A startup message reports the actual log path; private fallback files are under the app's internal storage and are not directly visible over USB.
- Files larger than about 1 MB rotate to a matching per-log `.previous.txt` segment, retaining the current file and one previous segment.
## Main-menu settings

The menu provides:

| Setting | Available values / behaviour |
|---|---|
| DETECTION MODE | HUMAN (default) / PET (explicitly selected) |
| MAGNIFICATION MODE | AUTO / HALF-PRESS ONLY |
| MAGNIFICATION LEVEL | 2.0x / 4.0x / 5.9x / MAX |
| AUTO ISO MIN SHUTTER | AUTO / 1/30 / 1/60 / 1/125 / 1/250 / 1/500 / 1/1000 |
| EYE SELECTION | AUTO / SUBJECT LEFT / SUBJECT RIGHT |
| TRACKING SENSITIVITY | LOW / MEDIUM / HIGH |
| EYE-LOSS HOLD TIME | 3s / 4s / 5s / UNLIMITED (UNTIL SHUTTER) |
| SUBJECT LOCK | OFF / ON (Human mode; retains the first FaceInfo subject) |

Application preferences are stored locally by Android SharedPreferences and remain saved between app sessions.

## Camera controls

### Main menu

- **UP / DOWN** or the camera control wheel: move through menu items.
- **LEFT / RIGHT:** change the selected setting.
- **ENTER:** activate the selected item.
- **S1 / S2:** open Live View.
- **PLAY:** open the latest-photo preview.
- **DELETE held for about 850 ms:** confirm START / STOP diagnostic logging (YES is the default selection).
- **DELETE twice within one second:** request app exit and show the confirmation dialog.

### Live View

- **S1 half-press:** magnifies the selected eye only when HALF-PRESS ONLY mode is enabled. Release S1 to return to full frame.
- **S2 full press:** take a photograph.
- **Hold S2:** continue requesting frames.
- **PLAY:** open the latest-photo preview.
- **MENU:** show or hide the camera's native menu.

## Build

The Android project targets the legacy Sony camera runtime (minimum/target SDK 10 and Java 6 source compatibility) and uses the OpenMemories Framework plus Sony API stubs.

See [BUILDING.md](BUILDING.md) for the developer build and installation workflow.

## Limitations

- EyeFocus is a **manual-focus assistance tool**. It does not drive lens autofocus, guarantee that the detected eye is the intended subject, or guarantee that the final photograph is in focus.
- HUMAN detection depends on the camera's built-in FaceInfo human face/eye metadata. PET mode first runs a dog-face Haar cascade on the JPEG preview and requires a face region to be stable for three frames (five frames when switching). The experimental dark-centre/brighter-surround eye refinement runs only inside that face region; it needs four stable frames for initial acquisition and six when replacing an established pair. When no stable pair is available, the app magnifies the detected face centre without drawing fake eye markers. This is a lightweight classifier, not a modern neural detector; small, side-on, occluded, or poorly lit dog faces may still be missed. There is deliberately no automatic switching between Human and Pet modes.
- Sharpness feedback is calculated from preview frames and is an estimate, not a calibrated focus measurement.
- Native magnification, face-detection metadata, and the minimum-shutter API are camera-specific. The project targets the original ILCE-7 with firmware 3.20; behaviour on other Sony bodies is unverified.
- Experimental camera software may behave unexpectedly or affect normal camera operation. Back up important photographs and stop using the app if the camera behaves abnormally.

## Third-party model attribution

PET mode includes `dog-cascade-40x40-rev2.xml`, a dog-face Haar cascade by Daniele Pettine, distributed under the BSD 3-Clause License. The original license and required notice are included at `app/src/main/assets/DOG_FACE_MODEL_LICENSE.txt`. The cascade is evaluated by the project's own Java integral-image implementation; no OpenCV native runtime is bundled.

## Disclaimer

**Development status and compatibility.** Sony EyeFocus is an experimental PlayMemories camera-app prototype. It relies on camera-specific face and eye metadata, coordinate mapping, and preview-magnification APIs. These interfaces and their behaviour may vary across camera models, firmware versions, and runtime builds. The project targets the original Sony α7 (ILCE-7) with firmware 3.20; compatibility with other cameras or configurations is not guaranteed, and runtime behaviour must be verified on the actual camera.

**Manual-focus assistance.** This application is intended to assist manual focusing only. It does not control lens autofocus and cannot guarantee that the selected eye, subject, or image is in focus. Confirm focus using the camera's native display and review captured photographs before relying on the result, especially for important images.

**Camera and device safety.** Experimental camera software may behave unexpectedly, freeze, or affect normal camera operation, and may consume additional battery power. Keep important photographs backed up, maintain adequate battery charge during testing, and stop using the app if the camera behaves abnormally. Install and run it only with an understanding of these risks.

**No warranty or liability.** This software is provided “AS IS”, without warranties or guarantees of any kind. To the fullest extent permitted by applicable law, the author and contributors disclaim responsibility and liability for loss or damage arising from installation, use, inaccurate focus assistance, failure, or inability to operate, including damage to cameras, lenses, batteries, storage media, photographs, data, or other equipment. Nothing in this notice excludes liability that cannot lawfully be excluded.

**Reuse and licensing.** Original project-authored source code and materials are licensed under **GNU GPL-2.0-or-later**; see `LICENSE`. The OpenMemories Framework, Sony API stubs, and any other third-party components remain subject to their own licenses and notices. This project is independent and is not affiliated with or endorsed by Sony.

## License

Original project-authored source code and materials are licensed under **GNU GPL-2.0-or-later**; see `LICENSE`. The OpenMemories Framework, Sony API stubs, and other third-party components remain subject to their own licenses and notices.
