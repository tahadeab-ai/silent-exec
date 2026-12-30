# SilentExec for Android

SilentExec is a Kotlin and Jetpack Compose assistant. **Chat** accepts text, voice drafts, and supported attachments. **Agent** handles a separate set of supported Android tasks with explicit approval for sensitive steps and a visible **Stop** button. Desktop development is frozen for this recovery.

## Getting started

1. In **Models**, select a compatible on-device model or configure a supported cloud provider with its final HTTPS address. Local inference can run without internet after the model is installed; cloud inference and model downloads require connectivity.
2. Try **Chat** first. No screen control is required. Voice input goes into an editable draft before sending. A text-only model can use extracted document or OCR text; that does not mean it can interpret image pixels.
3. In the merged-source workspace, use the separate **Agent** tab for a supported screen task. In the downloadable v6.8.4 RC1, instead tap the inline **Chat** control (**محادثة** in Arabic) in the composer to switch it to Agent mode (accessibility label: **Switch to Agent mode**). Enable Accessibility Service only if you intend to let the agent interact with the screen. Overlay, notifications, and microphone settings are separate. You can skip setup or revoke access in Android Settings.
4. Review a sensitive step before approving it. Use **Stop** to cancel. A model saying that a task is complete does not independently verify its outcome.

The APK and local model files use separate storage. Leave room for the selected model and temporary download/import data. Requirements vary by model. A debug APK is not an upgrade for a signed release installation.

## Interface screenshots

