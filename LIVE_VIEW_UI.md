# Live View UI and face-bounded eye-marker update

Build identity:
- Version name: `0.9.55-half-press-callback-recovery`
- Version code: `66`
- Integrated into: `main` on 2026-12-31 (merge commit `065dd049b36ad8098e03d6a7172d6993104828c9`); developed on `ui/exposure-strip` from the known-good tracking recovery lineage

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

## Face-relative smoothing and shared eye-marker envelope

Version 0.9.49 aligns the eye-point validity gate and overlay clipping to the same padded rectangle; version 0.9.51 refines subject reset and prediction timing:

- Builds one shared envelope by expanding the selected `FaceInfo.rect` by 15% of its width and height on every side. `gatePointToFace()` uses that helper to accept/reject each raw eye landmark, and `updateEyeOverlay()` passes the exact same padded rectangle to the overlay for clipping.
- Keeps the marker centre at the filtered Sony eye coordinate. It does not translate the centre toward the face-box edge.
- Shrinks each bracket as its centre approaches the padded envelope boundary, keeping the marker recognisable near the edge. A 9 dp floor is used; any remaining overflow is clipped by the same padded envelope.
- Lowers the point-equivalence threshold from 3 to 2 normalized units so two close eye landmarks are less likely to be treated as identical.
- Suppresses velocity prediction when the predicted face-relative point would leave the +/-1300 range accepted by the 15% gate. It holds the last filtered point instead of allowing a one-frame overshoot.
- Separates stable filtered eye coordinates from presentation-only predicted coordinates. Stable coordinates drive AUTO eye selection, sharpness sampling, and native magnification; prediction is used only to position the visible brackets. Its lead scales to 60% of the observed FaceInfo processing interval, capped at 120 ms (72 ms maximum prediction), and remains disabled below the existing motion-speed threshold. A separate 4 Hz derivative and 150-unit face-relative offset cap apply only to display prediction; the stable One Euro filter retains its original 1 Hz derivative and position coefficients.
- Keeps the raw Sony face rectangle as the sole geometry for point gating, both directions of the face-relative transform, face-centre fallback, and face-ID/IoU association. It is not smoothed in the tracking path.
- Resets the eye filters and sharpness history when a known FaceInfo ID changes and IoU is below 0.25, or when either ID is unavailable and IoU is below 0.15. The stricter unknown-ID threshold reduces resets caused by fast motion when Sony does not provide a stable ID.
- Tracks the selected eye's side explicitly instead of relying on Point object identity when pairing the stable selection with its presentation-only prediction.
- Quantises marker sizing in 2 dp increments, including near-edge fitting, to suppress residual visual breathing while keeping the clip bound tied to the current raw padded face rectangle.
- Reuses an activity-side padded-rectangle scratch object; the overlay makes one defensive copy per target update.
- During opt-in logging, emits one `TRACK_SAMPLE` record per processed face sample with callback timestamps, delivery age, raw/gated eye coordinates, face-relative offsets, face-centre/size velocity, stable positions and displayed positions. The `delivery->draw` performance metric measures only from the FaceInfo callback onward; it cannot expose detection/HAL latency before callback delivery.
- Retains the 300 ms per-eye missing-landmark grace period and the existing face-relative One Euro filter, sensitivity coefficients, spike-confirmation threshold, face-selection rules, and Sony detection pipeline.

The padded envelope means a bracket may extend slightly beyond the raw Sony face rectangle, but never beyond the shared 15% tracking envelope. This deliberate tolerance keeps landmarks near a tight or jittering Sony rectangle visible without snapping their centres to the edge.

The Sony face rectangle is intentionally never smoothed in the tracking path. Only marker sizing is quantised for visual stability; the clip and point gate continue to follow the same raw 15% padded rectangle so the bracket cannot lag behind or escape the current acceptance envelope.

## Physical A7 validation

