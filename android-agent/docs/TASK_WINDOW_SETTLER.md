# Task-scoped accessibility settling

Status: **narrow v6.9 candidate, integrated in one deterministic search
transition only**. This source composition combines independently tested native
capability admission and scoped search-click settling on the latest Android
stability base. The combined candidate still needs its own CI and emulator
verification; it is not a published release or a physical-device performance claim.

The existing service records a global wall-clock timestamp for window
state/content events. The ordinary `IdleWaiter` uses that timestamp and bounded
polling; ordinary UI commands retain that behavior. The explicit local,
offline/Fast Path WhatsApp search click uses a separate task-scoped route.
Launches, final typing, dry-run, generic/model-mediated actions, desktop and
model/JSON configuration do not use the scoped executor.

## Scoped search-click contract

1. One explicit task owns an opaque service-local lease. A click may arm a
   step only for the independently observed active package/window/orientation.
   The scoped executor independently checks the existing SafetyGate,
   confirmation and live ownership before dispatch. No additional permission,
   background task, coordinate method or action tier is introduced.
2. Only matching original framework window-state/content event metadata is
   routed. The clock is `SystemClock.uptimeMillis`; unrelated, stale, duplicate,
   future or out-of-order events do not extend the quiet interval. No event
   text, node content, screenshots or user content are retained in the router.
3. The existing worker thread waits once inside the actual verified executor,
   replacing rather than supplementing the legacy wait for this click. The
   original quiet target is 250 ms and the hard budget is 1500 ms from arm
   (including dispatch), with a real monotonic watchdog. A coincident quiet/
   hard deadline is a timeout. Stop, service loss, changed identity, deadline
   or interruption fail closed. Ordinary executor wait/floor is unchanged.
4. SETTLED is only a hint to re-observe, not permission or proof of success.
   The executor still checks actual before/after screen change. The
   orchestrator independently checks the same active window and a unique
   search-only field, carries only its identity into the next fresh planning
   observation, and applies the existing indexed dispatch and approval gates.
5. The strict observer refreshes only the unique recognized editable search
   field found in the bounded scan; an obsolete node or changed package,
   window, resource, class, bounds, visibility, enabled/editable/password
   state fails closed. It uses the refreshed raw text, then applies the
   original sensitive-screen and active-window/orientation checks. No text is
   predicted or cached as proof, and no extra action is dispatched.

The native capability gate independently rejects reserved native arguments on
incompatible actions (including a scoped indexed click). Package-shaped
launches and typed open-app capabilities use exact package resolution without
a fuzzy application-label fallback. Native preparation/dispatch-only actions
do not become verified completion or silently gain another action tier.

## Evidence boundaries

- The isolated source branches `f26a73d9d6e2a2a3eba8427a1f2386b7c8d5fbc3`
  and `549fc45f1d44f621550fc35d9a6e6718467b2d85` were independently
  verified with their own test successors before this composition. Their
  source is preserved except for the overlapping executor admission/dispatch
  integration and the narrow constructor arguments on the newer stability base.
- JVM tests cover native contracts, exact-package policy, scoped ownership,
  event ordering, clock/deadline behavior, cancellation, and the joint policy
  boundary (a confirmed scoped indexed click cannot borrow a native capability).
- The isolated owned Android emulator fixtures use synthetic app-owned
  controls, actual service events and the actual executor with a test-owned UI
  driver. They verify wait call counts rather than claim device speed.
  They do not prove other-app behavior, Android hardware reliability or
  a combined-candidate result.

Framework reference: Android's AccessibilityManagerService assigns event times
using `SystemClock.uptimeMillis` (see the
[Android 14 source](https://android.googlesource.com/platform/frameworks/base/+/android-cts-14.0_r9/services/accessibility/java/com/android/server/accessibility/AccessibilityManagerService.java)).
The [AccessibilityEvent API](https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent#getEventTime())
describes the original event timestamp.
