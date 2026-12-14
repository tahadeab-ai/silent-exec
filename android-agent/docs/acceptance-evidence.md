# SilentExec Android acceptance evidence

This is an Android-only engineering recovery. An Android debug build, a simulator script, and a physical-phone task are distinct kinds of evidence. Do not treat this matrix as a release approval.

## Latest verified checkpoints

- [Android CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48945531757) and [25 emulator scenarios](https://github.com/tahadeab-ai/silent-exec/actions/runs/48945531726) passed at `afa4178`. The isolated executor received no action for an absent numbered element; a separate case rejected a target after the screen changed and dispatched only the fresh target. These tests require neither Accessibility permissions nor real UI actions.

### Local planner acceptance remains open

| Comparison | Observed outcome |
| --- | --- |
| [135M, baseline emulator debug build](https://github.com/tahadeab-ai/silent-exec/actions/runs/48933634060) | Time to first native token sample: 86.066 s. The 90 s step deadline expired before a parsed action. |
| [135M, optimized x86_64 emulator debug build](https://github.com/tahadeab-ai/silent-exec/actions/runs/48934499736) | First token sample at 19.770 s; parsed a reply before opening the fixture. The fixture rejected it. |
| [360M, optimized emulator with typed observation IDs](https://github.com/tahadeab-ai/silent-exec/actions/runs/48946965316) | Real GGUF model loaded, proposed a valid opening click, and received a second screen observation. It proposed another click instead of replying with the visible code. The isolated executor blocked the second action. The two-step gate failed, while 25 normal emulator tests and [Android CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48946965339) passed. |

Timings are single-run engineering diagnostics, not handset benchmarks. The native model is real; the two screens, expected answer and action performer are synthetic. No Android permission was granted and no external Android action was tested in the model experiment. The emulator-only compiler option does not change ARM64 builds.

- [API 35: 22 scenario tests plus the separate Arabic test](https://github.com/tahadeab-ai/silent-exec/actions/runs/48894302727) and [JVM + ARM64 build CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48894302756) at `0a7306f`. The real Activity was recreated while a synthetic agent step was held. The retained session reported interruption, and the next fake step was not replayed. This is not a process-death test or proof that a live Android action was rolled back.
- [API 35 PDF fixture](https://github.com/tahadeab-ai/silent-exec/actions/runs/48890997035) at `c54c7a7` verified the text/24-page limits and rejection of input beyond 16 MiB. The test used generated files; scanned-page OCR quality and large-file memory performance were not measured.

| Checkpoint | Evidence | Limit |
| --- | --- | --- |
| Onboarding, Agent Stop and Chat | [Offline API 35: 14 normal tests plus one Arabic large-text test](https://github.com/tahadeab-ai/silent-exec/actions/runs/48854246320) at `1a9a13a`. | Verified only within the isolated emulator fixtures, without permission grant, a real model, or a physical device. |
| Editable voice draft | [18 normal plus one Arabic large-text test](https://github.com/tahadeab-ai/silent-exec/actions/runs/48871285818), [Kotlin and ARM64 CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48871285780), at `fb0c533`. | A synthetic transcript was edited in the real composer. No message or task started. No microphone, platform recognition or TTS assessment. |
| Offline onboarding UI captures | [English and Arabic at 130%, 320×640 each](https://github.com/tahadeab-ai/silent-exec/actions/runs/48854246320/artifacts/16560955162). | GitHub Actions artifact is retained for seven days; not a before/after comparison or a TalkBack audit. |
| APK preflight policy | [Android CI and four synthetic policy tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/48852646825) at `d2f1571`. | These tests do not verify a newly signed APK or certify redistribution rights. |

## Verified reference

- Reference SHA: `2754a28a5a8a5a14fe24121ec63cf79274c48df9`.
- [Android CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48725719535) passed Kotlin/JVM tests, ARM64 debug assembly and native library inspection.
- [Isolated emulator](https://github.com/tahadeab-ai/silent-exec/actions/runs/48725719556) verified install and foreground launch, Chat → Agent → Chat in Arabic and English, and opposite horizontal ordering of Models and Settings. Android instrumentation verified rejection of Back and Scroll with Accessibility Service disconnected. It did not grant access or execute an external action.
- Initial debug launch diagnostic: API 35, x86_64, offline, no model; seven process-cold launches after one discarded run. Median `2245 ms`, range `2108–2710 ms`. This is `am start -S -W` TotalTime, not TTFD or a before/after result. See [method](startup-measurement.md).

## Required task matrix

| Scenario | Evidence now | Remaining acceptance condition |
| --- | --- | --- |
| Open Android Settings | [API 35 instrumentation](https://github.com/tahadeab-ai/silent-exec/actions/runs/48949211998) passed a parsed action to the real executor and independently observed the Settings foreground package. The executor correctly reported that it could not verify the launch without Accessibility Service. | A real model must request the launch and independently verify the result in an authorized environment. No settings were changed. |
| Open a user-installed app | `AndroidActionExecutor.kt` has an app-launch path; the path was reviewed in source but not exercised. | Launch an authorized fixture app and verify the observed package. |
| Navigate Back | Android instrumentation verifies refusal with screen control off. | With normal consent in an authorized fixture, verify Back changes the expected screen and stop on failure. |
| Scroll | Android instrumentation verifies refusal with screen control off. | Scroll a fixture list and verify content changed in the requested direction. |
| Search via Android Intent | Routing code is not proof of handler availability or result. | Verify an appropriate handler receives synthetic search text and document whether results were observed. |
| Open a browser | `AndroidActionExecutor.kt` has a URL path; no external launch tested. | Use a harmless approved destination in isolation, and verify the browser, not just intent dispatch. |
| Copy text | [API 35 instrumentation](https://github.com/tahadeab-ai/silent-exec/actions/runs/48951360952) parsed an agent action, dispatched through the real executor and independently matched the exact mixed Arabic/English fixture in the focused app's clipboard. | Model selection of the command and handset behavior were not tested. This was separate from Chat code copy. |
| Create an alarm | `NativeIntentExecutors.kt` uses `AlarmClock.ACTION_SET_ALARM`; no alarm created. | Use only an authorized fixture, verify clock state and document the clean-up. |
| Recover from unavailable target | Verified execution can return `TargetNotFound` or a failure; no end-to-end recovery observed. | Simulate an absent fixture target; verify bounded retries and accurate terminal state. |
| Handle missing permissions | Back and Scroll refusal reproduced on Android; UI showed disabled screen control in both languages. | Cover other required access and service loss during a task; untested behavior stays unverified. |
| Stop a running task | JVM fakes cover cancellation before dispatch and during confirmation. [API 35 tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/48759081432) verified that cancellation after the first fake action prevents the second and emits Cancelled; the control case reached both. | The [UI fixture](https://github.com/tahadeab-ai/silent-exec/actions/runs/48806651419) tapped the actual Stop control, cleared running state, and blocked further fake steps. A real model and physical handset remain out of this evidence. |
| Unsupported instruction | JVM parser/batch tests reject unknown and malformed actions; model interpretation was not tested. | Distinguish rejected command from an unsupported natural-language request on a real inference path. |
| Recover after application backgrounding | The [API 35 emulator run](https://github.com/tahadeab-ai/silent-exec/actions/runs/48756685147) verified Home → resume of the same Activity and process, preserving idle Agent mode with screen control off. | [API 35 active fixture](https://github.com/tahadeab-ai/silent-exec/actions/runs/48867373066) retained the same Activity, running task, and goal trace across Home → resume. Stop blocked the next fake step. Process death and a live model/tool remain unverified. |

At `d9319a0279ff32aa02ac5cf2280969418c70758d` the [Android JVM and ARM64 checks](https://github.com/tahadeab-ai/silent-exec/actions/runs/48763945747) passed. At `59f73969021329478f8d874657f80d20b5f3ddbb`, the [API 35 emulator](https://github.com/tahadeab-ai/silent-exec/actions/runs/48764003019) passed seven tests, including explicit failure on the step limit and on a failed fake reply. The latter commit changes only the smoke workflow. Neither test validates a model-declared completion or the real-world outcome of a task.

The test harness also includes a permission-free parser-to-executor fixture for a synthetic local `reply`. This checks only existing local dispatch and returned content, not model or GUI automation; record its run evidence separately once verified.

## Voice cancellation evidence

- The [JVM coverage](https://github.com/tahadeab-ai/silent-exec/actions/runs/48951360956) includes `VoiceCaptureFenceTest.delayedFinalCannotSubmitAfterClosing` and `latestCaptureAcceptsOnlyOneFinal`. It tests synthetic callbacks, not Android's installed speech provider.
- [Android instrumentation](https://github.com/tahadeab-ai/silent-exec/actions/runs/48951360952) exercised `voiceTranscriptJoinsAnEditableDraftWithoutSending` through the real Activity: a synthetic transcript appeared in the editable composer, while the message count and agent running state stayed unchanged.
- Source inspection confirms the explicit Close handler and `MainActivity.onPause` cancel recognition and stop speech when the voice overlay is open. The full recognizer-to-UI close/background race has not been exercised with a microphone. Arabic/English recognition and TTS quality remain unmeasured.

## Permission setup evidence

- [API 35 onboarding](https://github.com/tahadeab-ai/silent-exec/actions/runs/48836953252): the English screen-control explanation was visible, and tapping Not now closed the sheet with Accessibility Service disabled. This did not test granting permissions, TalkBack, or physical devices.

- [API 35 Arabic at 130%](https://github.com/tahadeab-ai/silent-exec/actions/runs/48845038854/attempts/2): the Arabic explanation and dismissal control were visible with larger system text; tapping the actual button left screen control off. The normal 14-test suite passed separately.
- The emulator workflow collects opt-in English and Arabic onboarding screenshots from the synthetic offline fixture when both test suites pass. These images show the current UI, not a before/after comparison. They do not establish TalkBack behavior.

## Chat intake and rendered Markdown evidence

- [API 35 image notice check](https://github.com/tahadeab-ai/silent-exec/actions/runs/48980856545) at `6bff86a`: 30 instrumentation tests and the separate enlarged-text test passed. `offlineImageNoticeDistinguishesMissingAndExtractedText` checked the English no-text and extracted-text messages and the Arabic no-text message using synthetic attachment state in the real Compose screen. This verifies what Chat tells the user, not on-device OCR or visual inference. [Android CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48980856623) passed on the same commit.

- [Offline emulator request-body check](https://github.com/tahadeab-ai/silent-exec/actions/runs/48979692847) at `4e1c3ba`: the OpenAI-compatible streaming JSON included the text extracted from a generated PDF and the exact encoded bytes of a generated image in the current turn. The earlier turn stayed text-only; neither local file path was included. No server received the request, and no model interpretation was tested.

- [Android attachment fixture](https://github.com/tahadeab-ai/silent-exec/actions/runs/48810237292): read a synthetic text file into the prompt and separated synthetic OCR text from the native-vision prompt path. No real model, file picker, PDF, or image pixels were validated by that run.
- [Bounded text fixture](https://github.com/tahadeab-ai/silent-exec/actions/runs/48813544610): verified prefix retention and the truncation notice for an oversized synthetic text file; no claims for PDF or image decoders.
- [API 35 Markdown view](https://github.com/tahadeab-ai/silent-exec/actions/runs/48819534191): observed a real Compose table cell, fenced code, and the English and Arabic copy controls inside Chat. This run did not verify the clipboard, Markdown images, external links, or screen readers.
- [API 35 Markdown clipboard and image fallback](https://github.com/tahadeab-ai/silent-exec/actions/runs/48824748828): 13 instrumentation tests passed. Chat’s copy button copied the synthetic code without fences, and model-supplied Markdown image references displayed an English or Arabic placeholder rather than automatically loading the URL. This is not a visual-model or external-image test.

- [Android local image preview and removal](https://github.com/tahadeab-ai/silent-exec/actions/runs/48833488709): verified that a synthetic PNG placed in the pending composer was shown and could be removed using the actual Arabic button. This did not exercise the system picker or ask a model to read the image.

## Release limits

Not tested here: physical hardware, full permission onboarding or TalkBack, production model and task latency, before/after visual evidence, performance on a handset, or source-to-release signer continuity. Use [release checklist](release-checklist.md) for package identity, signer, component notices, checksum and publication gates.

Next acceptance gates:

1. Run a harmless task with an actual compatible model and verify the result against an authorized Android fixture. Current emulator tests inject synthetic model or tool behavior where noted.
2. Verify process death and device-specific interruption, Arabic/English speech quality, TalkBack, and controlled before/after performance. Do not report emulator-only smoke evidence as a handset benchmark.
3. Verify a signed ARM64 candidate against the previous release certificate and account for all redistributed libraries/assets. No signed candidate has been verified. The current recovery commits are not a release.

An isolated screenshot, passing test suite, or debug build does not authorize a release.
