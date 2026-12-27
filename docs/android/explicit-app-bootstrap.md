# Explicit app identity bootstrap (prospective integration)

SilentExec deliberately excludes its own UI from generic model planning. The
existing typed routes for Settings, WhatsApp and YouTube remain unchanged. A
host-origin task cannot be made safe by accepting an empty observation, choosing
an inactive window, or using the historical generic executor's first-match label
fallback. This prospective Android source introduces a narrowly bounded,
explicit app-launch route instead. It has not been issued in an APK or accepted
on a physical device.

## Scope and local lookup

- A fresh, user-sent composer request must be Offline, Interactive and have Fast
  Path enabled. The entire English or Arabic phrase must explicitly ask to open
  one app by its whole label or exact package name. Existing known typed phrases
  retain priority. There is no model-generated label, fuzzy substring,
  transliteration, intent decomposition, search, playback or cross-app
  continuation. DRY_RUN, remote modes, resumed tasks and compound requests are
  outside the new route.
- Exact package spelling is case-sensitive and cannot fall back to a label.
  Label matching uses conservative NFC, case and space normalization. Malformed
  dotted tokens, unsupported syntax, conflicting metadata, multiple launcher
  components and duplicate labels cannot become a unique automatic choice.
  Ambiguity or unavailability requires manual handoff; the finite grammar does
  not establish trust in arbitrary launcher labels.
- The local lookup runs only after the request and user-authorized lookup gate.
  On API 30 and later, it requires this process UID's actual current user, an
  unlocked device/user, and normal `ACTION_MAIN + CATEGORY_LAUNCHER` results
  with `GET_RESOLVED_FILTER`. An exact package request scopes the initial query
  to that package; an exact label lookup examines only the bounded visible
  launcher result set, not an installed-app enumeration. There is no MATCH_ALL,
  other-user query, archived/uninstalled or disabled-until-used lookup.
- The result set is only what the platform makes visible. A missing/incomplete
  filter, unexpected scope or UID, excessive rows or platform/permission error
  fails closed. Cross-profile forwarders, foreign-profile and uninstalled rows
  are excluded before labels are loaded. An indicated instant-app intent
  alternative makes the lookup unavailable; actual instant packages are checked
  independently. The current manifest already declares package visibility; the
  route adds no new permission.
- The selected component must remain a current-profile, installed, enabled,
  exported launcher activity without a permission requirement or suspension.
  SilentExec itself is not a candidate. Exact component and application
  metadata are re-read. Unavailable matching local rows returned by the normal
  query remain ambiguity evidence, not launch candidates.

## Ephemeral review and one-shot admission

Only one exact eligible identity can be proposed. The local confirmation
presents its reviewed label and package/component identity for explicit user
approval. Treat labels as untrusted text; a unique match is not consent. No
full app inventory, icon list, label list, goal or candidate metadata is
transferred to inference, LAN/cloud services, analytics or logs.

The ephemeral confirmation is tied to the fresh draft, originating conversation,
current Activity/owner and runtime configuration. A relevant draft or settings
change, loss of focus/ownership before admission, cancellation or lifecycle
replacement invalidates the choice. It cannot send a modified draft or
automatically execute a command after a setting change. The reviewed
installation/component stamp includes signer metadata and install/version
identity; exact local identity and eligibility are revalidated before a
confirmed launch. Neither the stamp nor the selection is a general-purpose
authorization for another component or a later request.

The one-shot route requires the live screen-control service and the strict
safe active host observation, not the generic observer's inactive-window
fallback. The foreground, consent, settings, sensitive-screen guard and
SafetyGate are rechecked at the final admission boundary. An explicit
confirmation never overrides a SafetyGate block. The driver re-resolves the
exact selected launcher component before the single start request; it uses no
arbitrary Intent data/extras, deep links, search, shell, privileged activity,
browser or alternative component. The platform call occurs outside the
checkpoint/Stop ownership lock. No retry or generic model fallback follows
a rejected, unavailable or uncertain explicit launch.

Before final admission the route durably saves a single model-free,
review-only record in the versioned local checkpoint slot using the exact
empty-slot and ownership fences. This contains a fixed redacted review marker
and opaque checkpoint identity, not the user's original goal, chosen app
label/package, signer data, screen contents or conversation. An occupied,
unreadable or uncertain slot is not overwritten. The review marker is not an
actionable composer goal. An interrupted record cannot be resumed automatically
or manually replayed into the model/typed routes; the older local-slot reader
also cannot route the reserved marker. Data-preserving downgrade recovery is not
supported.

A proved clean pre-admission stop can retire only its own record. Android start
acknowledgement alone is not success. If a start may have been admitted and the
call fails, returns an unknown result, the task is stopped, or the foreground
cannot be independently verified, the record remains review-only. Check the
phone and explicitly review or dismiss the saved task rather than retrying it.
After a normal app transition, the host's expected focus loss does not itself
invalidate an already admitted start. Only independent strict active-package
verification of the exact selected package can produce `APP_VISIBLE`; this
does not establish an in-app action or completion of a compound request. A
verified outcome retires only the exact owned record, subject to cleanup
acknowledgement and Stop.

## Limits and required acceptance

The integration is prospective. API 26–29 cannot use this new lookup because
the public cross-profile-forwarder check begins at API 30; existing app
minimum SDK and known routes are unchanged. Platform visibility and a
reviewed stamp are not an exhaustive installed-app inventory, an atomic
installation identity guarantee, or protection against every OS
time-of-check/time-of-use race. A package may change between revalidation and
start, or Android may accept a start without making the app visible. There
is no claim that this opens every installed app, searches for media or people,
plays a video, or completes an arbitrary phone task.

The intended tests use only isolated offline synthetic fixtures. The planned
matrix includes two distinct owned launcher packages sharing a label, an
unavailable component, first launch from the actual SilentExec foreground,
exact local confirmation, draft and owner invalidation, component/install
changes, Stop and service-loss boundaries, protected or unavailable windows,
one actual exact start with independent fixture counters and active-package
proof, clean/uncertain checkpoint custody, and no model work, network or
inventory transfer. The one-shot result must remain `APP_VISIBLE` only and
older review-only checkpoints cannot replay. Pure and synthetic tests are not
evidence of real Android package-query behavior, and neither emulator nor
physical Samsung acceptance is claimed for this prospective integration.

A later compound-task feature would require separately authorized, fresh safe
foreground observation and independently verified in-app actions and
postconditions. It is outside this route.

Relevant official Android API semantics:
- [Intent filters and launcher activities](https://developer.android.com/guide/components/intents-filters)
- [Declare package visibility needs](https://developer.android.com/training/package-visibility/declaring)
- [ActivityInfo](https://developer.android.com/reference/android/content/pm/ActivityInfo)
- [ResolveInfo cross-profile forwarder (API 30)](https://developer.android.com/reference/android/content/pm/ResolveInfo#isCrossProfileIntentForwarderActivity())
- [UserHandle](https://developer.android.com/reference/android/os/UserHandle#getUserHandleForUid(int))
- [PackageManager](https://developer.android.com/reference/android/content/pm/PackageManager)
