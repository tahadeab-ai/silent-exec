# SilentExec

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Android CI](https://github.com/tahadeab-ai/silent-exec/actions/workflows/android-ci.yml/badge.svg?branch=main)](https://github.com/tahadeab-ai/silent-exec/actions/workflows/android-ci.yml)
[![Repository CI](https://github.com/tahadeab-ai/silent-exec/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/tahadeab-ai/silent-exec/actions/workflows/ci.yml)
[![Android release candidate v6.8.4 RC1](https://img.shields.io/badge/Android-v6.8.4--rc1-6D5BD0?style=flat-square&logo=android)](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.8.4-android-rc1)
[![PC Release (Frozen)](https://img.shields.io/badge/PC_Release_%28Frozen%29-v5.0.0-475569.svg?style=flat-square)](https://github.com/tahadeab-ai/silent-exec/releases/tag/v5.0.0)

[![Kotlin](https://img.shields.io/badge/Language-Kotlin-7F52FF?style=flat-square&logo=kotlin)](https://kotlinlang.org/)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-2467A4?style=flat-square&logo=jetpackcompose)](https://developer.android.com/compose)

SilentExec is a bilingual Android AI assistant for chat, supported documents, and user-authorized device tasks. It supports Arabic and English, on-device model runtimes, and configurable remote providers. See the [Android guide](android-agent/README.md) for setup, permissions, and verification limits.

> [!IMPORTANT]
> **Permissions, Privacy & Risks**
> - **100% local on-device execution by default (zero cloud telemetry):** Local GGUF (`llama.cpp`) and `LiteRT-LM` models run offline on-device with zero SilentExec telemetry. Network access is used only if you explicitly download models, check updates, or configure a remote Cloud/LAN provider.
> - **Accessibility Service & optional Shizuku:** Required only for **Agent** screen automation — never for **Chat**. You can skip setup or revoke either permission at any time in Android Settings.
> - **Explicit user control & risks:** Screen automation can tap and type inside other apps on your behalf. Sensitive steps require your explicit approval, and a visible **Stop** button cancels execution. Model output may be incorrect or incomplete; always review actions on banking, messaging, or destructive screens.

> [!NOTE]
> The Windows/Linux desktop client is frozen. Active development targets `android-agent/`.

---

## Ecosystem Integration — Ara-Reason-GRPO

[Ara-Reason-GRPO](https://github.com/tahadeab-ai/ara-reason-grpo) is an Apache-2.0 Arabic math reasoning model. Try the **live ZeroGPU Gradio demo** at [`tahadhiab/ara-reason-qwen3-1.7b-demo`](https://huggingface.co/spaces/tahadhiab/ara-reason-qwen3-1.7b-demo). The in-app download requires an Android build that includes the Ara-Reason catalog entry; availability depends on the installed APK version. In a supported build, download the [1.11 GB Q4_K_M GGUF from Hugging Face](https://huggingface.co/tahadhiab/ara-reason-qwen3-1.7b-grpo) in **Models** and use it offline in **Chat** via llama.cpp. The catalog download verifies the exact byte length and the SHA-256 of the published GGUF. After verification, select **Load** on the model card; the download does not switch your active model. SilentExec's `ThinkStreamParser` renders the model's tagged steps in a collapsible card and shows the final answer separately. The catalog model and recognizable Ara-Reason GGUF filenames are Chat-only. The app does not identify arbitrarily renamed imports.

## Android screenshots

**New merged-source Agent and Chat workspace (not an issued APK).** These 24 unmodified screenshots were captured after merging [#81](https://github.com/tahadeab-ai/silent-exec/pull/81) from [application source `28d80ce`](https://github.com/tahadeab-ai/silent-exec/commit/28d80ce6dfd6ff9623252054aff82e0028944ac2) on an offline Android 14 (API 34), x86_64 debug emulator at 480 × 960, density 160, font scale 1.0. The gallery covers both languages and both themes. Agent shows the real permission-needed idle state, explicit draft-destination review and suggestion prefill without execution. Chat shows the Thinking request on/off states and the actual emulator keyboard. The long missing-model name in the Agent screenshots is synthetic fixture data, not a loaded model.

| Agent · English / light | Draft review · Arabic / dark | Agent prefill · Arabic / light |
| :---: | :---: | :---: |
| ![Agent idle with permissions off](android-agent/docs/screenshots/main-28d80ce/workspace-en-light-agent-idle.png) | ![Agent destination review](android-agent/docs/screenshots/main-28d80ce/workspace-ar-dark-agent-draft-review.png) | ![Unsent YouTube suggestion](android-agent/docs/screenshots/main-28d80ce/workspace-ar-light-agent-prefill.png) |
| **Thinking request on · English / light** | **Thinking request off · Arabic / dark** | **Composer + keyboard · English / dark** |
| ![Thinking enabled in Chat composer](android-agent/docs/screenshots/main-28d80ce/workspace-en-light-chat-thinking-on.png) | ![Thinking request disabled](android-agent/docs/screenshots/main-28d80ce/workspace-ar-dark-chat-thinking-off.png) | ![Thinking control above emulator IME](android-agent/docs/screenshots/main-28d80ce/workspace-en-dark-chat-thinking-ime.png) |

[24-image gallery](android-agent/docs/screenshots/main-28d80ce/) · [SHA-256 manifest](android-agent/docs/screenshots/main-28d80ce/manifest.json) · [Capture run](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617518112). All images were hash-verified and visually inspected. This is a debug-source gallery with synthetic unsent drafts and setting changes, not a signed v6.8.4 RC1 APK, physical Samsung test, real model inference, speech recognition, task completion or update installation. No user data is shown.

Historical compact-interface galleries: [v6.8.3 (37), 78 actual images](android-agent/docs/screenshots/v6.8.3/) ([manifest](android-agent/docs/screenshots/v6.8.3/manifest.json), [source](https://github.com/tahadeab-ai/silent-exec/commit/3bab90c4145eb30ae8d2f679d624ef34395d802c), [run](https://github.com/tahadeab-ai/silent-exec/actions/runs/52098085852)); [v6.8.2 (36), 30 images](android-agent/docs/screenshots/v6.8.2/); [v6.8.1 (35), 24 images](android-agent/docs/screenshots/v6.8.1/). The older galleries cover Models, settings, voice/permission states and enlarged text; they are not the current four-tab workspace or signed APK.

## Key capabilities (merged Android source; see release scope below)

- **Separate Chat and Agent workspaces**:
  - Four compact tabs: **Chat**, **Agent**, **Models**, and **Settings**. Agent provides current permission/status, actual model/mode/language controls, explicit Start/Stop, and suggestions that prefill the draft without executing it. Switching destination with a nonempty draft requires explicit review; Chat history and attachment drafts stay owned by their conversation.
  - The **Live Agent Mission Card** exposes current execution stage and Stop, not an invented percentage of task completion. Interrupted-task recovery does not automatically replay ambiguous or one-shot effects.
- **Bounded local Chat context and Thinking**:
  - Keep complete conversation turns within the selected context budget. Native structured Chat preflights the exact token count and explicitly refuses an overflowing prompt before mutating the cache; estimates are not a guarantee of available memory.
  - The composer Thinking request control exposes a supported GGUF prompt request for curated Qwen3.5/LFM3 entries. Ara-Reason is always on for its protocol; unverified engines/models disable the control. The setting is not proof that any response will be correct or that every model supports reasoning.
- **Verified Agent Execution (`AgentOrchestrator` + `AndroidActionExecutor`)**:
  - Closed-loop **`Observe → Plan → Act → Verify → Recover → Continue`** architecture with typed `ActionExecutionResult` (`Success`, `TargetNotFound`, `ExecutionFailed`, `VerificationFailed`, `Blocked`); outcomes can also remain unverified.
  - Enforces `ensureAgentContext4K()` (`n_ctx = 4096`) with automatic Chat `n_ctx` restoration, `TreeCompressor.compressForAgent()` (`<= 40` nodes), `PromptFormatter.buildCompactAgentPrompt()` (`<= 2400` chars), `maxTokens = 320`, `MAX_RECOVERY_RETRIES = 4` with rotating strategies + in-loop JSON repair, `SensitiveScreenGuard`, `ScreenJournal`, and event-driven `IdleWaiter` (`250ms` quiet settle, `1500ms` ceiling).
- **Multi-Runtime Inference**:
  - **Local GGUF (`llama.cpp` JNI)** with lazy on-demand loading (`"Loading model..."` pill).
  - **Google `LiteRT-LM`** (`.litertlm` / `.task`) for local text and multimodal vision.
  - **Cloud / LAN API** (OpenAI-compatible Gemini, Groq, OpenRouter, Ollama).
- **Smooth Streaming & Smart Scroll**:
  - `60ms` `TokenBatcher` cadence, incremental/memoized Markdown & KaTeX-style math rendering, and a `SmartScrollLatch` that never fights upward scrolling (with a floating `"↓"` Jump to latest button).
- **Voice Mode (`VoiceController` + `VoiceModeOverlay`)**:
  - Local dictation depends on a compatible on-device recognizer and language availability. The interface provides capability/setup/recheck feedback, optional voice settings, editable drafts and local TextToSpeech/Read Aloud when supported by the installed engine. No cloud speech fallback or device accuracy is implied.
- **Supported attachments and 11 built-in skill manifests (`SkillRegistry`)**:
  - Extract available text from supported PDFs/documents and OCR from supported images. Recent extracted evidence is bounded and retained in its own Chat for local follow-up, not raw attachment replay or automatic remote transfer. The bundled OCR is Latin-script; selectable Arabic PDF text and Arabic scanned imagery are different inputs. Visual interpretation requires a genuinely compatible vision runtime/model.
  - Explicit local Chat operations include arithmetic, text statistics, CSV shape, unit conversion and user-requested saved-note search/store. They do not require a loaded model or device automation. Other registered skills are capability- and permission-dependent; registry presence is not proof of successful execution.
- **3-Tier Settings & 4-Metric Telemetry (`PerformanceMetrics`)**:
  - **`Simple`**, **`Advanced`**, and **`Developer`** tiers, tracking `appStartupMs`, `modelLoadMs`, `firstTokenMs`, and `agentStepMs` (observe/infer/act/verify) plus native heap & KV cache estimates.

---

## Installation

Download the signed `arm64-v8a` APK and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/tahadeab-ai/silent-exec/releases):

- **Latest stable:** [`v6.7.0-android`](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.7.0-android) — `silent-exec-android-arm64.apk` (`SHA-256: fed55aef369e14d510812c4ccf357a73f3d18644b4f88b31a9f089744662fb1a`)
- **Pre-release candidate:** [`v6.8.4-android-rc1`](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.8.4-android-rc1) — [signed ARM64 APK](https://github.com/tahadeab-ai/silent-exec/releases/download/v6.8.4-android-rc1/silent-exec-android-arm64.apk) and its [release-specific SHA256SUMS.txt](https://github.com/tahadeab-ai/silent-exec/releases/download/v6.8.4-android-rc1/SHA256SUMS.txt) (`SHA-256: 0fbd712fc5a3309ecaef1b5ff6bff6ab865a9f8c7dc9bfb63408890a294a636c`).

The signed v6.8.4 RC1 (versionCode 38) was built from [release source `c4c3821`](https://github.com/tahadeab-ai/silent-exec/commit/c4c38218401eb0e22f4c54cdab14d5c8600fdfb0) for manual device testing. [Independent verification](https://github.com/tahadeab-ai/silent-exec/actions/runs/52154082637) matched the published APK, signer, version, checksums and release metadata; it did not install the APK on a physical phone. Later changes on `main` are not included merely because they share the same source version. The stable Android release remains v6.7.0-android; the in-app stable update channel does not advertise the prerelease. Verify the SHA-256 checksum from the same release before installing. Install over the existing signed app without uninstalling or clearing data; stop if Android rejects the update.

```bash
# Linux / macOS
sha256sum -c SHA256SUMS.txt

# Windows PowerShell
Get-FileHash .\silent-exec-android-arm64.apk -Algorithm SHA256
```

## Usage

1. Install `silent-exec-android-arm64.apk` on an Android 8.0+ (`arm64-v8a`, `minSdk = 26`) device.
2. In the **Models** tab, download a local GGUF / LiteRT-LM model (e.g., `Qwen3.5-2B-Q4_K_M.gguf`) for offline inference, or configure an optional Cloud/LAN HTTPS endpoint.
3. Start in **Chat**; it does not require screen control or Accessibility Service.
4. In the downloadable v6.8.4 RC1, tap the inline **Chat** control (**محادثة** in Arabic) in the composer to switch it to Agent mode (accessibility label: **Switch to Agent mode**) for supported screen tasks. The separate **Agent** tab and its draft-destination review are available in the later merged-source workspace, not this APK. Explicitly enable **Accessibility Service** (and optionally **Shizuku**) in Android Settings. Approve sensitive actions when prompted, and use **Stop** to cancel.
5. Microphone access is optional and separate, used only for voice drafts and Voice Mode.

---

## 🧪 Testing & Verification Scope

- **Automated JVM Unit & Acceptance Tests (`./gradlew testDebugUnitTest`)**:
  - Verified in GitHub Actions **Android CI** on every push, including [AgentAcceptanceSuiteTest.kt](android-agent/app/src/test/java/com/silentexec/android/AgentAcceptanceSuiteTest.kt) (9 end-to-end simulated scenarios), [V570ReliabilityAndOrchestratorTest.kt](android-agent/app/src/test/java/com/silentexec/android/V570ReliabilityAndOrchestratorTest.kt), [V580PerformanceAndScrollTest.kt](android-agent/app/src/test/java/com/silentexec/android/V580PerformanceAndScrollTest.kt), and [V590VoiceAndUiTest.kt](android-agent/app/src/test/java/com/silentexec/android/V590VoiceAndUiTest.kt).
  - *Note*: JVM tests use simulated UI trees and fake `UiActionDriver` / `ModelRuntimeEngine` implementations; actual emulator AccessibilityService and x86_64 GGUF JNI evidence is reported separately; Samsung/ARM64 hardware behaviour, TTS and microphone accuracy require physical-device verification.
- **Verified latest workspace source**: [107 Agent runtime gates, 11 guarded modal dismissals and five descriptor tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/52607340541), [41 integrated Chat gates and 13 fixture tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/52602894501), [19 native context gates](https://github.com/tahadeab-ai/silent-exec/actions/runs/52598170691). After the merge, [49 core instrumentation tests and six additional cases](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617317943) and [adaptive integration with native retry](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617317907) passed on the exact merged source `28d80ce`. Separate [real offline Qwen3.5-2B evidence](https://github.com/tahadeab-ai/silent-exec/actions/runs/52597302454) on merged Chat source `a3807c8` verified three exact English text/PDF/history answers including reopening after source deletion. Separately, [actual bundled Latin OCR](https://github.com/tahadeab-ai/silent-exec/actions/runs/52620327729) on exact merged source `28d80ce` recovered three locked fields from a synthetic image, reloaded local evidence from disk after deleting the original, preserved Chat isolation and remote-history exclusion, and correctly reported no text for a blank image. All five gates passed offline in a direct extraction/storage fixture, not an Android document-picker interaction or live model inference. The generic observer diagnostics in [#84](https://github.com/tahadeab-ai/silent-exec/pull/84) were verified against 27 ordered gates on [Android 14/API34](https://github.com/tahadeab-ai/silent-exec/actions/runs/52617632480) and the same 27 gates on [Android 12/API31](https://github.com/tahadeab-ai/silent-exec/actions/runs/52622833218), with redacted negative and positive read-only observation and service cleanup. API31 compatibility on x86_64 is not a Samsung One UI or physical ARM64 test. This does not establish Arabic image OCR, general answer accuracy, handset speed, microphone quality or real YouTube result.
- **APK & Native Build (`./gradlew assembleDebug`)**:
  - Verified in **Android CI** to compile cleanly (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`) and bundle `lib/arm64-v8a/libllama_jni.so`.

---

## 📜 Open-Source Attribution (MIT / Apache-2.0 Only)

| Component | License | Role in SilentExec v6.0 |
| :--- | :--- | :--- |
| [`ggml-org/llama.cpp`](https://github.com/ggml-org/llama.cpp) | MIT | On-device GGUF inference (`n_ctx=4096` agent mode) |
| [`google-ai-edge/LiteRT-LM`](https://github.com/google-ai-edge/LiteRT-LM) | Apache-2.0 | On-device `.litertlm` / `.task` text & vision runtime |
| [`RikkaApps/Shizuku-API`](https://github.com/RikkaApps/Shizuku-API) | MIT | Optional non-root `input` fallback on Android |
| [`TomRoush/PdfBox-Android`](https://github.com/TomRoush/PdfBox-Android) | Apache-2.0 | On-device PDF text extraction |
| `Qwen3.5` / `Qwen3` | Apache-2.0 | Recommended bilingual on-device models |
