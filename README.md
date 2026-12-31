# Sony EyeFocus

Sony EyeFocus is a native PlayMemories camera-app prototype for the original Sony α7 (ILCE-7). It uses the camera's built-in Sony CameraEx human face-detection metadata to locate eyes and provides native preview magnification plus local sharpness feedback as a **manual-focus aid**.

The target camera is the original ILCE-7 running firmware 3.20 in the Sony PlayMemories / Scalar Android runtime. The app is designed around the APIs exposed by that camera generation.

## Target and release

- **Camera:** Sony α7 ILCE-7 (first generation)
- **Target firmware:** 3.20
- **Runtime:** Sony PlayMemories / Scalar Android environment
- **Installation:** PMCA-RE
- **Current app version:** 0.9.57 (version code 68)

Compatibility with other camera models or firmware versions is not guaranteed.

## Features

### Live View and eye tracking

- Opens the camera's native live view through Sony `CameraEx`.
- Uses Sony's built-in **human face and eye metadata** (`FaceInfo`) to locate the subject's left and right eyes.
- Tracks the best detected face and updates the eye positions as the subject moves.
- Uses a shared 15% padded `FaceInfo.rect` envelope for both eye-point validation and overlay clipping. The bracket centre remains anchored to the filtered Sony eye landmark; drawing is clipped at the same padded boundary rather than shifted to the nearest point inside it. Brackets shrink near that boundary, with a 9 dp minimum, instead of being translated away from the eye.
- Keeps each Sony `FaceInfo` face rectangle and eye landmarks in their supplied coordinate axes when drawing. It does not infer a 90°/270° rotation from Android `CameraInfo`, which does not establish the orientation used by the vendor-managed `CameraEx` preview. Face rectangles retain valid edges outside the nominal -1000..1000 frame range. The eye filter smooths positions relative to the raw moving face rectangle, then maps them back using that same rectangle. Stable filtered coordinates drive eye selection, sharpness sampling and magnification; cadence-adaptive prediction affects only the visible bracket position, scaling to 60% of the observed FaceInfo processing interval with a 72 ms maximum. A separate 4 Hz velocity estimate and 150-unit cap are used only for drawing; the 1 Hz One Euro derivative and stable position filter are unchanged. It holds the last valid relative point for up to 300 ms during brief landmark dropouts before resetting. Prediction is suppressed rather than extrapolated beyond the 15% padded face envelope. Marker sizing is quantised in 2 dp increments; the raw 15% padded face rectangle remains the exact gate and drawing clip. Geometrically discontinuous subject changes reset the eye filters even when Sony reports an unknown face ID (IoU threshold 0.25 for known-ID changes, 0.15 when either ID is unknown); stable selection is paired to its presentation prediction using an explicit side flag.
- Provides three eye-selection modes:
  - **AUTO:** selects the detected eye nearer the centre of the frame, falling back to the other eye if one is unavailable.
  - **SUBJECT LEFT**
  - **SUBJECT RIGHT**
- Provides **LOW**, **MEDIUM**, and **HIGH** tracking-sensitivity settings. These adjust how quickly the magnifier follows eye-position changes.
- Provides an optional **SUBJECT LOCK** setting. When enabled, the first selected FaceInfo subject is retained by its Sony face ID; EyeFocus will not jump to another detected person until the locked face returns or the configured eye-loss hold interval expires. It is ON by default.
- Provides an **eye-loss hold time** of 3, 4, or 5 seconds. **UNLIMITED (UNTIL SHUTTER)** keeps the last magnified position until the shutter is pressed.

### Native eye magnification

- When Android delivers the physical S1 half-press key events, those press/release events are authoritative. ScalarInput key-status polling is used only as a fallback when no Android S1 event stream is available, avoiding stale or temporarily invalid poll states overriding a real half-press.
- If Sony's asynchronous magnification callback times out, the app retains an "may be active" state instead of assuming the camera rejected the request. Releasing S1 or losing the tracked eye still sends an explicit native magnification stop, so a missed callback cannot leave the preview stuck zoomed.
- The native callback watchdog is mode-specific: **300 ms in HALF-PRESS ONLY** and **1,000 ms in AUTO**. After a timeout, EyeFocus makes at most one automatic reassertion 120 ms later, provided S1 is still held (in HALF-PRESS ONLY) and a fresh eye or face-centre target is available. The timeout clears the stale pending flag but does not stop the camera, because Sony may have applied the request without reporting it.
- Eye markers clear after 600 ms without fresh eye coordinates, independently of the configurable 3–5 second magnification/subject hold. Missing eye points also reset the eye-position filters so a reacquired subject does not inherit stale coordinates.
- When Sony supplies a face rectangle but temporarily omits both eye landmarks, native magnification can use the fresh face-rectangle centre as a temporary zoom target. This does not draw an eye marker; real eye coordinates take over as soon as they return.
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
- Uses the left- and right-eye sharpness estimates to colour-code the eye markers; detailed scores remain available in opt-in diagnostics.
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
- Native magnification requests have a bounded, mode-specific callback watchdog: 300 ms in HALF-PRESS ONLY and 1,000 ms in AUTO. If Sony fails to deliver a state-change callback, EyeFocus clears the stale pending flag and can make one bounded reassertion without waiting for another eye-landmark callback.
- Records the requested and read-back minimum-shutter value, ISO, and shutter-speed information around capture for diagnostics.

