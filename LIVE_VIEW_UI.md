# Live View UI and face-bounded eye-marker update

Build identity:
- Version name: `0.9.48-eye-marker-stickiness`
- Version code: `59`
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

## Face-relative eye tracking and stickiness

The selected Sony `FaceInfo.rect` is used as the overlay's drawing clip. Sony eye landmarks remain in the supplied native coordinate axes; no Android `CameraInfo` rotation or mirror is inferred for the vendor-managed `CameraEx` preview.

- Raw eye landmarks are normalized and passed through a 15% padded face-rectangle validity gate. Points clearly outside the selected face are rejected, but valid landmarks just outside a tight or jittering rectangle are not snapped to its edge.
- Each eye is converted to a normalized position relative to the current face rectangle, smoothed with the existing One Euro filter, and mapped back through the current rectangle. The existing sensitivity coefficients and spike-confirmation threshold are unchanged.
- The marker centre stays on the filtered eye coordinate. The overlay clips drawing to the selected `FaceInfo.rect` rather than translating the centre to an inset boundary. No bracket pixels are drawn outside the face rectangle; a bracket can be partially clipped when the eye is close to an edge.
- Marker size is still reduced for very small faces so useful portions of the bracket remain visible.
- Each eye's last valid face-relative position is held for up to 300 ms during a temporary landmark dropout. The held point is not extrapolated while missing; the filter resets if the gap continues.
- Face rectangles preserve valid edges beyond the nominal -1000..1000 range. Unsupported/out-of-range eye-landmark metadata is rejected. Missing valid face bounds still suppress the overlay.

These changes target edge-pinning and brief marker disappearance/re-snap. They do not claim to improve Sony's underlying eye-landmark detector; physical A7 testing is required to assess the actual callback behaviour.

## Physical A7 validation

On the original ILCE-7 with firmware 3.20, verify:
1. The preview and eye brackets remain visible and aligned above the exposure strip.
2. During subject movement, changes in distance, blinks and partial turns, verify that bracket centres stay on the eyes while all visible bracket pixels remain clipped to the selected face rectangle. Brief eye-landmark dropouts should hold the last position for up to 300 ms before the marker disappears.
3. The 27 dp bottom strip is completely outside the preview image; all four labels and values fit on one line without covering the subject.
4. Shutter speed and aperture update when scene brightness or exposure mode changes.
5. ISO updates in AUTO ISO and manual ISO modes.
6. EV compensation updates after changing it with the camera controls or menu.
7. Opening the native camera MENU hides the EyeFocus overlay and exposure strip; closing it restores both and refreshes the readouts.
8. Still capture, continuous shooting, playback return, and live-view resume continue to work.
9. In Live View, one short DELETE press returns to the application settings. A second short press within one second (whether received before or after the settings screen resumes) opens the exit confirmation. Selecting YES closes the app task, while NO leaves the app open.

The preview region is now shorter only by the compact 27 dp bottom strip. Confirm the camera's displayed framing and marker alignment physically; CI compilation cannot validate the camera's surface scaling, Sony listener delivery, or the real-world stickiness improvement.

## Scope

This branch is based on the known-good recovery source. It does not include the experimental pan-recovery filter from PR #11. The eye filter gains only a 300 ms missing-landmark grace period; sensitivity and spike-confirmation settings, face-selection, magnification, camera face-detection, and shutter algorithms remain unchanged.

A short DELETE press in Live View returns to the application settings. The process-wide double-press timestamp is retained across the Live View-to-settings activity transition, so a second press within one second still opens the exit confirmation. Confirmed exit closes the task on Android API 16+ and retains a parent-activity fallback for older runtimes.

The slower perceived tracking response reported with the recovery build is not claimed to be fixed by this UI change. Removing per-update status-text layout work may reduce unnecessary UI work, but tracking latency needs separate measurement.
