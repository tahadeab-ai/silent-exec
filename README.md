# SilentExec v6.3.0 (Android-First Edition)

[![CI](https://github.com/tahadeab-ai/silent-exec/actions/workflows/ci.yml/badge.svg)](https://github.com/tahadeab-ai/silent-exec/actions/workflows/ci.yml)
[![Android CI](https://github.com/tahadeab-ai/silent-exec/actions/workflows/android-ci.yml/badge.svg)](https://github.com/tahadeab-ai/silent-exec/actions/workflows/android-ci.yml)
[![Android Release](https://img.shields.io/badge/Android_Release-v6.3.0--android-indigo.svg)](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.3.0-android)
[![PC Release (Frozen)](https://img.shields.io/badge/PC_Release_(Frozen)-v5.0.0-slate.svg)](https://github.com/tahadeab-ai/silent-exec/releases/tag/v5.0.0)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**SilentExec v6.3.0** is an **Android-First**, bilingual (Arabic RTL & English LTR) on-device AI assistant and autonomous GUI execution agent (`arm64-v8a`), combining a unified **Chat-First** interface, **Verified Device Automation**, **Full-Duplex Voice Mode**, and **Multi-Runtime Local + Cloud Inference**.

> [!NOTE]
> The Windows/Linux Desktop client (`v5.0.0`) is frozen; all active development and releases (`v5.7.0` → `v6.3.0`) target `android-agent/`.

---

## ✨ Key Capabilities in v6.3.0

- **Unified Chat-First + Autonomous Agent UI (`ChatScreen`)**:
  - 3-tab OLED Obsidian (`#05070B`) + Electric Indigo (`#6366F1`) interface: **`Chat`** (with inline `Chat ↔ Agent` mode toggle), **`Models`**, and **`Settings`**.
  - Inline **Live Agent Mission Card** with real-time progress bar, step-by-step verification table, and expandable reasoning details.
  - Dismissible **Resume Interrupted Task** banner backed by `TaskStateStore`.
- **Verified Agent Execution (`AgentOrchestrator` + `AndroidActionExecutor`)**:
  - Closed-loop **`Observe → Plan → Act → Verify → Recover → Continue`** architecture with typed `ActionExecutionResult` (`Success`, `TargetNotFound`, `ExecutionFailed`, `VerificationFailed`, `Blocked`) — zero false-success reporting.
  - Enforces `ensureAgentContext4K()` (`n_ctx = 4096`) with automatic Chat `n_ctx` restoration, `TreeCompressor.compressForAgent()` (`<= 40` nodes), `PromptFormatter.buildCompactAgentPrompt()` (`<= 2400` chars), `maxTokens = 320`, `MAX_RECOVERY_RETRIES = 4` with rotating strategies + in-loop JSON repair, `SensitiveScreenGuard`, `ScreenJournal`, and event-driven `IdleWaiter` (`250ms` quiet settle, `1500ms` ceiling).
- **Multi-Runtime Inference**:
  - **Local GGUF (`llama.cpp` JNI)** with lazy on-demand loading (`"Loading model..."` pill) so cold startup stays instant.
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

## ⚡ Quick Start (Android `arm64-v8a`)

1. Download the APK from [**`v6.3.0-android`**](https://github.com/tahadeab-ai/silent-exec/releases/tag/v6.3.0-android).
2. In the **Models** tab, download a local GGUF/LiteRT-LM model (e.g., `Qwen3.5-2B-Q4_K_M.gguf`) or configure a Cloud/LAN endpoint.
3. Grant **Accessibility Service** (and optionally **Shizuku** / **Microphone**) in **Settings → Simple → Permissions**.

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
