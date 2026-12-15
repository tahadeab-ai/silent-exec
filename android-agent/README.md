# SilentExec for Android

SilentExec is a Kotlin and Jetpack Compose assistant. **Chat** accepts text, voice drafts, and supported attachments. **Agent** handles a separate set of supported Android tasks with explicit approval for sensitive steps and a visible **Stop** button. Desktop development is frozen for this recovery.

## Getting started

1. In **Models**, select a compatible on-device model or configure a supported cloud provider with its final HTTPS address. Local inference can run without internet after the model is installed; cloud inference and model downloads require connectivity.
2. Try **Chat** first. No screen control is required. Voice input goes into an editable draft before sending. A text-only model can use extracted document or OCR text; that does not mean it can interpret image pixels.
3. Use **Agent** for a supported screen task. Enable Accessibility Service only if you intend to let the agent interact with the screen. Overlay, notifications, and microphone settings are separate. You can skip setup or revoke access in Android Settings.
4. Review a sensitive step before approving it. Use **Stop** to cancel. A model saying that a task is complete does not independently verify its outcome.

The APK and local model files use separate storage. Leave room for the selected model and temporary download/import data. Requirements vary by model. A debug APK is not an upgrade for a signed release installation.

## Interface screenshots

The [Android gallery](../README.md#android-screenshots) shows the chat composer, Arabic model browser, and feature permissions. Captured from the Android v6.8 development branch on a 320 × 640 GitHub Actions emulator, using synthetic input. These are not photos of a physical device or a released v6.8 APK. [Source commit](https://github.com/tahadeab-ai/silent-exec/commit/b514b451d6e0aa9656663aefdbaf8d2524338233) · [Emulator run](https://github.com/tahadeab-ai/silent-exec/actions/runs/49413081387).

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

For attachment turns, chat history retains attachment names, not the original files for replay. **Regenerate** does not resend a turn with missing attachments or replace the previous answer. Attach the files again and send a new message to retry.

## Build and test

For ARM64 development use JDK 17, Android SDK 35, NDK `27.3.13750724`, and the checked-in Gradle wrapper. Run from this directory in an authorized development environment:

```sh
./gradlew testDebugUnitTest assembleDebug --no-daemon
python3 -m unittest discover -s tools -p test_verify_release_apk.py -v
```

On Windows, use the Gradle wrapper batch file. The Android emulator workflow uses an isolated x86_64 debug build with synthetic input and screen control disabled. See the [source audit](docs/recovery-audit.md), [acceptance evidence](docs/acceptance-evidence.md), [verification guide](docs/recovery-verification.md), [release checklist](docs/release-checklist.md), and [v6.8 acceptance checklist](../docs/android/v6.8-acceptance.md).

## What is verified

Emulator evidence covers bilingual onboarding, Arabic permission setup at 130% text size, an editable synthetic voice draft, local attachment and Markdown fixtures, and Stop on a synthetic in-flight task after returning from Home. These checks do not prove live-model task success, microphone quality, TalkBack coverage, a performance improvement, or a new signed APK. The Android source targets `6.8.0` (34). A source version is not a published or signed update; use [Releases](https://github.com/tahadeab-ai/silent-exec/releases) for installable artifacts.

See the [Android security policy](SECURITY.md), [contribution guide](CONTRIBUTING.md), and repository [MIT license](../LICENSE). Bundled dependencies and model files have separate rights and notice requirements.
