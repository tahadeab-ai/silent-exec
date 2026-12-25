SilentExec Android 6.7.1 — third-party notices

This file identifies selected bundled Android components and their notices.
It does not relicense third-party code, resources, SDKs, or models as MIT.

- SilentExec original work: MIT. See SilentExec-LICENSE.txt.
- llama.cpp and ggml: MIT. Native inference is built from llama.cpp v1.1.1
  (1579b02545274244eb159d204218d8dfab37baf0). See llama.cpp-LICENSE.txt.
  Source: https://github.com/ggml-org/llama.cpp/tree/1579b02545274244eb159d204218d8dfab37baf0
- Experimental Whisper native library: MIT. Separate hidden-symbol static
  ggml/whisper.cpp build from 2eeeba56e9edd762b4b38467bab96c2517163158.
  See Whisper.cpp-LICENSE.txt. No ASR model weights are bundled or auto-downloaded.
  Source: https://github.com/ggml-org/whisper.cpp/tree/2eeeba56e9edd762b4b38467bab96c2517163158
  Optional pinned future Small/VAD artifacts have MIT upstream terms; see
  OpenAI-Whisper-LICENSE.txt and Silero-VAD-LICENSE.txt for their notices.
  Sources: https://github.com/openai/whisper/tree/v20250625
           https://github.com/snakers4/silero-vad/tree/v5.1.2
- PDFBox Android 2.0.27.0: Apache 2.0 and bundled third-party terms. The full
  upstream LICENSE and NOTICE are included, including Adobe Font Metrics and
  CMap terms. See PDFBox-Android-LICENSE.txt and PDFBox-Android-NOTICE.txt.
  Source: https://github.com/TomRoush/PdfBox-Android/tree/v2.0.27.0
- LiteRT-LM Android 0.18.0: see LiteRT-LM-LICENSE.txt from the tagged upstream.
  Source: https://github.com/google-ai-edge/LiteRT-LM/tree/v0.18.0
- Shizuku API and provider 13.1.5: Maven artifact metadata declares MIT.
  See Shizuku-API-LICENSE.txt from the SDK upstream, not the separate Shizuku app.
  Metadata: https://central.sonatype.com/artifact/dev.rikka.shizuku/api/13.1.5
  Metadata: https://central.sonatype.com/artifact/dev.rikka.shizuku/provider/13.1.5
- OpenPhoneUse: MIT reference/attribution. See OpenPhoneUse-LICENSE.txt.
  Source: https://github.com/joungminsung/OpenPhoneUse
- Google ML Kit text recognition 16.0.1: the OCR assets matched the bundled
  Android SDK artifact byte for byte. They are not licensed here as standalone
  downloads, and no other language-model weights are distributed by this notice.
  SDK terms: https://developers.google.com/ml-kit/terms
  Bundled SDK integration: https://developers.google.com/ml-kit/vision/text-recognition/v2/android

Refer to the upstream components and packaging review for any additional
notices and conditions applicable to transitive dependencies.
