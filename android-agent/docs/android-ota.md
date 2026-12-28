# Stable Android OTA channel

This updater is a Settings action, not an Agent tool. Optional auto discovery is off by default; when enabled, the foreground app checks at most once per 24 hours on validated, unmetered Wi-Fi only. Manual checking remains available; discovery never downloads or opens the installer. No background schedule or new permission is used. It requests the fixed
`https://github.com/tahadeab-ai/silent-exec/releases/latest/download/release.json`
endpoint. Automatic requests start only after actual lifecycle RESUMED, pause on ON_PAUSE, and bind every redirect connection to the admitted validated unmetered Wi-Fi network. Unmetered-only APK downloads bind each hop to the admitted network; a changed or unavailable network stops the operation. A missing eligible stable manifest or a latest non-Android/RC release is not
an update offer. HTTPS and redirect destinations are restricted to the same tagged
GitHub repository asset and the GitHub release asset CDN. Metadata and APK sizes are
bounded; the APK URL must match the derived tagged release path exactly.

The release manifest records schemaVersion, applicationId, tag, apkFilename,
versionCode, versionName, apkUrl, sha256, sizeBytes, signerSha256, and a bounded plain
text changelog. The Android client rejects malformed metadata, wrong identity or
signer, non-increasing version codes, mismatched file length/hash and unverifiable
package archives. It compares the installed app's exact current signer with the
pinned existing release signer and the candidate archive signer. Android's installer
performs its own signature/update validation. There is no unattended installation.

Download requires explicit user confirmation, with a separate metered-network warning;
an unmetered-only transfer stops if the network becomes metered. Cancellation stops
and discards the private partial file; the user must recheck and start a fresh transfer.
A validated file is atomically staged under the existing private update cache. The
separate Install action re-verifies it before a single Android installer handoff.
Installer selection is restricted to a unique enabled, exported system Activity in the known AOSP/Google package installer. Unknown OEM handlers (including unverified Samsung variants) fail closed until device compatibility is established. Unknown-source permission is not bypassed: the user must manually enable the OS
setting if desired. Activity destruction cancels the active operation, while the application-context process owner retains a verified Ready file across recreation. Exact staged files are tracked before atomic publication; cancellation cleans even after IO completion. Dangling or other symlink paths are not silently removed or reported as cleaned. A cleanup failure is explicit and blocks further downloads until retried. A protected handoff filename is established before sharing a URI. Potential installer-owned files are preserved, reused only after re-verification, and on a new process cleaned only after proving the signed obsolete version is already installed. Local-only maintenance is requested on the first eligible foreground even when automatic discovery is disabled or the device is offline; if deferred or interrupted it remains eligible for a later foreground or update check. It uses the same serialized cache operation and does not download or touch Downloads or model files. The three-file cap remains; unknown or unconfirmed protected files remain intact and can cause an explicit cache-limit message. No background installer opens.

The manual Android publication workflow defaults to prerelease (matching RC tag,
never latest). Stable publication is separately selected by an authorized operator
with the matching non-RC tag, exact reviewed current main SHA, typed tag confirmation
and explicit device/redistribution acceptance. Both channels require exact main CI,
a newer versionCode than the actual distributed public APK archives, and verified signed artifact
metadata. A new draft holds the APK, checksum, verification report and release.json;
all uploaded asset sizes and SHA-256 digests must match before publishing. No release
or draft is overwritten. Only the stable channel sets the repository latest release.
A future desktop or model release must not supersede this stable channel. Repository-wide latest selection is shared: the PC and unified release publishers must explicitly set `make_latest: false` before stable Android promotion. Do not modify those publishers without owner approval. Historical public APKs are checked by bounded HTTPS downloads and Android manifest inspection; tags alone do not prove distributed versions. A second census must match the first, or publication stops. Main/tag are checked immediately before and after promotion, but GitHub does not offer an atomic ref/release transaction; if a post-publication check fails, the release may already be public and requires owner inspection. Until
the stable gate is fulfilled, the app may have no eligible OTA update. The final
APK is not proven by debug CI alone; see [release checklist](release-checklist.md).

## Verification still required

- JVM: exact schema/URL, invalid redirect, malformed/oversize metadata, wrong package,
  signer and version, cancellation/overflow, corrupt bytes, exact file hash.
- Disposable emulator: exercise a bounded test transport against synthetic assets,
  real Android archive parsing against a signed debug APK (must be rejected by the
  production identity gate), cancellation during streaming, cache promotion only
  after validation, metered consent and rejection, no installer before explicit
  Install and OS authorization, Arabic/English state transitions, lifecycle teardown.
- Signed release: existing signer continuity, exact package/ABI/version/hash/size and
  sidecar match, stable endpoint redirect and installation over the previous release
  on a physical Android device without uninstalling. Obtain current approval first.
