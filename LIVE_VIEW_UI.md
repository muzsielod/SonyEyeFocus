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

## Face-bounded eye markers

The selected Sony `FaceInfo.rect` is normalized into the same -1000..1000 coordinate space used by the eye landmarks and is passed to the overlay as the current moving face boundary.

- Raw eye landmarks are constrained to the selected face rectangle before entering the One Euro filters.
- The filter's retained position and pending-jump state are constrained again on each update, so face-box movement or resizing cannot leave stale eye state outside the current rectangle.
- Filtered eye positions are constrained before they are used by the eye overlay, sharpness sampling, and selected-eye target.
- The overlay clamps the entire bracket footprint—not only its centre—inside the mapped face rectangle. It accounts for stroke width and the centre dot, and shrinks the bracket when the detected face is too small for its normal 21 dp size.
- When no valid face rectangle is available, the eye brackets are suppressed rather than displayed outside an unknown boundary. Native magnification fallback behaviour remains independent.

The One Euro filter coefficients, sensitivity choices, face-selection rules, and Sony face-detection pipeline are unchanged. This is a geometric containment change, not a claim that the firmware's eye landmark detector itself has become more accurate.

## Face-relative smoothing and eye-marker stickiness

The 0.9.47 physical test restored the eye boxes to the native face-detection area. Version 0.9.48 makes two targeted stickiness changes without changing the FaceInfo coordinate axes:

- Keeps the marker centre at the filtered Sony eye coordinate. It no longer clamps the centre inward to a face-rectangle inset. Instead, the canvas is clipped to the selected `FaceInfo.rect`, so no bracket pixels are drawn outside that rectangle. Brackets naturally become partially clipped if a real eye lies close to the face-box boundary; their centres are not displaced to the border.
- Removes hard clamping of raw and filtered eye points to the tight face rectangle. A 15% padded validity gate rejects points that are clearly unrelated to the selected face, while preserving valid landmarks just outside a jittering/tight rectangle.
- Continues to convert each eye landmark to normalized coordinates relative to the current face rectangle, apply the existing One Euro filter, and map the result back through the current rectangle.
- Retains the last valid face-relative eye point for up to 300 ms when Sony temporarily omits that landmark. The held point is not extrapolated during the dropout; the filter resets if the gap continues.
- Keeps the 0.9.47 native-axis alignment, existing sensitivity coefficients, spike-confirmation threshold, face-selection rules, magnification logic and Sony detection pipeline unchanged.

This is intended to remove the edge-pinning effect and reduce brief marker disappearance/re-snap during blinks or transient metadata gaps. Physical validation is still required to assess the actual Sony callback cadence and perceived tracking response.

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
