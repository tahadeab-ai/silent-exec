# Event-assisted settling: test-only reference contract

Status: isolated prototype; **not** wired to the Android runtime. No permission,
service, model, dispatch, recovery or release change.

## Existing behavior (source audited at 5fffaa646401b58ff096db72ff6243b064db8f18)

- `SilentExecAccessibilityService.onAccessibilityEvent` records a global
  wall-clock timestamp only for window-state/content events. The existing
  accessibility service XML already subscribes to those two types and specifies
  a 100 ms Android notification timeout. Events can be delayed or coalesced.
- The timestamp overload of `IdleWaiter.awaitSettled` samples that timestamp
  every 25 ms until a 250 ms quiet window or a 1500 ms ceiling, with cancellation.
  It does not repeatedly traverse the screen. Its other snapshot/hash overload
  is not targeted by this prototype.
- `AgentOrchestrator` calls the timestamp waiter after relevant UI transitions,
  then obtains fresh observations for its existing postconditions. The narrow
  app-launch path separately verifies the actual active app window with at
  most six package checks separated by 125 ms. Keep these routes and the
  existing target/window/permission guards unchanged.

## Reference improvement

On a worker, wait on a monotonic condition until the earliest quiet edge or
hard deadline. Publish only a local, content-free notification for the same
already-approved event types; update its latest-event timestamp under the
condition lock. An event extends the quiet edge, not the total budget. An
explicit Stop wakes the mission waiter; interrupted threads remain interrupted.
No event or quiet period authorizes an action or proves the postcondition.
A missing/dropped event still permits the timer-driven fresh observation.
After QUIET or TIMEOUT, resnapshot once outside the lock, apply the existing
independent verifier, and check ownership/Stop again before any further act.
Cancellation never creates a match. No screenshot or event text/package
payload is persisted or sent to a model.

This is a single-waiter fixture, not a service-level architecture. Production
wiring would require a signal owned by the current service connection/epoch,
separate cancellation ownership per mission, bounded service-disconnect
behavior and the existing fresh-window/target identity checks. A delayed event
from an old connection cannot become authority. Do not replace the strict
fast-launch foreground proof, task recovery, or other waits without tests.

## Test scope

`EventDrivenSettlePrototypeTest` models 250/1500 ms with deterministic virtual
time and exercises a real JVM condition against synthetic event, Stop and
interrupt signals. Its illustrative fresh identities include package, active
window, rotation and target; the production verifier is more comprehensive
and remains unchanged.

On the virtual no-event schedule, one timer wake replaces ten nominal 25 ms
poll intervals. On the specified burst (20, 20, 20, 21, 200 ms), four virtual
edge/event wakes reach the quiet edge at 450 ms, versus eighteen nominal
25 ms poll intervals. These are fixture counts, not measured CPU, latency,
battery, Android event delivery or Samsung performance. A burst of real
callbacks can cause additional wakeups; the fixture only establishes the
bounded timer, no intermediate tree reads, and local event coalescing contract.

No external application, Accessibility service activation, screen content or
device action is used. The tests are pure JVM/synthetic and do not establish
real end-to-end agent reliability.
