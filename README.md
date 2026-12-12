# Sony EyeFocus

Native PlayMemories Camera App prototype for the original Sony α7 (ILCE-7), using Sony's built-in human face-detection metadata.

The application is intended to assist **manual focus** by reading Sony's native face/eye metadata and positioning the camera's built-in preview magnifier on the selected eye.

## Target
- Camera: Sony α7 ILCE-7 (original generation)
- Firmware: 3.20
- Runtime: Sony PlayMemories / Scalar Android environment
- Install: PMCA-RE

## Development
The initial prototype is developed on the `prototype/native-eye-assist` branch. It includes:
- Native camera live view.
- Sony `CameraEx` human face-detection listener and `FaceInfo.leftEye/rightEye` tracking (no software pet/automatic detection mode).
- Sony preview magnification API.
- Equal-sized, score-free eye markers that disappear while zoomed.
- Native MENU passthrough and photo viewing through Android's standard image-view intent, with an Avindex screen-nail fallback.
- Configurable automatic/manual eye selection, magnification and tracking sensitivity.
- In-app diagnostics opened by **long-pressing Delete while on the main menu**.

The camera's runtime support for these calls must still be verified on a physical ILCE-7. The app records the actual APIs, supported magnification levels, face callbacks and eye coordinate values in its diagnostic log.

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
