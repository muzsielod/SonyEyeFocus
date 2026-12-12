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
- Sony human face-detection metadata and `FaceInfo.leftEye/rightEye` markers (no software pet detection).
- Automatic native eye magnification and tracking by default; optional half-press-only mode magnifies the eye only while S1 is held and returns to full-frame on release.
- Configurable native magnification level (2x, 4x, 5.9x, or the camera's maximum supported level).
- Configurable Sony ISO Auto minimum-shutter-speed threshold (AUTO, 1/30, 1/60, 1/125, 1/250, 1/500, or 1/1000), applied only when the camera exposes that native setting.
- In-app viewing of the latest photo using the camera's preview image, opened with the physical PLAY button.
- Return from photo review to Live View with a half-press of the shutter.
- Configurable eye selection and tracking sensitivity.
- In-app diagnostics opened by **long-pressing Delete while on the main menu**.

The minimum-shutter threshold is applied through Sony `CameraEx.ParametersModifier` using the camera-reported supported modes and values. The previous camera setting is restored when Live View closes. This is a camera-native Auto ISO threshold; it does not override a manually selected ISO, and aperture behaviour remains controlled by the camera's exposure mode (for example, aperture stays user-selected in A mode).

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
- The Auto ISO minimum-shutter option remains available, but its camera-side effect has not yet been validated in this capture-recovery build.


## Auto ISO minimum shutter

The numeric minimum-shutter value is applied with Sony's isolated `createEmptyParameters()` update path, after other camera initialization writes. It is an Auto ISO exposure threshold, not a hard shutter lock: it must be used with ISO set to AUTO and in a compatible exposure mode (Sony documents P and A modes for this function on supported Alpha models). When the Auto ISO maximum is reached and exposure is still insufficient, the camera may select a slower shutter speed. EyeFocus logs the selected threshold, applied/read-back mode and value, ISO, and shutter speed at capture time for diagnosis.