### Latest-photo preview

- The physical **PLAY** button opens EyeFocus's photo-preview screen.
- The viewer retrieves the newest image through the OpenMemories `MediaManager` and displays the camera-provided screen-nail / preview image.
- A new PLAY press, half-press of the shutter, ENTER, DELETE, full shutter, or BACK returns to the shooting screen as applicable.
- The main menu also includes **VIEW LAST PHOTO**.

The in-app viewer displays the camera-provided preview, not a full-resolution editor or replacement for the camera's normal playback application.

### Live View exposure strip

The live image and eye overlay occupy the preview region. A separate opaque black strip below the image displays four camera-style exposure readouts:

- **SHUTTER** — current shutter speed.
- **APERTURE** — current f-number.
- **EV** — exposure compensation in EV.
- **ISO** — current ISO value, or AUTO when the camera reports automatic ISO.

The translucent multi-line status panel has been removed from the image area, so it no longer hides part of the scene or suggests a smaller framing window. The exposure values are read once when live view starts and refreshed from Sony aperture, shutter-speed, ISO and setting-change callbacks. They are also refreshed when the camera menu closes; the app does not poll camera parameters on every FaceInfo update.

The separate strip reserves only a 27 dp row below the preview (half the previous height). Each field places its small label inline with its value, allowing all four readouts to fit in one compact line. Confirm the final framing on the physical camera.

Pressing the camera's **MENU** key opens the camera menu. EyeFocus hides its eye overlay and exposure strip while the native menu is open, then restores them when the menu is closed.

### Opt-in diagnostic logging

- Diagnostic logging is **OFF by default**. Launching EyeFocus does not create a log file or start the diagnostic writer.
- To collect diagnostics, hold **DELETE for about 850 ms** in the main menu or Live View and confirm **START logging**. Hold DELETE again and confirm **STOP logging** to flush and sync the file before the writer shuts down.
- Log files use sequential names such as **`log001.txt`**, **`log002.txt`**, and are stored under **`/mnt/sdcard/SonyEye/`** when shared storage is writable. A file is created only after logging is explicitly started; existing logs are never overwritten.
- While enabled, logging records application lifecycle, camera, face/eye tracking, preview, sharpness, magnification, exposure, shutter, performance, warnings, exceptions and crash diagnostics.
- `TRACK_SAMPLE` entries record each processed face sample with callback/delivery timing, raw and gated Sony eye landmarks, face-relative eye offsets, face-rectangle centre/size velocity, stable points, display points and prediction displacement. These records are intended for short lag-analysis sessions; the existing delivery-to-draw metric starts at the FaceInfo callback and cannot measure detection/HAL delay before that callback.
- If shared storage cannot be written, the logger uses a private app-storage fallback. The dialog reports the actual log path; private fallback files are not directly visible over USB.
- Files larger than about 1 MB rotate to a matching per-log `.previous.txt` segment, retaining the current file and one previous segment.

## Main-menu settings

The menu provides:

| Setting | Available values / behaviour |
|---|---|
| MAGNIFICATION MODE | AUTO / HALF-PRESS ONLY |
| MAGNIFICATION LEVEL | 2.0x / 4.0x / 5.9x / MAX |
| AUTO ISO MIN SHUTTER | AUTO / 1/30 / 1/60 / 1/125 / 1/250 / 1/500 / 1/1000 |
| EYE SELECTION | AUTO / SUBJECT LEFT / SUBJECT RIGHT |
| TRACKING SENSITIVITY | LOW / MEDIUM / HIGH |
| EYE-LOSS HOLD TIME | 3s / 4s / 5s / UNLIMITED (UNTIL SHUTTER) |
| SUBJECT LOCK | OFF / ON (retain the first detected subject by FaceInfo ID) |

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

- **S1 half-press:** in HALF-PRESS ONLY mode, the first magnification request starts after a 120 ms delay; releasing S1 before then cancels it. While held, EyeFocus tracks the selected eye. Release S1 to return to full frame.
- **S2 full press:** take a photograph.
- **Hold S2:** continue requesting frames.
- **PLAY:** open the latest-photo preview.
- **DELETE:** return to the application settings. A second press within one second opens the exit confirmation (including across the Live View-to-menu transition).
- **MENU:** show or hide the camera's native menu.

## Build

The Android project targets the legacy Sony camera runtime (minimum/target SDK 10 and Java 6 source compatibility) and uses the OpenMemories Framework plus Sony API stubs.

See [BUILDING.md](BUILDING.md) for the developer build and installation workflow.

## Limitations

