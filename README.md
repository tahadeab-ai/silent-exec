# SilentExec

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Android CI](https://github.com/tahadeab-ai/silent-exec/actions/workflows/android-ci.yml/badge.svg?branch=main)](https://github.com/tahadeab-ai/silent-exec/actions/workflows/android-ci.yml)
[![Repository CI](https://github.com/tahadeab-ai/silent-exec/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/tahadeab-ai/silent-exec/actions/workflows/ci.yml)
[![Android release candidate v6.8.0 RC1](https://img.shields.io/badge/Android-v6.8.0--rc1-6D5BD0?style=flat-square&logo=android)](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.8.0-android-rc1)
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

[Ara-Reason-GRPO](https://github.com/tahadeab-ai/ara-reason-grpo) is an Apache-2.0 Arabic math reasoning model. Try the **live ZeroGPU Gradio demo** at [`tahadhiab/ara-reason-qwen3-1.7b-demo`](https://huggingface.co/spaces/tahadhiab/ara-reason-qwen3-1.7b-demo). The in-app download requires an Android build that includes the Ara-Reason catalog entry; the currently published APK does not include it. In a supported build, download the [1.11 GB Q4_K_M GGUF from Hugging Face](https://huggingface.co/tahadhiab/ara-reason-qwen3-1.7b-grpo) in **Models** and use it offline in **Chat** via llama.cpp. The catalog download verifies the exact byte length and the SHA-256 of the published GGUF. After verification, select **Load** on the model card; the download does not switch your active model. SilentExec's `ThinkStreamParser` renders the model's tagged steps in a collapsible card and shows the final answer separately. The catalog model and recognizable Ara-Reason GGUF filenames are Chat-only. The app does not identify arbitrarily renamed imports.

## Android screenshots

Actual **SilentExec Android v6.8.1 (versionCode 35)** UI on an offline Android 15 (API 35), x86_64 GitHub Actions debug emulator at 480 × 800. The gallery covers all six screens in Arabic/English and light/dark themes; twelve representative, unmodified captures are shown here.

| Home · English, light | Chat · Arabic, dark | Agent draft · English, dark |
| :---: | :---: | :---: |
| ![English light Chat home and starter cards](android-agent/docs/screenshots/v6.8.1/gallery-en-light-home.png) | ![Arabic dark Chat with clearly labeled illustrative messages](android-agent/docs/screenshots/v6.8.1/gallery-ar-dark-chat.png) | ![English dark Agent mode with a synthetic unsent draft and screen control off](android-agent/docs/screenshots/v6.8.1/gallery-en-dark-agent-draft.png) |
| **Home · Arabic, dark** | **Chat · English, light** | **Agent draft · Arabic, light** |
| ![Arabic RTL dark home](android-agent/docs/screenshots/v6.8.1/gallery-ar-dark-home.png) | ![English light Chat with illustrative messages](android-agent/docs/screenshots/v6.8.1/gallery-en-light-chat.png) | ![Arabic light idle Agent draft and screen control off](android-agent/docs/screenshots/v6.8.1/gallery-ar-light-agent-draft.png) |
| **Models · English, light** | **Settings · Arabic, light** | **Updates · English, light** |
| ![English model catalog with Local File Import and Ara-Reason Chat-only card](android-agent/docs/screenshots/v6.8.1/gallery-en-light-models.png) | ![Arabic settings with Agent mode, Safe mode and active model preset](android-agent/docs/screenshots/v6.8.1/gallery-ar-light-settings.png) | ![English update settings displaying v6.8.1 and opt-in automatic check off](android-agent/docs/screenshots/v6.8.1/gallery-en-light-ota.png) |
| **Models · Arabic, dark** | **Settings · English, dark** | **Updates · Arabic, dark** |
| ![Arabic dark model catalog and Ara-Reason Chat-only card](android-agent/docs/screenshots/v6.8.1/gallery-ar-dark-models.png) | ![English dark settings showing Agent and Safe mode controls](android-agent/docs/screenshots/v6.8.1/gallery-en-dark-settings.png) | ![Arabic dark update settings displaying v6.8.1 and opt-in automatic check off](android-agent/docs/screenshots/v6.8.1/gallery-ar-dark-ota.png) |

[Full 24-image gallery](android-agent/docs/screenshots/v6.8.1/) · [SHA-256 and capture provenance](android-agent/docs/screenshots/v6.8.1/manifest.json) · [Source commit](https://github.com/tahadeab-ai/silent-exec/commit/7b0a8b0d05aa1c1d2d50c67f146dd9795ff3f21c) · [Capture workflow](https://github.com/tahadeab-ai/silent-exec/actions/runs/51946364221).

The capture fixture uses synthetic, explicitly labeled chat content and an idle, unsent Agent draft. It performs no inference, device action, update download or installation. The images document the running debug UI, not a signed/released APK, physical-phone test, or model-performance result.

## Key capabilities

- **Unified Chat-First + Autonomous Agent UI (`ChatScreen`)**:
  - 3-tab OLED Obsidian (`#05070B`) + Electric Indigo (`#6366F1`) interface: **`Chat`** (with inline `Chat ↔ Agent` mode toggle), **`Models`**, and **`Settings`**.
  - Inline **Live Agent Mission Card** with real-time progress bar, step-by-step verification table, and expandable reasoning details.
  - Dismissible **Resume Interrupted Task** banner backed by `TaskStateStore`.
- **Verified Agent Execution (`AgentOrchestrator` + `AndroidActionExecutor`)**:
  - Closed-loop **`Observe → Plan → Act → Verify → Recover → Continue`** architecture with typed `ActionExecutionResult` (`Success`, `TargetNotFound`, `ExecutionFailed`, `VerificationFailed`, `Blocked`); outcomes can also remain unverified.
  - Enforces `ensureAgentContext4K()` (`n_ctx = 4096`) with automatic Chat `n_ctx` restoration, `TreeCompressor.compressForAgent()` (`<= 40` nodes), `PromptFormatter.buildCompactAgentPrompt()` (`<= 2400` chars), `maxTokens = 320`, `MAX_RECOVERY_RETRIES = 4` with rotating strategies + in-loop JSON repair, `SensitiveScreenGuard`, `ScreenJournal`, and event-driven `IdleWaiter` (`250ms` quiet settle, `1500ms` ceiling).
- **Multi-Runtime Inference**:
  - **Local GGUF (`llama.cpp` JNI)** with lazy on-demand loading (`"Loading model..."` pill).
  - **Google `LiteRT-LM`** (`.litertlm` / `.task`) for local text and multimodal vision.
  - **Cloud / LAN API** (OpenAI-compatible Gemini, Groq, OpenRouter, Ollama).
- **Smooth Streaming & Smart Scroll**:
  - `60ms` `TokenBatcher` cadence, incremental/memoized Markdown & KaTeX-style math rendering, and a `SmartScrollLatch` that never fights upward scrolling (with a floating `"↓"` Jump to latest button).
- **Full-Duplex Immersive Voice Mode (`VoiceController` + `VoiceModeOverlay`)**:
  - Live `Canvas` waveform orb driven by `SpeechRecognizer` amplitude, partial streaming transcripts, bilingual Arabic/English `TextToSpeech` auto-speak, markdown-stripped natural speech, Voice Settings sheet, and per-message **Read Aloud** buttons.
- **PDF & Vision Attachments + 8 Auto-Installed Skills (`SkillRegistry`)**:
  - Local PDF/document extraction and image OCR/vision routing.
  - Built-in skills (`math_evaluator`, `memory_notes`, `doc_analyst`, `vision_ocr`, `web_search`, `device_control`, etc.) callable from both Chat and Agent modes with inline `"Used Skill: ... ✓"` cards.
- **3-Tier Settings & 4-Metric Telemetry (`PerformanceMetrics`)**:
  - **`Simple`**, **`Advanced`**, and **`Developer`** tiers, tracking `appStartupMs`, `modelLoadMs`, `firstTokenMs`, and `agentStepMs` (observe/infer/act/verify) plus native heap & KV cache estimates.

---

## Installation

Download the signed `arm64-v8a` APK and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/tahadeab-ai/silent-exec/releases):

- **Latest stable:** [`v6.7.0-android`](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.7.0-android) — `silent-exec-android-arm64.apk` (`SHA-256: fed55aef369e14d510812c4ccf357a73f3d18644b4f88b31a9f089744662fb1a`)
- **Pre-release candidate:** [`v6.8.0-android-rc1`](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.8.0-android-rc1) — `silent-exec-android-arm64.apk` (`SHA-256: 95879f25405b09c329d9ea87ee9ceee948f0abc40a11c51cb55a82838897630a`)

Verify the SHA-256 checksum before installing (the development screenshots above are not an APK download):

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
4. To run supported **Agent** screen tasks, explicitly enable **Accessibility Service** (and optionally **Shizuku**) in Android Settings. Approve sensitive actions when prompted and use **Stop** to cancel at any time.
5. Microphone access is optional and separate, used only for voice drafts and Voice Mode.

---

## 🧪 Testing & Verification Scope

- **Automated JVM Unit & Acceptance Tests (`./gradlew testDebugUnitTest`)**:
  - Verified in GitHub Actions **Android CI** on every push, including [AgentAcceptanceSuiteTest.kt](android-agent/app/src/test/java/com/silentexec/android/AgentAcceptanceSuiteTest.kt) (9 end-to-end simulated scenarios), [V570ReliabilityAndOrchestratorTest.kt](android-agent/app/src/test/java/com/silentexec/android/V570ReliabilityAndOrchestratorTest.kt), [V580PerformanceAndScrollTest.kt](android-agent/app/src/test/java/com/silentexec/android/V580PerformanceAndScrollTest.kt), and [V590VoiceAndUiTest.kt](android-agent/app/src/test/java/com/silentexec/android/V590VoiceAndUiTest.kt).
  - *Note*: JVM tests use simulated UI trees and fake `UiActionDriver` / `ModelRuntimeEngine` implementations; real hardware AccessibilityService/TTS/GGUF JNI runtime behavior requires on-device testing on physical `arm64-v8a` Android hardware.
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
