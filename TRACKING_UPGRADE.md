# Sony EyeFocus tracking upgrade

This document records the tracking and magnification implementation integrated into `main`, including camera-dependent behaviour that remains under physical validation. It separates implemented functionality from deferred work and unverified assumptions.

## Implemented tracking and magnification changes

- Added opt-in end-to-end timing measurements using the same `SystemClock.uptimeMillis()` time base:
  - FaceInfo delivery to face-processing start.
  - FaceInfo delivery to filtered eye output.
  - FaceInfo delivery to actual overlay `onDraw()`.
  - Average and maximum latency are included in the existing performance summary.
- Kept the existing latest-FaceInfo-only queue. Newer FaceInfo callbacks replace pending samples instead of accumulating a UI-thread backlog.
- Replaced fixed-alpha eye smoothing with a One Euro-style adaptive filter in the normalized camera coordinate space. The existing two-sample large-jump guard remains.
- Added cadence-adaptive, speed-gated display prediction (60% of the processed FaceInfo interval, maximum 72 ms). A separate 4 Hz derivative and a 150-unit cap operate only on the display point; the stable One Euro position path and its 1 Hz derivative remain unchanged.
- Strengthened AUTO eye selection: the existing centre-distance margin is retained, and a switch must be requested by two consecutive samples.
- Added nearest-face association using face-rectangle IoU when Sony changes FaceInfo IDs. When SUBJECT LOCK is enabled, a geometrically continuous face can inherit the lock under an IoU threshold of 0.25.
- Added a single latest-desired magnification target slot. While a native request is in flight, newer eye targets replace the pending target. After the callback, a new native command is issued only when the latest target exceeds the existing sensitivity-dependent deadband.
- Added a coalesced-target count to the magnification performance summary.
- Uses a mode-specific native callback watchdog and one bounded retry. The retry prefers the newest coalesced target when one exists; the physically tested 0.9.55 timing configuration is documented below.

## Already present before this upgrade

These were verified in the pre-upgrade code and were not duplicated:

- Cached native magnification levels and ratios.
- A latest-sample FaceInfo queue (size one) that coalesces callbacks.
- The original one-second magnification callback watchdog and one bounded reassertion (the HALF-PRESS ONLY threshold was shortened experimentally in 0.9.55).
- Face-centre fallback when eye landmarks are temporarily missing.
- Separate eye-marker expiry and configurable magnification/subject hold.
- Optional SUBJECT LOCK by Sony FaceInfo ID.
- Hidden eye markers while native magnification is active.
- Reused preview/JPEG/pixel buffers and asynchronous CameraSequence shutdown.
- Android S1/S2 event authority with ScalarInput fallback.

## Not implemented or deliberately deferred

These items remain open; do not describe them as completed:

- **SUBJECT LOCK default:** it remains OFF by default to preserve existing user preferences and behaviour. Automatically enabling it needs real-camera evaluation.
- **Marker lifetime reduction:** remains 600 ms. Test 300 ms (and possibly 200 ms) before changing it; the current interval may be masking brief Sony metadata gaps.
- **Stop/release debounce:** no extra 150–250 ms debounce was added. Physical S1 release remains immediate; the configured eye-loss hold already suppresses short detection gaps.
- **Pre-warming native magnification:** not added. The camera API's cold-start cost and a safe benign query need to be established on the ILCE-7.
- **ScalarInput early S1 arming:** not added. Android S1 events remain authoritative; speculative early arming could create false magnification starts.
- **Choreographer rendering:** not added. The target runtime supports Android API 10, while Choreographer is only available from API 16. A compatible optional/reflection path would need justification from measurements.
- **Moving FaceInfo processing off the main thread:** not refactored. The current processing path touches camera/session state and UI updates; moving it requires a clear immutable hand-off and lifecycle/capture synchronization design.
- **Preview crop/orientation calibration:** filtering is performed before the overlay's coordinate mapping, but actual crop/rotation alignment still requires static-target tests on the physical A7.
- **Rendering during native magnification:** intentionally unchanged; markers remain hidden because the zoomed-preview transform is not reliable.
- **Sharpness pipeline:** not refactored.

## Required physical-camera validation

Build success does not validate Sony firmware behaviour. On an original ILCE-7 running firmware 3.20, test:

1. AUTO mode: initial acquisition, slow eye movement, fast movement, camera pan, subject stationary, and eye landmark loss/reacquisition.
2. HALF-PRESS ONLY: S1 down/up, press while an eye is already detected, press while no target is available, and repeated short presses. The user reports that 0.9.55 now zooms almost instantly without failures on the original A7; treat user-visible half-press reliability as solved for this tested configuration, and reopen these checks only if a regression appears.
3. Magnification internals: callback success, callback timeout/retry, small movements inside the deadband, large movements while a request is pending, and explicit stop remain useful diagnostic checks if a future regression occurs. Do not change the validated timing thresholds without reproducible evidence.
4. Subject changes: one person, two people crossing, face ID changes, temporary occlusion, and SUBJECT LOCK both OFF and ON. Verify that IoU association does not transfer a lock to the wrong person; the 0.25 threshold may need tuning.
5. Capture interaction: single exposure, continuous burst, release during tracking, and tracking resumption.
6. Portrait/landscape and static targets near the preview edges to assess marker alignment.
7. Compare delivery-to-process, delivery-to-filter, delivery-to-draw, magnification request count, coalesced target count, and callback latency in opt-in diagnostics.
8. Inspect `TRACK_SAMPLE` records to align raw Sony eye coordinates, face-relative eye offsets, face-rectangle motion, stable filtered points and display-predicted points against their uptime timestamps. The delivery-to-draw metric starts at the FaceInfo callback and excludes detector/HAL latency before metadata delivery.

