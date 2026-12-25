# Stable Android OTA channel

This updater is an explicit Settings action, not an Agent tool. It requests the fixed
`https://github.com/tahadeab-ai/silent-exec/releases/latest/download/release.json`
endpoint. A missing eligible stable manifest or a latest non-Android/RC release is not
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
Unknown-source permission is not bypassed: the user must manually enable the OS
setting if desired. Activity destruction cancels work; no background installer opens.

The existing manual Android publication workflow creates only a prerelease after
its exact main-revision CI and signed artifact gates, and now generates the manifest
from the actual verified artifact. It does not promote a prerelease to stable or
overwrite an existing release. Stable publication is a separate authorized operation
after device acceptance and required review: publish a stable Android tag/release
with this manifest and designate it as the repository latest release. A future desktop
or model release must not supersede this stable channel. Until that gate, the app
may have no eligible OTA update. The final APK is not proven by debug CI alone.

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