- EyeFocus is a **manual-focus assistance tool**. It does not drive lens autofocus, guarantee that the detected eye is the intended subject, or guarantee that the final photograph is in focus.
- Face and eye tracking depend on the human face/eye metadata supplied by the camera; Sony may not report eye landmarks for every subject, pose, or lighting condition.
- Sharpness feedback is calculated from preview frames and is an estimate, not a calibrated focus measurement.
- Native magnification, face-detection metadata, and the minimum-shutter API are camera-specific. The project targets the original ILCE-7 with firmware 3.20; behaviour on other Sony bodies is unverified.
- Experimental camera software may behave unexpectedly or affect normal camera operation. Back up important photographs and stop using the app if the camera behaves abnormally.

## Disclaimer

**Development status and compatibility.** Sony EyeFocus is an experimental PlayMemories camera-app prototype. It relies on camera-specific face and eye metadata, coordinate mapping, and preview-magnification APIs. These interfaces and their behaviour may vary across camera models, firmware versions, and runtime builds. The project targets the original Sony α7 (ILCE-7) with firmware 3.20; compatibility with other cameras or configurations is not guaranteed, and runtime behaviour must be verified on the actual camera.

**Manual-focus assistance.** This application is intended to assist manual focusing only. It does not control lens autofocus and cannot guarantee that the selected eye, subject, or image is in focus. Confirm focus using the camera's native display and review captured photographs before relying on the result, especially for important images.

**Camera and device safety.** Experimental camera software may behave unexpectedly, freeze, or affect normal camera operation, and may consume additional battery power. Keep important photographs backed up, maintain adequate battery charge during testing, and stop using the app if the camera behaves abnormally. Install and run it only with an understanding of these risks.

**No warranty or liability.** This software is provided “AS IS”, without warranties or guarantees of any kind. To the fullest extent permitted by applicable law, the author and contributors disclaim responsibility and liability for loss or damage arising from installation, use, inaccurate focus assistance, failure, or inability to operate, including damage to cameras, lenses, batteries, storage media, photographs, data, or other equipment. Nothing in this notice excludes liability that cannot lawfully be excluded.

**Reuse and licensing.** Original project-authored source code and materials are licensed under **GNU GPL-2.0-or-later**; see `LICENSE`. The OpenMemories Framework, Sony API stubs, and any other third-party components remain subject to their own licenses and notices. This project is independent and is not affiliated with or endorsed by Sony.

## Tracking and latency notes

The tracking implementation, performance measurements, deferred work and physical-camera validation status are documented in [TRACKING_UPGRADE.md](TRACKING_UPGRADE.md). These notes distinguish implemented behaviour from camera-dependent items that still require testing.

## 0.9.54–0.9.55 half-press magnification timing

In **HALF-PRESS ONLY** mode, the first native magnification request is deferred by 120 ms after S1 is detected. During that interval, eye- and face-tracking updates cannot bypass the delay; releasing S1 early cancels the pending request. At the end of the delay, the latest available eye or face-centre target is used, or EyeFocus waits for the next FaceInfo update if no target is available. Physical-camera feedback on 0.9.54 reported a substantially faster response with this delay.

Version 0.9.55 adds a **300 ms callback watchdog in HALF-PRESS ONLY** while keeping the **1,000 ms watchdog in AUTO**. A timed-out request may be reasserted once after 120 ms if its trigger is still active and a fresh target exists. This does not assume the original native request failed: Sony may have applied the zoom while omitting its callback. In physical testing on the original ILCE-7 with firmware 3.20 on 2026-12-31, the user reported that zoom now responds almost instantly and no longer fails. Treat this timing configuration as the validated baseline; do not adjust it without a reproducible regression or new diagnostic evidence. The test confirms the visible zoom behaviour, not that every native callback is always delivered.

Opt-in diagnostics include `S1_MAGNIFICATION_DEFERRED`, `S1_MAGNIFICATION_START`, `S1_MAGNIFICATION_CANCELLED`, and request/callback/timeout records. The 0.9.54 reference session logged 34 S1 holds that reached the start timer: 20 initial requests received callbacks, four initial requests timed out and recovered on the single retry, and ten were released before a callback or watchdog timeout was recorded. The next test should compare those outcomes with 0.9.55.

## License

Original project-authored source code and materials are licensed under **GNU GPL-2.0-or-later**; see `LICENSE`. The OpenMemories Framework, Sony API stubs, and other third-party components remain subject to their own licenses and notices.

## 0.9.57 defaults

New installs start with **HALF-PRESS ONLY** and **SUBJECT LOCK ON**. Both settings remain adjustable and saved choices take precedence. The APK filename is `SonyEyeFocus-0.9.57.apk`.

## 0.9.56 tracking trial

Rejected jumps no longer feed the next velocity estimate. Missing eye points can be held for 300 ms from the last accepted sample when face updates continue. AUTO requires two consecutive fresh comparisons to switch eyes. Half-press zoom timing remains as tested in 0.9.55.

Run `python3 tests/tracking_replay.py` with JDK 11+ to check these cases. On the camera, check steady faces, blinks, turns and half-press zoom before merging.
