# Cohere Nano Q8 frozen host CPU diagnostic preregistration

One bounded, disposable GitHub Actions Linux CPU run; no APK, Android wiring, deployment,
model publication, artifacts, training, selection changes or retries on failed accuracy.
No concurrent Chat model or task.

- Engine: [transcribe.cpp fcdf11ce](https://github.com/handy-computer/transcribe.cpp/tree/fcdf11ce393741db1bf7a84c9d3b6d74c6684866),
  MIT; vendored ggml/miniz/Silero MIT; CPU-only, four threads, no BLAS/OpenMP, GPU, remote backend.
- Model: [handy-computer/cohere-transcribe-2.0-nano-gguf e964315c](https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf/tree/e964315c3683c5c767418452ccce0819f455ac11),
  Q8_0 exactly 527,797,280 bytes, Apache-2.0 model card and base
  [CohereLabs/cohere-transcribe-2.0-nano f99c597](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano/tree/f99c59783033a47d6258fc658ed64b6e5be9c2de).
  HF file tree reports Git blob 031139b5e57cf1334a2af2b3043a45ff0b8e2e18.
  Verify this pointer's Git hash and strict SHA-256/size schema before downloading;
  independently verify complete downloaded bytes against SHA-256 encoded by the exact pointer.
- Dataset: [Google FLEURS](https://huggingface.co/datasets/google/fleurs/tree/70bb2e84b976b7e960aa89f1c648e09c59f894dd),
  CC BY 4.0; cite Conneau et al., FLEURS: Few-shot Learning Evaluation of
  Universal Representations of Speech (2022), [arXiv](https://arxiv.org/abs/2205.12446).
  Existing 24 validation rows (12 ar_eg, 12 en_us, 3-15s) and exact original byte/reference
  lock SHA-256 a17312db3028d727adf360c9386c56902e774ac4581eb3ca1b1392d2756ea8bf.
  Reuse original sample intake, canonical PCM16 and normalization (no letter folding).
  Fail closed on any missing changed row, asset, reference, or byte; no substitutes.
  Use the same full clips, not shorter clips selected after results.
- Eight non-speech cases: prior deterministic five-second silence, quiet white noise,
  moderate white noise, steady hum, once per explicit language, same generator seed/parameters
  from scripts/whisper_vad_locked_gate.py. Raw model output must be empty or whitespace only.
  Abort once on first frozen Arabic clip, duplicate excluded from positive accuracy.
- CPU only, fresh process and model per utterance; explicit language ar/en, verbatim style,
  no timestamps, no translation, no prompt, no VAD gate or post-hoc text filtering.
  Raw silence/noise qualification independently of app VAD.

Prior matched Small Q5_1 [run 51562598327](https://github.com/tahadeab-ai/silent-exec/actions/runs/51562598327):
Arabic WER 54/214=25.23%, CER 76/1055=7.20%, exact normalized text 0/12, median cold RTF .6912;
English WER 11/203=5.42%, CER 18/963=1.87%, exact 8/12, median cold RTF 1.0523;
both raw silence outputs nonempty, max positive RSS 354408 KiB. FLEURS read sentences measure
exact normalized transcript, not intent or command execution. No dialect or Samsung claim.

## Qualification gates (all required; frozen before execution)

- Arabic WER <=18%, CER <=6.5%, exact >=2/12.
- English WER <=5.5%, CER <=3%, exact >=8/12.
- 24/24 nonempty transcripts and no truncation/model failure.
- All 8 non-speech cases raw blank (no hallucinated words).
- Abort callback at 100 ms after start, native aborted status+flag, actual callback, return
  <=5 seconds after deadline, no partial text returned by wrapper.
- <=1.2 GiB peak RSS, <=1.0 median cold RTF each language, <=600 seconds total
  wall decode budget, <=60 seconds per process, 3 GiB RLIMIT_AS, 25-minute job timeout.
- Inference in unprivileged separate net namespace with no usable interface/routes.
  Model/data temporary private runner directory removed on exit; no transcripts, recordings,
  speaker attributes, private paths, signed URLs or model files in logs/artifacts.
- Report every metric and gate; failure means do not qualify, not tune/retry.
  Host CPU results do not establish app usability, actual phone resources or native Android
  dual-library/runtime behavior.