The [current Agent/Thinking gallery](../README.md#android-screenshots) contains 24 unmodified, hash-verified actual screenshots of merged source [`28d80ce`](https://github.com/tahadeab-ai/silent-exec/commit/28d80ce6dfd6ff9623252054aff82e0028944ac2) on an offline API 34 x86_64 debug emulator (480 × 960, 160 dpi). English/Arabic, light/dark, actual permission-needed Agent idle, review of the unsent draft, suggestion prefill, Thinking request on/off and emulator keyboard. Example model labels and draft text are synthetic; no model or Agent task ran during capture. [Manifest](docs/screenshots/main-28d80ce/manifest.json) · [Capture run](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617518112). Historical [v6.8.3 gallery (78 images)](docs/screenshots/v6.8.3/), [v6.8.2](docs/screenshots/v6.8.2/), and [v6.8.1](docs/screenshots/v6.8.1/) cover the earlier interface and components. None of the galleries evidence the issued APK or physical Samsung behavior. The downloadable signed prerelease is [v6.8.4-android-rc1](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.8.4-android-rc1), built from [release source `c4c3821`](https://github.com/tahadeab-ai/silent-exec/commit/c4c38218401eb0e22f4c54cdab14d5c8600fdfb0); [v6.7.0-android](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.7.0-android) remains stable. Download the [ARM64 APK](https://github.com/tahadeab-ai/silent-exec/releases/download/v6.8.4-android-rc1/silent-exec-android-arm64.apk) and [same-release checksum](https://github.com/tahadeab-ai/silent-exec/releases/download/v6.8.4-android-rc1/SHA256SUMS.txt), verify the SHA-256, and install over an existing signed app without uninstalling or clearing data. Stop if Android rejects the update.

## Architecture

```mermaid
flowchart LR
    A[Compose Chat and Agent] --> B[Session ViewModel]
    B --> C[Local or configured cloud inference]
    C --> D[Parse and validate proposed actions]
    D --> E[Approval and policy checks]
    E --> F[Android dispatcher]
    F --> G[Verified result or explicit uncertainty]
    G --> A
```

Screen content, attachments, and model output are input data, not sources of authority. Cloud inference sends request data to the provider you configure. See [permissions and privacy](docs/recovery-verification.md#permissions-and-privacy) before using sensitive material.

**Arabic attachments:** Selectable Arabic text in a PDF and a scanned page are different inputs. The bundled on-device OCR uses [ML Kit’s Latin-script recognizer](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) for images and scanned PDF pages. Do not rely on it to read Arabic script from a screenshot or scan. Prefer a PDF with selectable text or a text export. If you choose an external vision provider, use only files you are authorized to send and review that provider’s privacy terms.

For local attachment follow-ups, each Chat retains recent bounded extracted evidence (up to eight batches and 256,000 characters per Chat), in addition to message and attachment names. Old evidence may be evicted; original files are not retained for automatic replay. A follow-up can refer to a named file or the latest relevant attachment in that Chat, including after reopening. **Regenerate** on the original attachment turn still requires explicit reattachment and a new message; it does not silently replay missing files or repeat a saved-note side effect. Earlier private attachment material is not automatically transferred to a remote provider. Use explicit notes for user-selected cross-chat facts rather than automatically combining unrelated conversations.

### Local Chat tools and Thinking

The composer exposes a Thinking request toggle for curated compatible local GGUF entries; Ara-Reason's protocol remains always on. Other/unknown models and remote engines show unverified or disabled. This is a prompt setting, not an accuracy guarantee. Context is bounded; structured native Chat refuses overflow before cache mutation.

Examples of explicit, model-free operations in Chat:

- `/skill eval_math 6 * 7`
- `/skill text_stats Your text here`
- `/skill csv_shape name,count` followed by pasted CSV records on separate lines
- `/skill unit_convert 5 km to m`
- `/skill save_note Your chosen note` and `/skill search_notes note` (stored locally; explicit only)

Registered skills and optional network/Agent actions still follow their individual capabilities and policies. No arbitrary code execution is implied.

## Build and test

For ARM64 development use JDK 17, Android SDK 35, NDK `27.3.13750724`, and the checked-in Gradle wrapper. Run from this directory in an authorized development environment:

```sh
./gradlew testDebugUnitTest assembleDebug --no-daemon
python3 -m unittest discover -s tools -p test_verify_release_apk.py -v
```

On Windows, use the Gradle wrapper batch file. The Android emulator workflow uses an isolated x86_64 debug build with synthetic input and screen control disabled. See the [source audit](docs/recovery-audit.md), [acceptance evidence](docs/acceptance-evidence.md), [verification guide](docs/recovery-verification.md), [release checklist](docs/release-checklist.md), and [v6.8 acceptance checklist](../docs/android/v6.8-acceptance.md).

## What is verified

Premerge evidence on the integrated workspace source included [107 actual Agent workspace gates, 11 guarded modal dismissals and five descriptor tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/52607340541), [integrated Chat 41 gates plus 13 fixture tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/52602894501), [native 19 gates](https://github.com/tahadeab-ai/silent-exec/actions/runs/52598170691). After the merge, exact source `28d80ce` passed [49 core tests plus six additional instrumentation cases](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617317943), and [adaptive integration](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617317907). Earlier merged Chat source `a3807c8` passed [three actual offline Qwen3.5-2B English text/PDF/history answers](https://github.com/tahadeab-ai/silent-exec/actions/runs/52597302454), including reopening after removal of the original synthetic PDF. Separately, [actual bundled Latin OCR](https://github.com/tahadeab-ai/silent-exec/actions/runs/52620327729) on exact merged source `28d80ce` recovered three locked fields from a synthetic image, reloaded local evidence from disk after deleting the original, preserved Chat isolation and remote-history exclusion, and correctly reported no text for a blank image. All five gates passed offline in a direct extraction/storage fixture, not an Android document-picker interaction or live model inference. The generic observer diagnostics in [#84](https://github.com/tahadeab-ai/silent-exec/pull/84) were verified against 27 ordered gates on [Android 14/API34](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617632480) and the same 27 gates on [Android 12/API31](https://github.com/tahadeab-ai/silent-exec/actions/runs/52622833218), with redacted negative and positive read-only observation and service cleanup. API31 compatibility on x86_64 is not a Samsung One UI or physical ARM64 test. These bounded tests neither establish broad model accuracy nor prove real YouTube task success, Arabic image OCR, microphone quality, TalkBack coverage, handset performance, or physical-device acceptance. The signed `6.8.4` RC1 (versionCode 38) was published and its actual public APK, signer, checksum and release metadata were [independently verified](https://github.com/tahadeab-ai/silent-exec/actions/runs/52154082637). It remains a manual-test prerelease, not a stable OTA update. Later source changes are not part of the signed APK unless the release points to that exact commit.

Since v6.8.3 RC1, the v6.8.4 release source includes originating-process version diagnostics ([#64](https://github.com/tahadeab-ai/silent-exec/pull/64)), cooperative native GGUF CPU cancellation ([#65](https://github.com/tahadeab-ai/silent-exec/pull/65)), a bounded one-shot YouTube compound search with review-only uncertain checkpoints and repeat-action recovery ([#66](https://github.com/tahadeab-ai/silent-exec/pull/66)), grounded numeric Agent proposals with live screen-control admission ([#67](https://github.com/tahadeab-ai/silent-exec/pull/67)), and one inference-step deadline across initial/repair/cloud/LAN paths ([#68](https://github.com/tahadeab-ai/silent-exec/pull/68)). [#69](https://github.com/tahadeab-ai/silent-exec/pull/69) prepared the versioned source. The YouTube path may verify the application handoff, not search results or first-video playback. Physical Samsung acceptance and real speech recognition remain separate tests.

See the [Android security policy](SECURITY.md), [contribution guide](CONTRIBUTING.md), and repository [MIT license](../LICENSE). Bundled dependencies and model files have separate rights and notice requirements.
