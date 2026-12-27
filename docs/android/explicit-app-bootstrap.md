# Explicit app identity bootstrap (prospective, not wired)

The current Android agent deliberately excludes SilentExec's own UI from model
planning. The existing typed routes for Settings, WhatsApp and YouTube remain
unchanged. A generic host-origin task cannot be made safe by accepting an empty
observation or by choosing a non-active window. The generic app executor also
has historical first-match label fallback and search-argument handling; neither
behavior is an appropriate authorization boundary for a new host-origin launch.

`ExplicitAppIdentitySelector` is a pure prerequisite, not a product feature.
It accepts synthetic or future locally gathered launcher rows and returns only
an identity proposal or a bounded reason. The selector performs no Android queries,
inference, network access, logging, persistence or launch. The separate
prospective `LocalLauncherLookup` adapter constructs a bounded local query only
after the pure request preflight and an explicit caller-supplied local lookup
approval. Neither has any production caller or launch capability. The existing manifest
already declares broad package visibility; this design adds no permission and
must query only authorized, current-profile `ACTION_MAIN + CATEGORY_LAUNCHER`
activities. A missing, incomplete or over-limit snapshot is not
evidence of a unique app. Do not serialize candidate rows into prompts, traces,
analytics, LAN/cloud requests or persisted inventory.

## Local Android lookup prerequisite

The proposed platform adapter is intentionally unavailable below API 30 because
the public `ResolveInfo.isCrossProfileIntentForwarderActivity()` check starts at
API 30. This does not change minSdk or existing routes. On API 30 and later it
requires the app context UID to be this process UID, the context user handle to
match the process user, and the device/user to be unlocked. It uses
`queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER, GET_RESOLVED_FILTER)`,
not installed-app enumeration, MATCH_ALL, archived/uninstalled,
disabled-until-used, another user/profile or a launch intent. For a valid exact package request the initial query is also restricted to that
package using the same pure parser; it never reads unrelated launcher labels or
falls back to an all-launcher query. The result is only the authorized visible
launcher result set, not proof of every installed app.
Returned rows are bounded before label loading; a missing filter/action/category,
unexpected current-profile package scope, malformed metadata, changed UID,
missing exact component, query or permission error returns unavailable rather
than a truncated set. Current-profile identity uses
`UserHandle.getUserHandleForUid(applicationInfo.uid)` and explicit forwarder
rejection, before loading labels. Noninstalled and instant-app rows are excluded.
The actual resolved package is independently checked with
`PackageManager.isInstantApp(packageName)` before its label is loaded;
`ResolveInfo.isInstantAppAvailable` alone describes an intent alternative rather
than the resolved package's installed instant-app state. A true intent-level
alternative makes the entire lookup unavailable, rather than dropping a
potentially ordinary matching row and creating false uniqueness. Unknown/error
remains unavailable.

The adapter re-reads each exact `ComponentName` via `getActivityInfo`, checks
both application/activity enabled state and settings overrides, export and
permission-requirement state, suspension state and current user. Unavailable
local rows that the normal query still returns are retained as ambiguity
evidence, not candidates. It obtains the component label only locally.
Metadata rows and results are not launch authority or trusted user consent.
The result is redacted by default and contains no full inventory. The synthetic
source seam tests the lookup gate, row mapping, errors/limits and exact
package-scoped requery. These tests do not simulate Android API correctness.

The requery checks a selected exact identity against a fresh package-scoped
launcher result and component metadata; it is not an install/signing identity,
a time-of-check/time-of-use guarantee, or a proof of human consent. A future
caller must bind the actual selected app identity to the originating fresh
request and user review, and detect installation/package changes before
dispatch. For an automatically suggested unique label, re-resolve the full
explicit request when needed or require an explicit identity choice; the
package-scoped requery alone cannot detect newly introduced duplicate labels.
No app can launch through this adapter.

## Admission for a future integration

- Limit the initial integration to fresh, user-sent, Offline Interactive requests
  with Fast Path enabled. Preserve the opt-out, DRY_RUN and existing known typed
  routes. The complete user phrase must be an explicit launch with a whole app
  label or an exact package identity, never a model-inferred app name or
  automatically decomposed compound goal.
- Exact package spelling is case-sensitive and cannot fall back to a label.
  Label matching is conservative NFC normalization, case normalization and space
  normalization, not substring, fuzzy match, alias inference or transliteration.
  Unsupported label syntax, duplicate labels, multiple launcher components,
  conflicting metadata and profile variants require user selection or manual
  handoff. Show the exact label and package in an ephemeral local picker; treat
  labels as untrusted text. Unique proposal identity is not authorization.
- Reject SilentExec itself, disabled/suspended/non-exported activity and app
  rows, non-launcher/non-current-profile entries, malformed identifiers and
  permission-requiring components. Requery the exact component immediately before
  dispatch and refuse if changed. No arbitrary Intent data, extras, search,
  deep links, shell, privileged activity or fuzzy fallback.
- Bind one selected component to the originating conversation, draft and fresh
  user Send/confirmation. Check live service, actual resumed/focused host,
  strictly observed active app/window and sensitive-screen guard before dispatch.
  The existing non-self observer's inactive-window fallback is unsuitable.
  Preserve existing safety/consent, checkpoint ownership, Stop and exactly-one
  admission. A Cancel after Android accepted a start may be uncertain; retain a
  review-only checkpoint, do not replay. Verify only the exact active target
  package through the strict identity-only postcondition, and never claim
  anything beyond app visibility.
- Compound requests are explicitly outside this prerequisite. A future
  continuation needs the user's original remaining goal and a fresh, safe
  observation of the selected foreground app/window with no inactive fallback.
  Do not treat successful launch as completion of a search, playback, message or
  other in-app operation. Stop at unsafe/unknown or changed app identity rather
  than blindly retrying. Cross-app navigation needs a separately reviewed
  authorization and verification contract.

## Required future acceptance

Pure selector tests cover exact EN/AR labels and package IDs, duplicate and conflicting
candidate rows, known-route priority, unavailable/malformed components, opt-out,
remote/preview/resume exclusions and compound/hostile syntax. The adapter seam additionally verifies no query for ineligible requests or
missing local approval, foreign/forwarder exclusion, unavailable and conflicting
metadata, bounded scope and exact-component requery. They use only synthetic
rows and do not verify Android package queries or device behavior.

Before any real wiring, use isolated offline emulator fixtures with two distinct
synthetic packages sharing a label, one unavailable component and an actual
SilentExec foreground. Verify the real picker and draft, explicit choice,
immutable component revalidation, no wrong or repeated launch, no model work
before a verified safe target, Stop/permission-loss/sensitive-screen handling,
checkpoints and failure/partial statuses. Verify actual package visibility with
the separate strict active-window identity. Preserve no-inventory-transfer and
no-auto-execution guarantees. A subsequent compound fixture must prove actual
actions and postconditions in the selected app; real Samsung behavior cannot be
claimed from emulator fixtures alone.

Relevant official Android API semantics:
- [Intent filters and launcher activities](https://developer.android.com/guide/components/intents-filters)
- [Declare package visibility needs](https://developer.android.com/training/package-visibility/declaring)
- [ActivityInfo](https://developer.android.com/reference/android/content/pm/ActivityInfo)
- [ResolveInfo cross-profile forwarder (API 30)](https://developer.android.com/reference/android/content/pm/ResolveInfo#isCrossProfileIntentForwarderActivity())
- [UserHandle](https://developer.android.com/reference/android/os/UserHandle#getUserHandleForUid(int))
- [PackageManager](https://developer.android.com/reference/android/content/pm/PackageManager)
