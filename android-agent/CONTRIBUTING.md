# Contributing to SilentExec Android

Keep recovery changes in the Android module and its CI workflows. Desktop code, installers and releases are out of scope.

- Open a focused change that describes the symptom and expected behavior. Record the starting commit and preserve unrelated work.
- For behavior changes, add a regression check. For UI changes, exercise English LTR and Arabic RTL, including a larger text size where applicable. Cite the actual run or attach a screenshot from an isolated synthetic fixture.
- Record the exact commit, Android API, ABI, test cases, expected versus observed behavior, and anything not tested.
- Do not use personal accounts or real messages, disclose credentials or personal data, or grant Accessibility in shared automation. A synthetic test or debug build is not a physical-device, live-model, or signed-release result.
- Respect dependency and asset attribution. Do not publish an APK until the [release checklist](docs/release-checklist.md) passes.

For a suspected security issue, avoid public issues with sensitive details. Use a private reporting channel agreed with the maintainer; send only necessary, sanitized information.
