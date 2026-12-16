# Android agent exit triage

Use a signed candidate that includes the previous-process diagnostic. An older build may omit this field even when Android recorded an exit. Do not uninstall the app or clear its data to collect evidence.

## Safe handset check

1. Note the build and version code, Android version, inference source, execution mode, and approximate local time.
2. Use a non-sensitive target such as Android Settings. Try one explicit launch in Preview, then separately in Assisted execution if you want to test real actions and the accessibility service is connected. Preview should not leave SilentExec; Assisted should show the target or report a failure. Do not use an account or change any setting in the target app.
3. If the launcher appears unexpectedly, reopen SilentExec once. In its diagnostic report, copy only the **Previous Android process exit** line if present, its device-local timestamp, and whether there was a last agent step. If the line is absent, record that fact. Do not publish the full report, conversations, screen contents, crash traces, or credentials.

| Observation | Interpretation |
| --- | --- |
| Exit timestamp matches the attempted task | Use the recorded reason to choose a targeted investigation: native runtime for a native crash, blocking behavior for ANR, or allocation and process pressure for system-reported low memory. The reason alone does not locate a cause in code. |
| Timestamp is older, or no matching record is available | Do not infer a crash or rule one out. The launcher can also appear without the app process dying; inspect the last authorized step and foreground transition separately. |
| Target opened as requested | A launch into the target is expected in Assisted execution. It is not evidence that a second dependent step passed. |

## Startup and local-model evidence

The historical in-app `appStartupMs` starts at `Application.onCreate` and ends in a Compose effect. Service-first process creation, before a user opens the visible activity, can inflate this interval; it is also derived from wall-clock timestamps. Do not read it as user-perceived startup time or as evidence of OOM. A memory snapshot collected after reopening is not the memory available at exit.

Use Android's [TTID and TTFD definitions](https://developer.android.com/topic/performance/issues/launch-time) for launch benchmarks. Record actual launch type, build, model, requested and effective context, and whether the process started through an activity. Measure model readiness and first generated token separately. The synthetic emulator test for local GGUF exercises an in-memory screen and validates the exact observed value; it does not exercise Samsung foreground behavior, the app launch intent, or an installed third-party app. See the [Android acceptance matrix](v6.8-acceptance.md).
