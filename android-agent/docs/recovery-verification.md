# SilentExec Android recovery: verification guide

This effort is Android-only. Desktop development, builds and releases are out of scope. The Android baseline was inspected at `2a4958c878f9b1df87c7bc76b394697bd94faf7e`. A compiled APK or a successful unit job is not device acceptance.

## Release gates

1. Verify the Android CI job at the exact source SHA, including unit tests, debug build and arm64 native library inspection.
2. On an isolated emulator or an explicitly authorized test device, record Android version, app version, ABI, inference mode, screen language and expected outcome for each scenario. Use synthetic accounts, inputs and a fixture app. Do not send real messages or perform transactions.
3. Independently verify official Android settings and app launch, Back, scrolling, browser/search intents, copying synthetic text, alarm creation with the device clock, missing permissions, unavailable targets, unsupported instructions, cancellation, and background/reopen behavior. A UI launch or intent dispatch is not proof of the final result.
4. Verify Arabic RTL, English LTR, TalkBack, font scaling, and light/dark modes. Capture screenshots from a running build only. Inspect the adaptive launcher icon with circular and squircle masks and its monochrome appearance on a compatible launcher.
5. Compare cold/warm startup and frame timing with the same device, API, app build type, project inputs and sample count. Separate elapsed time to the first model token and action-step latency by local/cloud inference, and note peak memory, crashes and ANRs. Do not report gains without measurements.
6. Before release, confirm the application ID, version code, ARM64 libraries, signer identity and continuity with a known-good previous APK, artifact SHA-256, and license/redistribution rights. Never publish a debug-signed APK as a production upgrade or replace an existing release.

## Product references

- [Common Android Intents](https://developer.android.com/guide/components/intents-common) and [Google Play AccessibilityService policy](https://support.google.com/googleplay/android-developer/answer/10964491?hl=en): prefer explicit, supported intents and preserve user choice; do not claim Google Play eligibility for general-purpose autonomous AccessibilityService behavior.
- [Mobilerun Portal](https://github.com/droidrun/mobilerun-portal): keep feature readiness distinct from accessibility service availability; we do not adopt its network control.
- [Mobile-Agent-v3.5](https://arxiv.org/abs/2602.16855): verify progress and bound retries; no competitor accuracy or parity claim.
- [Tasker](https://tasker.joaoapps.com/userguide/en/tasks.html), [MacroDroid](https://play.google.com/store/apps/details?id=com.arlosoft.macrodroid), [Automate](https://llamalab.com/automate/doc/flow.html): use typed actions, explicit constraints, and visible stop or failure states.
- [Gemini Live](https://support.google.com/gemini/answer/15274899?hl=en) and [ChatGPT Voice](https://help.openai.com/en/articles/20001274-chatgpt-voice): use visible input and sharing status. No competitor asset is copied.
- [Material 3 Compose](https://developer.android.com/develop/ui/compose/designsystems/material3), [RTL pseudolocales](https://developer.android.com/guide/topics/resources/pseudolocales) and [Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview): validate semantics, directional layout and reproducible performance.

## Cloud provider connectivity

Enter the final HTTPS base URL for OpenAI-compatible providers. Redirects are not followed; use the final address supplied by the provider. Plain HTTP is limited to unauthenticated loopback on the device. This requirement does not secure the separate legacy LAN bridge; avoid sending sensitive material or using that bridge over an untrusted network.

## Android action contract
- The Android runtime declines `wait` and `web_fetch` both individually and in batches, even if confirmation was given. Their enum values remain for decoding and compatibility with shared contracts; they are not supported Android capabilities in this milestone.
- A batch accepts one to four actions in either `actions` or the legacy `batch` field, not both. Unknown, malformed and nested children invalidate the full batch before it runs. The Android executor checks the same list that it executes.
- These are runtime and JVM contract checks. They do not establish correct behavior for every action-specific argument, every filesystem path, every Android UI surface, or the desktop client.

## Permissions and privacy

| Android access | Why it exists | If you decline |
| --- | --- | --- |
| Accessibility Service | Lets Agent mode inspect the visible accessibility tree and perform supported UI interactions. Screen content can be sensitive. Enable it only for a task you intend to run, and turn it off in Android Settings when you no longer need it. | Screen interaction is unavailable. Chat does not require enabling the service. |
| Microphone | Supports voice input. | Use typed input. |
| Overlay and notifications | Support the optional floating control and its foreground status. | Use the app in the foreground. |
| Battery optimization exemption | Optional background reliability setting. | Android can suspend background work; do not assume tasks will continue. |
| Package visibility | Lets the app discover and target installed applications. | App discovery depends on Android policy and device configuration. |
| Install unknown apps | Applies when using the built-in APK update flow. Android controls installation consent. | Install a verified APK manually or skip the update. |

A compatible model must already be available on the device to use local inference offline. Downloading a model, cloud inference, and remote services require connectivity. Cloud inference sends request content to the provider you configure; review its data handling before using sensitive text or screens. This permission guide is based on the Android manifest and application code, not a platform compliance certification.

**Chat attachments and history.** Saved chat history retains your typed messages, attachment filenames, and generated replies. It does not store extracted document text or selected image payloads as attachment bodies. Replies may still quote attachment content, and previous message text can be included as context for later turns. In cloud mode, the configured provider can receive extracted document text and encoded image data. SilentExec does not control that provider's retention. Deleting a local conversation does not delete anything already sent to a provider.

**Android backup and transfer.** The manifest disables Android app backup. On Android versions that support the app's data extraction rules, those rules also exclude app files, databases, preferences, and app-specific external data from cloud backup and device-to-device transfer. They do not delete files on the device or data already sent to a provider. Backup and transfer behavior has not been verified on a physical device.

## Known limits
- Stopping a task prevents further dispatch at checked boundaries; it does not roll back an action already handed to Android.
- Fixture tests use a fake performer and never change device settings. UI, accessibility and physical-device acceptance must be reported separately.

## Mode-switch evidence

At `ef3bba7f16ee5713b76466ac2e6a1cd98ab9eb81`, [Android CI](https://github.com/tahadeab-ai/silent-exec/actions/runs/48641730968) passed the JVM suite and ARM64 debug build. The [isolated offline emulator](https://github.com/tahadeab-ai/silent-exec/actions/runs/48641730952) verified Chat → Agent → Chat and that screen control remained off. It did not run an agent task, press Stop during a real action, test both languages, or measure accessibility or performance.

## On-device OCR privacy

The Android app includes Google ML Kit text recognition. According to [Google's ML Kit terms and privacy documentation](https://developers.google.com/ml-kit/terms), recognition inputs and outputs are processed on-device by ML Kit; its APIs may make network requests for updates and send performance and usage metrics. This is separate from any cloud inference provider configured in SilentExec. Do not infer from an offline startup check that the app never uses the network.
