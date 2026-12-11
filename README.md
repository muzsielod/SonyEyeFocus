# Sony EyeFocus

Native PlayMemories Camera App prototype for the original Sony α7 (ILCE-7).

The application is intended to assist **manual focus** by reading Sony's native face/eye metadata and positioning the camera's built-in preview magnifier on the selected eye.

## Target
- Camera: Sony α7 ILCE-7 (original generation)
- Firmware: 3.20
- Runtime: Sony PlayMemories / Scalar Android environment
- Install: PMCA-RE

## Development
The initial prototype is developed on the `prototype/native-eye-assist` branch. It includes:
- Native camera live view.
- Sony `CameraEx` face-detection listener and `FaceInfo.leftEye/rightEye` tracking.
- Sony preview magnification API.
- Configurable automatic/manual eye selection, magnification and tracking sensitivity.
- In-app diagnostics opened by **long-pressing Delete while on the main menu**.

The camera's runtime support for these calls must still be verified on a physical ILCE-7. The app records the actual APIs, supported magnification levels, face callbacks and eye coordinate values in its diagnostic log.

## Build
The Android project targets the old Sony camera runtime (minimum/target SDK 10, Java 6 source compatibility) and uses the OpenMemories Framework and Sony API stubs.

See [BUILDING.md](BUILDING.md) for the developer build and installation workflow.
