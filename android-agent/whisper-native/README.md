# Offline voice scaffold (not activated)

Reconciles independent artifact admission, private atomic asset store, bounded PCM capture, recorder/foreground gates and the isolated ARM64 native library from [b0ca36e](https://github.com/tahadeab-ai/silent-exec/commit/b0ca36e3680bde3913130a1aa4e5fec095671989). No normal app dependency, decoder entry, microphone access, model download, settings activation, or APK release is introduced. Current UI continues to report unavailable platform recognition truthfully. The explicitly selected standalone AAR is for build/symbol verification only; no runtime quality claims.

- Engine: whisper.cpp revision 2eeeba56e9edd762b4b38467bab96c2517163158, source archive SHA-256 089b898aa83b24a8321e0fd554eeb0967fb03dd687e27f6374c72d3363b5b429.
- Multilingual Small Q5_1: ggerganov/whisper.cpp revision fb5ed9369c26eaf08392504d8446da431e0fffb9, 190085487 bytes, SHA-256 ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb.
- Silero v5.1.2 VAD: ggml-org/whisper-vad revision 9ffd54a1e1ee413ddf265af9913beaf518d1639b, 885098 bytes, SHA-256 29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf.
- See source links and licensing in VoiceArtifactAdmission.kt and module notices (MIT). No weight files are bundled or fetched by this build.

The tested native boundary admits only 2.56 seconds PCM, audio_ctx 128 and 16 tokens; not a production transcriber. Do not couple it to UI without selective reconciliation of the prior exclusive runtime transition, foreground ownership and short-draft transaction against the final crash fix, exact native acceptance with VAD and cancellation, bilingual quality/latency on independent speech and device RAM/thermal measurements. Never silently substitute cloud recognition or auto-send text. The model remains unavailable until explicit acquisition, verification and resource admission are implemented.
