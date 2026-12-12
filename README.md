# Sony EyeFocus

Native PlayMemories Camera App prototype for the original Sony α7 (ILCE-7), using Sony's built-in human face-detection metadata.

The application is a **manual-focus aid with two eye-magnification modes**. By default, it automatically magnifies and tracks the selected detected eye. An optional half-press-only mode keeps the preview full-frame until the shutter is held halfway, then magnifies and tracks the selected eye. It also displays left/right eye markers and local sharpness measurements.

## Target
- Camera: Sony α7 ILCE-7 (original generation)
- Firmware: 3.20
- Runtime: Sony PlayMemories / Scalar Android environment
- Install: PMCA-RE

## Development
The current release includes:
- Native camera live view using Sony `CameraEx`.
- Compact three-line live-view status HUD with a bottom inset to keep all preview text visible.
- Sony human face-detection metadata and `FaceInfo.leftEye/rightEye` markers (no software pet detection).
- Automatic native eye magnification and tracking by default; optional half-press-only mode magnifies the eye only while S1 is held and returns to full-frame on release.
- Configurable native magnification level (2x, 4x, 5.9x, or the camera's maximum supported level).
- Configurable camera-native minimum shutter-speed limit (AUTO, 1/30, 1/60, 1/125, 1/250, 1/500, or 1/1000), using the legacy CameraEx API supported by the original α7.
- In-app viewing of the latest photo using the camera's preview image, opened with the physical PLAY button.
- Return from photo review to Live View with a half-press of the shutter.
- Configurable eye selection and tracking sensitivity.
- In-app diagnostics opened by **long-pressing Delete while on the main menu**.

The minimum-shutter limit uses Sony `CameraEx.ParametersModifier.isSupportedAutoShutterSpeedLowLimit()`, `getAutoShutterSpeedLowLimit()`, and `setAutoShutterSpeedLowLimit(int)`. It is applied through the same `createEmptyParameters()` update path used by the standalone MinShutter app supplied with this project. The setting is stored by the camera rather than by the EyeFocus session: it remains active after EyeFocus closes and is cleared by selecting AUTO. Like the standalone app, the setting may be reset when the camera sleeps or powers off.

The app targets the original ILCE-7 and records camera preview, face callbacks, eye coordinates, sharpness measurements, native magnification callbacks, and exposure-setting support in its diagnostic log.

## Build
The Android project targets the old Sony camera runtime (minimum/target SDK 10, Java 6 source compatibility) and uses the OpenMemories Framework and Sony API stubs.

See [BUILDING.md](BUILDING.md) for the developer build and installation workflow.


## Disclaimer

**Development status and compatibility.** Sony EyeFocus is an experimental PlayMemories camera-app prototype. It relies on camera-specific face and eye metadata, coordinate mapping, and preview-magnification APIs. These interfaces and their behaviour may vary across camera models, firmware versions, and runtime builds. The project targets the original Sony α7 (ILCE-7) with firmware 3.20; compatibility with other cameras or configurations is not guaranteed, and runtime behaviour must be verified on the actual camera.

**Manual-focus assistance.** This application is intended to assist manual focusing only. It does not control lens autofocus and cannot guarantee that the selected eye, subject, or image is in focus. Confirm focus using the camera's native display and review captured photographs before relying on the result, especially for important images.

**Camera and device safety.** Experimental camera software may behave unexpectedly, freeze, or affect normal camera operation, and may consume additional battery power. Keep important photographs backed up, maintain adequate battery charge during testing, and stop using the app if the camera behaves abnormally. Install and run it only with an understanding of these risks.

**No warranty or liability.** This software is provided “AS IS”, without warranties or guarantees of any kind. To the fullest extent permitted by applicable law, the author and contributors disclaim responsibility and liability for loss or damage arising from installation, use, inaccurate focus assistance, failure, or inability to operate, including damage to cameras, lenses, batteries, storage media, photographs, data, or other equipment. Nothing in this notice excludes liability that cannot lawfully be excluded.

**Reuse and licensing.** Original project-authored source code and materials are licensed under **GNU GPL-2.0-or-later**; see `LICENSE`. The OpenMemories Framework, Sony API stubs, and any other third-party components remain subject to their own licenses and notices. This project is independent and is not affiliated with or endorsed by Sony.

## License

Original project-authored source code and materials are licensed under **GNU GPL-2.0-or-later**; see `LICENSE`. The OpenMemories Framework, Sony API stubs, and other third-party components remain subject to their own licenses and notices.


## Magnification modes and capture safety

- The **MAGNIFICATION MODE** setting defaults to **AUTO**. In AUTO, a detected eye is magnified and tracked automatically, as in the earlier EyeFocus behaviour. Select **HALF-PRESS ONLY** to keep the preview full-frame until the shutter is half-pressed; magnification then follows the selected eye and returns to full-frame on release.
- The full shutter request first stops native preview magnification and waits for Sony's magnification-disabled callback before starting `CameraEx.burstableTakePicture`. A 900 ms fallback handles firmware builds that do not send the callback. This is separate from autofocus; EyeFocus remains a manual focus aid.
- The minimum-shutter option uses the legacy camera-wide shutter-low-limit API. The actual exposure response still requires validation on the target α7.


## Minimum shutter limit

EyeFocus uses the legacy CameraEx auto-shutter-low-limit API used by the supplied MinShutter app. This is distinct from the newer ISO Auto Min. SS V12 API, which is not present in the original α7 runtime. The app verifies the current value by reading it back from CameraEx. The camera stores the value outside the EyeFocus session; it is not restored when Live View closes. Select AUTO to clear the limit. The setting may be reset when the camera sleeps or powers off.

Native values follow the MinShutter app's shutter-duration encoding: AUTO=0, 1/1000=1000, 1/500=2000, 1/250=4000, 1/125=8000, 1/60=16000, and 1/30=32000.
