# Live View UI and face-bounded eye-marker update

Build identity:
- Version name: `0.9.47-native-faceinfo-axes`
- Version code: `58`
- Base: `recovery/known-good-tracking` (the runtime source from the previously tested 0.9.41 recovery build)

## UI change

The translucent multi-line status HUD has been removed from the live image. The Live View root now has two vertical regions:
1. A preview region containing the SurfaceView and eye-marker overlay.
2. A dedicated, opaque black 27 dp exposure strip underneath the preview.

The strip is half-height (27 dp). Each of the four equal fields places its short label (`SHUTTER`, `APERTURE`, `EV`, `ISO`) inline with its value, rather than stacking the label above the value. It does not paint text over the scene. The eye overlay uses the same dimensions as the preview region, not the exposure strip.

## Exposure data and update strategy

- Initial read: once when preview starts.
- Shutter speed: Sony `ShutterSpeedChangeListener`.
- Aperture: Sony `ApertureChangeListener`.
- Auto ISO: Sony `AutoISOSensitivityListener`.
- Manual ISO and exposure compensation: Sony `SettingChangedListener`, where available.
- A full refresh also occurs after the camera menu closes and after preview resumes from capture.
- There is no timer polling the camera parameters, and FaceInfo callbacks no longer rebuild a large status TextView. `updateStatus()` retains the last operational message for diagnostics but does not draw it over the preview.

Unsupported listener callbacks are caught independently; one unavailable callback should not prevent the remaining exposure fields or the live view from working. Fields remain as `--` until the camera supplies a valid value. ISO is shown as `AUTO` when the camera reports a non-numeric/automatic value.

## Face-bounded eye markers

The selected Sony `FaceInfo.rect` is normalized into the same -1000..1000 coordinate space used by the eye landmarks and is passed to the overlay as the current moving face boundary.

- Raw eye landmarks are constrained to the selected face rectangle before entering the One Euro filters.
- The filter's retained position and pending-jump state are constrained again on each update, so face-box movement or resizing cannot leave stale eye state outside the current rectangle.
- Filtered eye positions are constrained before they are used by the eye overlay, sharpness sampling, and selected-eye target.
- The overlay clamps the entire bracket footprint—not only its centre—inside the mapped face rectangle. It accounts for stroke width and the centre dot, and shrinks the bracket when the detected face is too small for its normal 21 dp size.
- When no valid face rectangle is available, the eye brackets are suppressed rather than displayed outside an unknown boundary. Native magnification fallback behaviour remains independent.

The One Euro filter coefficients, sensitivity choices, face-selection rules, and Sony face-detection pipeline are unchanged. This is a geometric containment change, not a claim that the firmware's eye landmark detector itself has become more accurate.

## Face-relative smoothing and FaceInfo coordinate alignment

The physical ILCE-7 test of 0.9.46 showed the eye brackets outside the native face-detection frame and arranged vertically. Version 0.9.46 introduced a 90°/270° transform derived from Android `Camera.CameraInfo`. That transform did not match the Sony `CameraEx` preview path on the camera, so it has been removed.

- Passes the Sony `FaceInfo.rect`, `leftEye`, and `rightEye` coordinates through without an additional rotation or mirror. The overlay uses the same axes for the face rectangle and both eye landmarks, preserving their relative geometry.
- Does not infer the preview orientation from Android `CameraInfo`. The app does not set `Camera.setDisplayOrientation()`, and the legacy camera metadata alone does not establish the transform used by Sony's vendor-managed preview.
- Preserves valid face-rectangle edges beyond the nominal -1000..1000 range; eye-landmark values outside that range are still rejected as unsupported metadata.
- Converts each eye landmark to normalized coordinates relative to the current face rectangle, applies the existing One Euro filter in that face-relative space, and maps the result back through the current rectangle.
- Keeps the full rendered bracket footprint—including stroke and centre dot—inside the mapped `FaceInfo.rect`.

This removes the unverified axis swap. Physical validation is still required to confirm that the raw Sony metadata axes now align with the native A7 face frame across subject movement and distance changes.

## Physical A7 validation

On the original ILCE-7 with firmware 3.20, verify:
1. The preview and eye brackets remain visible and aligned above the exposure strip.
2. During subject movement, changes in distance, blinks and partial turns, verify that both complete eye brackets remain inside the selected face rectangle; verify that brackets shrink rather than cross its border when the face gets small.
3. The 27 dp bottom strip is completely outside the preview image; all four labels and values fit on one line without covering the subject.
4. Shutter speed and aperture update when scene brightness or exposure mode changes.
5. ISO updates in AUTO ISO and manual ISO modes.
6. EV compensation updates after changing it with the camera controls or menu.
7. Opening the native camera MENU hides the EyeFocus overlay and exposure strip; closing it restores both and refreshes the readouts.
8. Still capture, continuous shooting, playback return, and live-view resume continue to work.
9. In Live View, one short DELETE press returns to the application settings. A second short press within one second (whether received before or after the settings screen resumes) opens the exit confirmation. Selecting YES closes the app task, while NO leaves the app open.

The preview region is now shorter only by the compact 27 dp bottom strip. Confirm the camera's displayed framing and marker alignment physically; CI compilation cannot validate the camera's surface scaling or Sony listener delivery.

## Scope

This branch is based on the known-good recovery source. It does not include the experimental pan-recovery filter from PR #11 and does not change the eye filter, face-selection, magnification, camera face-detection, or shutter algorithms.

A short DELETE press in Live View returns to the application settings. The process-wide double-press timestamp is retained across the Live View-to-settings activity transition, so a second press within one second still opens the exit confirmation. Confirmed exit closes the task on Android API 16+ and retains a parent-activity fallback for older runtimes.

The slower perceived tracking response reported with the recovery build is not claimed to be fixed by this UI change. Removing per-update status-text layout work may reduce unnecessary UI work, but tracking latency needs separate measurement.
