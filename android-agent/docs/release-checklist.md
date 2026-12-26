# SilentExec Android release checklist

This checklist governs the Android APK only. Do not use a shared desktop release tag. The application ID is `com.silentexec.android`; the prior published stable baseline specifies version `6.7.0`, code `32`, and the published v6.8.0 RC1 uses code `34`, minimum API 26 and an ARM64 release build. The x86_64 debug APK is an isolated emulator fixture, not an upgrade.

## Evidence and upgrade compatibility

- [ARM64 build and JVM tests](https://github.com/tahadeab-ai/silent-exec/actions/runs/48627981780) ran at `6e9d429772456928c20c8fce4740ff4e1b69c7b2`.
- [Offline emulator launch](https://github.com/tahadeab-ai/silent-exec/actions/runs/48630868888) verified install, foreground activity and a labelled control at `d0071794f81b837649f2a149c7d12db3c1011b43`. That successor changes the emulator test only. Neither workflow verifies a signed candidate or real task acceptance.
- Use the previous public `v6.7.0-android` APK as the upgrade baseline. [The read-only GitHub job](https://github.com/tahadeab-ai/silent-exec/actions/runs/48636275002) confirmed the pinned APK hash, signature validation, package ID, version code 32, non-debuggable manifest and ARM64 llama JNI library. The overall job was red because it did not extract the certificate line from the tool output. Independently, read-only inspection of the same hash-pinned APK's v2 signing block found public certificate SHA-256 `440ee7e95d6a0d83ab05346261adf69c057c27561f60fed5b919edae8b38cd49`. The APK was not installed. This does not establish the signer of a new build.
- Require a reviewed candidate SHA, a higher version code, a non-debuggable ARM64 APK and the same package ID. Require successful [signature verification](https://developer.android.com/tools/apksigner) and a matching signer set from the verified baseline. A mismatch blocks distribution as an update. Compare release bytes and checksums before any publication.
- Separate verification from publication. The manual Android release workflow verifies signer continuity and fails if SDK tools are unavailable, but it is a publication workflow, not a preflight. Do not dispatch merely to check signing. The proposed Android source version is 6.8.1 (35); confirm the final exact source and approvals before creating a tag.
- Verify onboarding, approval and Stop flows, Android restricted-settings behavior, Arabic RTL, TalkBack and recovery on appropriate isolated fixtures before describing these behaviors as validated. Report startup/inference performance only if measured with a reproducible comparison.

## Manual release channels

The default manual `prerelease` channel requires a matching `vX.Y.Z-android-rcN` tag and is never designated latest. The `stable` channel requires a matching `vX.Y.Z-android` tag, typed exact tag confirmation, exact reviewed current main commit SHA, and the operator's explicit physical-device and redistribution/signing acceptance. This attestation is not a substitute for actual device evidence. Both channels require exact latest successful general CI, Android CI and core emulator checks on current main, an existing unmoved tag pointing at that commit, and a code strictly greater than the actual distributed public APK manifest version codes (including historical shared tags). Recheck the source census and actual signed artifact before distribution. If an RC has already been published at the proposed code, increment the code before a later stable release rather than silently issuing a different APK at the same code.

The workflow creates a new **draft** with the verified signed APK, checksum, verification report and `release.json`. It compares all four uploaded asset sizes and server-reported SHA-256 digests with local bytes before publication, and rechecks the release gates. A missing digest, mismatch, existing release, or other failure stops without overwriting/deleting an existing release or draft. If a draft or published release exists after a failed run, inspect it with the owner; do not automatically retry. Only explicit stable selects the repository's latest release, which is required by the in-app OTA endpoint. A future desktop/model release must not displace that stable Android latest channel. The PC and unified publisher `make_latest: false` metadata safeguard requires owner approval before enabling stable OTA. Immediately-before/after main/tag checks detect, but cannot atomically prevent, concurrent changes; a post-publication failure may leave a public release. Exact final gallery and phone acceptance remain separate from this workflow.

Before dispatching either Android channel, the release operator must reserve the proposed Android versionCode for this one release and confirm that no PC, unified, Android, manual, or other APK-bearing publication is queued or running. Keep all competing release publications and main/tag changes quiescent from the initial historical APK census through final promotion and verification; do not reuse the reserved code. The Android workflow's concurrency group does not serialize legacy publishers or manual API edits, and their latest opt-out does not prevent same-code APK publication. Historical tag names need not encode a version, but the public asset path must use a single safe ASCII tag segment (no slash, percent escape, traversal, query, or fragment); if an unsupported tag or asset is published, stop and review its identity without skipping it. The census is bounded to 64 APKs, 512 MiB per APK and 2 GiB total; if any bound is exceeded, stop and review the policy rather than skipping history. A last-moment publication race is not atomically preventable with the existing workflows. If one occurred, inspect all actual published APK manifest codes, tags, signatures and release metadata with the owner before further action. Do not overwrite, automatically roll back, or blindly retry; authorize a new reviewed release with a higher versionCode than every distributed APK to recover if needed.

## Read-only candidate verification

Run the preflight against an existing signed APK, with the official [APK Analyzer](https://developer.android.com/tools/apkanalyzer) and [APK Signer](https://developer.android.com/tools/apksigner) on the path (or supply paths explicitly):

```sh
python3 android-agent/tools/verify_release_apk.py /path/to/signed-candidate.apk
```

Success prints the checked application ID, version code, certificate fingerprint, native ABI and file SHA-256. This command does not sign, install, upload, or publish anything. It cannot attest source-commit provenance, UX, dependencies or redistribution rights; independently confirm those before publishing. Android CI checks the verifier policy with synthetic fixtures; the CI debug APK is not a signed candidate.

## Android package and rights inventory

| Item | Source or scope | Before redistribution |
| --- | --- | --- |
| SilentExec-owned code and resources | Repository MIT license; review adaptive launcher assets and bundled `assets/skills/builtin_skills.json` | Preserve the repository notice and confirm provenance of shipped assets. |
| Native llama.cpp and ggml | The Android CMake build links the libraries from [llama.cpp v1.1.1](https://github.com/ggml-org/llama.cpp/tree/v1.1.1) into the Android build. | Record the resolved upstream commit and include the corresponding notices in the distribution. |
| Android libraries and native dependencies | Gradle pulls Compose, Material, Shizuku, PDFBox Android, LiteRT-LM, ML Kit and transitives. | Resolve the exact release classpath and final package inventory; check upstream redistribution terms and required notices for each shipped component. |
| Model weights | The source tree does not establish rights to any separately downloaded model. Gradle dependencies can contribute packaged assets independently of this tree. | Inspect the final APK and sidecars. Do not redistribute model files without documented rights for the exact version. |

On the Android recovery branch, the regular Android CI run logs the resolved Gradle `releaseRuntimeClasspath` without signing, assembling, or uploading a release APK. Use that output for the exact source revision when reviewing dependency versions. The graph is not a package inventory, a model provenance record, or a license determination.

For a targeted recovery-branch run marked `[apk-inventory]`, Android CI also builds an unsigned release APK and logs the names and sizes of its native libraries and recognized model-file types. That APK is not uploaded or suitable for installation as an update. The inventory is preliminary, not redistribution clearance. See [verification guide](recovery-verification.md) for test requirements and known limits.

Reference package inventory: the hash-pinned public APK contains four ML Kit OCR `.tflite` files and eight ARM64 shared libraries. No `.gguf`, `.onnx`, or `.litertlm` entry was observed. The previous package is not evidence of rights for, or contents of, the candidate. Review the exact candidate and confirm the governing terms and notices for the OCR assets and native dependencies.

### Recovery candidate inventory

[Android CI run 49024986335](https://github.com/tahadeab-ai/silent-exec/actions/runs/49024986335) built and inspected an **unsigned** ARM64 release archive at `1ec6ce28bfae874783d9e9188c8e16cb7270f70a` without uploading it. The archive was 52,004,476 bytes. The inventory found:

- Eight ARM64 shared libraries: AndroidX graphics path, four llama.cpp/ggml libraries, the SilentExec llama JNI adapter, LiteRT-LM JNI, and the ML Kit OCR pipeline.
- Four bundled ML Kit OCR `.tflite` assets. No `.gguf`, `.onnx`, `.litertlm`, or `.task` entry was reported by the suffix-based scan. It does not exclude embedded resources or cover every asset type.

Start the notice review with the [tagged LiteRT-LM license](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.18.0/LICENSE), [PDFBox Android license and notices](https://github.com/TomRoush/PdfBox-Android/blob/master/LICENSE.txt), and the [Shizuku API license](https://github.com/RikkaApps/Shizuku-API/blob/master/LICENSE). Map each license and notice to the exact delivered artifact; a source-repository license alone does not cover every transitive library or data asset. Recheck the actual signed candidate before distribution.

### Google ML Kit OCR

The Android app declares `com.google.mlkit:text-recognition:16.0.1`. Google's [Android integration guide](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) describes bundling this library with the application. That integration is distinct from licensing the extracted OCR model files as independent downloads. The [ML Kit terms](https://developers.google.com/ml-kit/terms) cover the models as related software; do not distribute them separately or label them MIT. Verify the exact release dependency graph and notices; record the applicable terms for the shipped artifact before publication.
