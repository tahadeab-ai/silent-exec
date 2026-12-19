# Synthetic Android vision fixture
This test-only oracle scores proposals; it never executes them. Coordinates are normalized to the synthetic capture rectangle and use half-open bounds. Validate measured rectangles, separate distractors and keep expected coordinates private to the harness. An invalid response is not abstention.
The Android fixture must supply exposed, ambiguous, visual-only with distractor, absent, and two-step cases, crossed with Arabic/English requests and RTL/LTR UI. Completion comes from the observed fixture state and an exact synthetic token, never from the model claiming success. The app and model runners are not implemented in this change.
Run: `node android-agent/tests/visual-fixture/fixture-oracle.test.mjs`.
