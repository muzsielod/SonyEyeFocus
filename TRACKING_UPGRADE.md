# Sony EyeFocus tracking upgrade

This document tracks the latency/tracking work separately from the stable `main` branch. The upgrade is being developed on `prototype/tracking-latency-upgrade`.

## Implemented in this branch

- Added opt-in end-to-end timing measurements using the same `SystemClock.uptimeMillis()` time base:
  - FaceInfo delivery to face-processing start.
  - FaceInfo delivery to filtered eye output.
  - FaceInfo delivery to actual overlay `onDraw()`.
  - Average and maximum latency are included in the existing performance summary.
- Kept the existing latest-FaceInfo-only queue. Newer FaceInfo callbacks replace pending samples instead of accumulating a UI-thread backlog.
- Replaced fixed-alpha eye smoothing with a One Euro-style adaptive filter in the normalized camera coordinate space. The existing two-sample large-jump guard remains.
- Added a conservative, speed-gated 75 ms constant-velocity prediction, capped to 75 normalized coordinate units. Prediction is disabled for slow/stationary samples.
- Strengthened AUTO eye selection: the existing centre-distance margin is retained, and a switch must be requested by two consecutive samples.
- Added nearest-face association using face-rectangle IoU when Sony changes FaceInfo IDs. When SUBJECT LOCK is enabled, a geometrically continuous face can inherit the lock under an IoU threshold of 0.25.
- Added a single latest-desired magnification target slot. While a native request is in flight, newer eye targets replace the pending target. After the callback, a new native command is issued only when the latest target exceeds the existing sensitivity-dependent deadband.
- Added a coalesced-target count to the magnification performance summary.
- Updated the eye-coordinate jump guard to distinguish isolated spikes from sustained directional movement. A pan is accepted after two directionally consistent samples, then followed for a short 450 ms motion window while direction remains consistent; large unrelated jumps still require confirmation.
- Added opt-in performance counters for large eye-coordinate jumps held by the guard and coherent-pan recoveries.
- Added separate counts for FaceInfo callbacks with no detected face and callbacks with a face but no eye landmarks, so a failed pan test can distinguish detector dropouts from filter rejection.
- Preserved the native callback watchdog and its single bounded retry. The retry prefers the newest coalesced target when one exists.

## Already present before this upgrade

These were verified in the pre-upgrade code and were not duplicated:

- Cached native magnification levels and ratios.
- A latest-sample FaceInfo queue (size one) that coalesces callbacks.
- A one-second magnification callback watchdog and one bounded reassertion.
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

1. AUTO mode: initial acquisition, slow eye movement, fast movement, slow and fast camera pans, abrupt pan direction reversal, subject stationary, isolated landmark spikes, and eye landmark loss/reacquisition. Confirm that coherent pans are followed while isolated spikes remain rejected.
2. HALF-PRESS ONLY: S1 down/up, press while an eye is already detected, press while no target is available, and repeated short presses.
3. Magnification: callback success, callback timeout/retry, small movements inside the deadband, large movements while a request is pending, and explicit stop.
4. Subject changes: one person, two people crossing, face ID changes, temporary occlusion, and SUBJECT LOCK both OFF and ON. Verify that IoU association does not transfer a lock to the wrong person; the 0.25 threshold may need tuning.
5. Capture interaction: single exposure, continuous burst, release during tracking, and tracking resumption.
6. Portrait/landscape and static targets near the preview edges to assess marker alignment.
7. Compare delivery-to-process, delivery-to-filter, delivery-to-draw, magnification request count, coalesced target count, and callback latency in opt-in diagnostics.

## Refactor decision gate

Consider a larger tracking/rendering refactor only after the above measurements show a persistent bottleneck or after the incremental changes fail to improve perceived tracking. Candidate refactors are a dedicated tracking worker with immutable render snapshots, explicit face association independent of Sony IDs, and a frame-synchronised overlay renderer compatible with the legacy runtime.
