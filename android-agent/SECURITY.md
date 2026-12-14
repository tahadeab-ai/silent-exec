# SilentExec Android security policy

## Report a vulnerability privately

Please report Android vulnerabilities privately. If GitHub shows **Report a vulnerability** in this repository's Security tab, use that form. Otherwise, ask the maintainer for a private reporting channel without disclosing the vulnerable behavior publicly. Do not open a public issue with sensitive details.

Include the Android version, app version or exact source commit, affected component, expected versus observed behavior, and a redacted description of the impact. Use synthetic data and an isolated, authorized environment only. Do not attach keys, personal files, unredacted screen captures, chat histories, or signing material.

## Scope and trust boundaries

This policy covers the Kotlin/Compose Android application, including Chat, Agent, Accessibility Service, optional overlay and voice, attachment processing, configured inference providers, native inference, and Android APK integrity. Desktop is not part of this recovery.

Screen content, attachments, tool responses, and model outputs are untrusted data. They may inform a proposed action but must not authorize one. Chat must remain usable without screen-control permission. See [permissions and privacy](docs/recovery-verification.md#permissions-and-privacy) for local history, backup rules, and provider exposure.

## Security requirements

- Treat unsupported or unclassified actions as denied. Android currently blocks `wait` and `web_fetch`; an enclosing batch must not change that decision.
- Validate a complete batch before dispatch, reject nested batches, and keep sensitive actions subject to explicit confirmation. Missing, denied, or expired approval must not become permission to act.
- Bind screen-driven actions to the observation used to plan them. If the visible target changes, observe and plan again rather than reusing an old element identifier.
- Provide a visible Stop control. Cancellation must stop further dispatch at checked boundaries; it cannot undo an action already handed to Android.
- Keep credentials, private screen content, and personal attachment payloads out of user-facing diagnostics, public reports, and release artifacts.
- Keep build verification separate from publication. Verify source commit, application ID, signer continuity, native libraries, and checksums against the [Android release checklist](docs/release-checklist.md).

Reports involving missing consent, unauthorized action or data transfer, unsafe attachment handling, exposed credentials, or broken APK verification are in scope. These requirements describe what should hold; consult the [acceptance evidence](docs/acceptance-evidence.md) for what has actually been tested.