On the original ILCE-7 with firmware 3.20, verify:
1. The preview and eye brackets remain visible and aligned above the exposure strip.
2. During subject movement, changes in distance, blinks and partial turns, verify that bracket centres stay on the eyes and visible bracket pixels remain inside the shared 15% padded face envelope. Check that brackets shrink near the envelope edge and that brief eye-landmark dropouts hold the last position for up to 300 ms.
3. The 27 dp bottom strip is completely outside the preview image; all four labels and values fit on one line without covering the subject.
4. Shutter speed and aperture update when scene brightness or exposure mode changes.
5. ISO updates in AUTO ISO and manual ISO modes.
6. EV compensation updates after changing it with the camera controls or menu.
7. Opening the native camera MENU hides the EyeFocus overlay and exposure strip; closing it restores both and refreshes the readouts.
8. Still capture, continuous shooting, playback return, and live-view resume continue to work.
9. In Live View, one short DELETE press returns to the application settings. A second short press within one second (whether received before or after the settings screen resumes) opens the exit confirmation. Selecting YES closes the app task, while NO leaves the app open.

The preview region is now shorter only by the compact 27 dp bottom strip. Confirm the camera's displayed framing and marker alignment physically; CI compilation cannot validate the camera's surface scaling, Sony listener delivery, or the real-world stickiness improvement.

## Scope

The integrated implementation descends from the known-good recovery source. It does not include the experimental pan-recovery filter from PR #11. The eye filter gains only a 300 ms missing-landmark grace period; sensitivity and spike-confirmation settings, face-selection, magnification target selection, camera face-detection, and shutter algorithms remain unchanged apart from the separately documented S1 timing and callback-watchdog experiment.

A short DELETE press in Live View returns to the application settings. The process-wide double-press timestamp is retained across the Live View-to-settings activity transition, so a second press within one second still opens the exit confirmation. Confirmed exit closes the task on Android API 16+ and retains a parent-activity fallback for older runtimes.

Physical-camera testing of 0.9.55 on the original ILCE-7 with firmware 3.20 was reported on 2026-12-31: the zoom now responds almost instantly and no longer fails. Treat the HALF-PRESS ONLY zoom reliability issue as solved for this tested camera/runtime configuration. Preserve the 120 ms initial delay, 300 ms HALF-PRESS ONLY watchdog, one 120 ms retry, and 1,000 ms AUTO watchdog as the validated baseline. Do not tune these timings without a reproducible regression or new diagnostic evidence. A missing CameraEx callback may still occur internally even when the camera has applied the requested zoom.


## 0.9.53 overlay and native magnification diagnostics


Opt-in `TRACK_SAMPLE` records now report the actual `EyeFocusOverlay` View width and height independently of the Android camera preview dimensions. Each eye also reports its prediction-only velocity, prediction horizon, whether a non-zero lead was applied, whether the 150-unit face-relative offset cap was reached, and whether the padded-envelope fallback returned the stable point.

The overlay emits one `OVERLAY_DRAW` entry for the first `onDraw()` associated with each newly delivered FaceInfo sample. It records draw start/end uptime, callback-delivery-to-draw latency, nanosecond-derived `onDraw()` duration in microseconds, and actual overlay dimensions. The performance summary includes average/maximum draw duration and the most recently measured overlay size. Disk writing remains queued on the logging worker.

Native preview magnification tracing now distinguishes listener callback arrival from main-handler dispatch. `MAG_CALLBACK_ARRIVAL` and `MAG_CALLBACK_DISPATCH` include command/timeout identifiers, request state, callback thread, callback-to-handler delay, and request age. `MAG_INFO_UPDATED` logs the secondary info callback separately. Request begin/return and watchdog timeout records include the same command identity.

The prior log did not contain raw `PreviewMagnificationListener.onChanged()` entry timestamps, so it could not distinguish a callback that was never delivered from a callback queued behind the main thread. The new trace is intended to identify that difference. No native timeout, retry, tracking, magnification target, or camera-control behavior was changed in this diagnostic build.

## 0.9.54–0.9.55 half-press magnification timing

- HALF-PRESS ONLY mode waits 120 ms after S1 down before issuing the first native magnification request. FaceInfo-driven updates are held during this interval, and S1 release cancels the pending start. AUTO is unchanged by this delay.
- In 0.9.55, the native callback watchdog is 300 ms for HALF-PRESS ONLY and remains 1,000 ms for AUTO. The existing single retry still waits 120 ms after a timeout and requires the trigger to remain active plus a fresh target.
- Timeout log records now include the active mode and retry delay. The shorter timeout does not call `stopPreviewMagnification()`; Sony may have applied the original request even when its state callback was not delivered.
- Physical original-A7 testing on 2026-12-31 confirmed the user-visible result: zoom is now almost instantaneous and no longer fails. Keep the timings unchanged unless a reproducible regression or diagnostic evidence warrants another investigation.
