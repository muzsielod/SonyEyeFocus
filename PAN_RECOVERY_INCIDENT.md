# Pan-recovery regression incident

Date reported: 2026-12-30

## Observed behaviour

On the original Sony A7, the build from `prototype/pan-motion-recovery` displayed no eye-marker squares and the application became completely unresponsive. The camera could not be shut down normally and required battery removal.

This is a blocking regression. Do not install or test builds from `prototype/pan-motion-recovery` until the cause is understood.

## Recovery build

The `recovery/known-good-tracking` branch is based directly on the previously working `prototype/tracking-latency-upgrade` commit `5ebeab693ebc60f3440462fab5cf0e6895842411`.

Its only code change is the Android package version increment:
- versionCode: 52
- versionName: 0.9.41-known-good-tracking-recovery

The eye filter, face-selection, magnification, shutter and preview runtime code are unchanged from the previously tested prototype. The higher version code permits an in-place Android upgrade.

## Investigation status

The pan-recovery implementation in PR #11 changed only `EyePointFilter` runtime logic and added diagnostic counters. A successful CI build establishes compilation, not camera runtime safety. The exact runtime cause of the freeze remains undetermined.

Next investigation steps:
1. Restore operation with the recovery build before any further experiments.
2. Review the frozen-camera behaviour against a diagnostic capture, if one was produced before the freeze.
3. Reproduce the pan-recovery logic with host-side unit tests and bounded synthetic input sequences before putting it back on the camera.
4. Only reintroduce a small, isolated change after static and automated tests; keep face detection, UI, camera lifecycle and shutter code unchanged.

Do not merge PR #11 or treat pan recovery as validated until the freeze is explained and the camera passes the regression test.
