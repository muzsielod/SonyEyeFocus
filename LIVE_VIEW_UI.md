# Live View exposure-strip update

Build identity:
- Version name: `0.9.42-exposure-strip`
- Version code: `53`
- Base: `recovery/known-good-tracking` (the runtime source from the previously tested 0.9.41 recovery build)

## UI change

The translucent multi-line status HUD has been removed from the live image. The Live View root now has two vertical regions:
1. A preview region containing the SurfaceView and eye-marker overlay.
2. A dedicated, opaque black 54 dp exposure strip underneath the preview.

The strip has four equal fields: shutter speed, aperture, exposure compensation (EV), and ISO. It does not paint text over the scene. The eye overlay uses the same dimensions as the preview region, not the exposure strip.

## Exposure data and update strategy

- Initial read: once when preview starts.
- Shutter speed: Sony `ShutterSpeedChangeListener`.
- Aperture: Sony `ApertureChangeListener`.
- Auto ISO: Sony `AutoISOSensitivityListener`.
- Manual ISO and exposure compensation: Sony `SettingChangedListener`, where available.
- A full refresh also occurs after the camera menu closes and after preview resumes from capture.
- There is no timer polling the camera parameters, and FaceInfo callbacks no longer rebuild a large status TextView. `updateStatus()` retains the last operational message for diagnostics but does not draw it over the preview.

Unsupported listener callbacks are caught independently; one unavailable callback should not prevent the remaining exposure fields or the live view from working. Fields remain as `--` until the camera supplies a valid value. ISO is shown as `AUTO` when the camera reports a non-numeric/automatic value.

## Physical A7 validation

On the original ILCE-7 with firmware 3.20, verify:
1. The preview and eye brackets remain visible and aligned above the exposure strip.
2. The bottom strip is completely outside the preview image; it does not cover the subject or make the scene appear narrower.
3. Shutter speed and aperture update when scene brightness or exposure mode changes.
4. ISO updates in AUTO ISO and manual ISO modes.
5. EV compensation updates after changing it with the camera controls or menu.
6. Opening the native camera MENU hides the EyeFocus overlay and exposure strip; closing it restores both and refreshes the readouts.
7. Still capture, continuous shooting, playback return, and live-view resume continue to work.

The preview region is now shorter by the dedicated bottom strip. Confirm the camera's displayed framing and marker alignment physically; CI compilation cannot validate the camera's surface scaling or Sony listener delivery.

## Scope

This branch is based on the known-good recovery source. It does not include the experimental pan-recovery filter from PR #11 and does not change the eye filter, face-selection, magnification, camera face-detection, or shutter algorithms.

The slower perceived tracking response reported with the recovery build is not claimed to be fixed by this UI change. Removing per-update status-text layout work may reduce unnecessary UI work, but tracking latency needs separate measurement.
