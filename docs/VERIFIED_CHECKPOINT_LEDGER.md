# Verified checkpoint ledger: pure decision prototype

This is an unwired decision primitive, not a persistence migration or a new
resume behavior. The production agent and existing TaskStateStore are unchanged.

At the reviewed source commit `7d62ed4a51e43ffe6d207c3900accfabee2e8ea3`:

- TaskStateStore persists goal, working memory and string step history. Its
  save operation returns Unit and handles serialization/commit failures
  internally; it is not a durable action-admission acknowledgement.
- AgentOrchestrator saves a checkpoint before dispatch/confirmation.
  A resumed run creates fresh working memory and step history. The stored
  strings do not distinguish pre-dispatch, possibly dispatched and verified.
- ScreenJournal uses a digit-agnostic loop hash intentionally. It is not
  postcondition evidence. A generic step-history success entry may contain
  `screenChanged=false`; do not parse it into a verified predecessor.

The state machine is immutable and bounded to 64 distinct step/attempt identities.
A new step is permitted only after verified predecessors. Admission changes
BEFORE_DISPATCH to UNCERTAIN **before** any executor invocation. Crash after
admission but before invocation remains uncertain by design. Cancel or block
before admission is terminal; cancel, block, execution failure or verification
failure after admission cannot erase uncertainty or authorize automatic replay.

Live verification accepts an exact current step/attempt plus a fresh independent
postcondition proof, not a model report, simulation, screen-change hash or
duplicate observation. Reconstructed uncertain records always require
reconciliation. Reconciliation requires explicit user confirmation and an
independent fresh matching proof; confirmation alone never authorizes replay.
The primitive returns only replan/reconcile/review directives, never a command.

Before any production integration, design a versioned durable transaction:
atomic persisted admission acknowledged before dispatch, compare-and-set ownership,
readback and commit-failure behavior, legacy checkpoint handling (never infer
verification from old strings), process-death/downgrade tests, and UI review
for uncertain effects. Bind operation IDs and independent proof to actual
executor/observer events. The pure type cannot authenticate evidence or
confirmation; those are trusted-caller responsibilities that still need testing.
No external actions, UI changes, or persistence are executed by the unit tests.
