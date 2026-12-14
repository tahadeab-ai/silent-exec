# Android startup measurement

The emulator smoke workflow reports a current-build launch diagnostic for SilentExec. Read the Android Emulator Smoke job summary for the raw samples and median. This is a measurement of Activity Manager's `TotalTime` field, not a claim that the app is fully usable or that the agent is responsive.

## Reproduction

- Use the workflow's isolated API 35 x86_64 KVM emulator and debug APK. Keep networking and Accessibility Service off. Do not import or download a user model.
- Run the UI and permission fixtures first. Invoke the same activity using `am start -S -W`, discard one launch, and record seven positive `TotalTime` values, two seconds apart. The app process is restarted for each sample; retained app data, OS caches, and hosted-runner variability remain.
- Report all values, median and range, exact Git commit and run URL. Do not treat the first install or host boot as part of the measurement. This is not a performance threshold.
- For a controlled comparison, measure both commits on the same hardware, Android version, app build type, setup state, locale and workload. Follow [Android startup guidance](https://developer.android.com/topic/performance/issues/launch-time) and use [Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview) for comparable TTID, TTFD and frame timelines.

No warm-start, physical-device, model-loading, first-token, action-latency, memory, jank, crash-rate or ANR measurements follow from this diagnostic.