## Refactor decision gate

Consider a larger tracking/rendering refactor only after the above measurements show a persistent bottleneck or after the incremental changes fail to improve perceived tracking. Candidate refactors are a dedicated tracking worker with immutable render snapshots, explicit face association independent of Sony IDs, and a frame-synchronised overlay renderer compatible with the legacy runtime.


## Display-prediction and lag diagnostics (0.9.52)

- The display predictor now uses a separate 4 Hz low-pass derivative. The original 1 Hz derivative remains the input to the One Euro cutoff, so the stable eye point is not made more responsive or noisier by this experiment.
- The predictor-only offset cap is 150 face-relative units. These units are converted back through the current face rectangle, so the preview-pixel displacement scales with face size; they are not 150 full-frame normalized units.
- Opt-in `TRACK_SAMPLE` records are emitted for each processed face sample. They include sample and callback uptime timestamps, delivery age, sample interval, face-rectangle centre and dimensions, face-centre/size velocity, raw Sony eye points, gated points, face-relative eye offsets, stable points, display points and display lead.
- The performance summary's FaceInfo-delivery-to-draw measurement covers app-side queueing, processing and UI draw scheduling after `onFaceDetected()`; it cannot measure detector/HAL delay before the callback.
- The unknown-ID subject-reset threshold is 0.15 IoU when either adjacent ID is unavailable; known-ID changes retain the 0.25 threshold. This is a continuity-versus-reset trade-off and should be checked with two-person crossings and fast pans.


## 0.9.53 diagnostic instrumentation


- `TRACK_SAMPLE` reports actual overlay View dimensions, separate from the Android camera-preview source dimensions.
- Per-eye diagnostics include prediction-only velocity, prediction horizon, whether display prediction changed the stable point, whether the 150-unit offset cap was reached, and whether the padded-envelope fallback rejected the predicted point.
- `OVERLAY_DRAW` records actual `onDraw()` start/end uptime, callback-delivery-to-draw latency, nanosecond-measured draw duration in microseconds, and overlay dimensions once per newly delivered FaceInfo sample. The performance summary also reports average/maximum draw duration.
- `MAG_CALLBACK_ARRIVAL`, `MAG_CALLBACK_DISPATCH`, and `MAG_INFO_UPDATED` separate CameraEx listener entry from main-handler processing, and correlate both with a monotonically increasing native-command ID, timeout generation, callback thread and request age.
- The 0.9.53 trace made it possible to separate CameraEx listener arrival from main-handler dispatch. The 0.9.54 A7 session subsequently measured 20 initial callbacks at 36–75 ms, four initial 1,000 ms watchdog expirations whose single retries all received callbacks, and ten requests released before a callback or timeout was recorded. This provided a basis for a shorter HALF-PRESS ONLY watchdog, but did not prove that every missing callback means the native zoom was not applied.

## 0.9.54–0.9.55 half-press magnification timing

- Version 0.9.54 defers the first native magnification request in HALF-PRESS ONLY mode by 120 ms after S1 is detected. Both direct S1 handling and FaceInfo-driven eye/face updates are gated during the delay, so no request can bypass it. Releasing S1 before the timer fires cancels the pending start. AUTO mode is unchanged.
- The 0.9.54 physical A7 log reported actual S1 start times of 123–173 ms (median 130 ms) after key-down. Among 34 starts, 20 initial requests received a callback, four timed out at the previous 1,000 ms threshold and recovered after one retry, and ten were released before a callback or timeout was recorded.
- Version 0.9.55 shortens the callback watchdog to 300 ms only in HALF-PRESS ONLY mode. AUTO retains 1,000 ms. The existing single retry remains 120 ms after timeout and is issued only while the trigger is active and a fresh eye/face-centre target exists.
- Physical validation on the original ILCE-7 with firmware 3.20 on 2026-12-31: the user reports that version 0.9.55 now zooms almost instantly and no longer fails. Treat the user-visible HALF-PRESS ONLY reliability issue as solved for this camera/runtime configuration. Keep the 120 ms initial S1 delay, 300 ms HALF-PRESS ONLY watchdog, one retry after 120 ms, and 1,000 ms AUTO watchdog unchanged unless a reproducible regression or new log evidence justifies a change.
- This result does not prove that CameraEx always delivers its callback; Sony may still omit a callback after applying a native zoom request. The existing `MAG_CALLBACK_ARRIVAL`, timeout mode/threshold, retry and release diagnostics remain available for investigating any future regression.
