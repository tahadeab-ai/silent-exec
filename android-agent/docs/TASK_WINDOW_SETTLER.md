# Task-scoped accessibility settling candidate

Status: **pure JVM primitive, not wired to the Android runtime**. This is an
isolated candidate for evaluation; it does not change existing agent behavior,
permissions, action admission, model selection, or background execution.

At base `7d62ed4a51e43ffe6d207c3900accfabee2e8ea3`, the accessibility service
updates one global wall-clock timestamp for window state/content events
(`SilentExecAccessibilityService.kt:102–109`). The timestamp overload of
`IdleWaiter.awaitSettled` uses wall time and 25 ms polling; it checks quiet
before its hard deadline. `AgentOrchestrator.kt:797,820,905` invokes this
waiter but does not interpret the boolean as action-success evidence. The
global timestamp can be extended by unrelated windows and a wall-clock
change can alter elapsed-time calculations. None of these facts establishes
a physical-device latency regression.

## Proposed adapter contract (follow-up only)

1. Use a single `TaskWindowSettler` owned by the existing explicitly started
   task lifecycle. Inject Android `SystemClock.uptimeMillis`; never mix event
   uptime with wall clock or an elapsed-realtime clock. Acquire one opaque task
   lease on admission; release it on stop, interruption, disconnect, completion
   and failure. Do not introduce concurrent/background tasks.
2. Before an applicable UI-transition dispatch, arm a fresh step lease only
   when the existing observer has independently verified its active application
   window. The key includes package, window ID and orientation; reject unknown,
   self, overlay, inactive or protected targets at the adapter. Preserve the
   existing action policy and all approval fences.
3. Route only window state/content events with the original
   `AccessibilityEvent.eventTime` and local verified window identity. Capture
   the current step lease for the callback. Don't read/store nodes, screenshots,
   event text, or user content for this signal. Wrong/stale/duplicate/future
   events never extend the window. An unrelated event is not evidence that the
   target stayed foreground; independently observed window replacement or
   orientation change invalidates the step. Re-arm only after fresh observation.
4. Await on the existing agent worker thread, never the accessibility callback
   thread or main/UI thread. The monitor coalesces accepted events and wakes on
   cancellation or a quiet/deadline timer. The hard bound is 1500 ms; a separate
   real monotonic blocking watchdog prevents a frozen injected clock from
   hanging the worker. A coincident hard/quiet deadline is a timeout.
5. Treat SETTLED merely as permission to *re-observe*, never action-success,
   task completion, authorization, or proof the window is unchanged. Before
   dispatching any subsequent action independently refresh active identity and
   evaluate the existing postcondition, policy, and cancellation fences.
   A successful settle result can be invalidated by later task/step changes.
   Different-window launches, service loss or unavailable event timestamps
   must retain the existing guarded verification route until specifically
   integrated and tested; do not treat unrelated window events as a transition.
   Stop/timeout/invalidated/clock-invalid/interruption are not success.

Framework reference: Android's AccessibilityManagerService assigns event times
using `SystemClock.uptimeMillis` (see the
[Android 14 source](https://android.googlesource.com/platform/frameworks/base/+/android-cts-14.0_r9/services/accessibility/java/com/android/server/accessibility/AccessibilityManagerService.java)).
The [AccessibilityEvent API](https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent#getEventTime())
describes the original event timestamp.

JVM tests cover ownership, event coalescing, window/rotation filtering, stale
events, hard timeout, clock rollback, stop, interruption and a frozen-clock
watchdog. Before wiring, add Android emulator cases for target window changes,
service disconnect, keyboard/notification noise, and Stop during a wait, then
compare event-to-postcondition timings on a physical device. No runtime or
latency claims follow merely from passing unit tests.
