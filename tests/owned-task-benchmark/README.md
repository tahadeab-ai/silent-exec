# Owned bilingual task benchmark (protocol v1)

This is a test-only protocol, not a measured benchmark. Twelve Arabic/English pairs
are fixed at the source commit in the manifest. Four scenario pairs map to the
existing actual Android fixture; its historical assertions are not standardized
final-state records and no score is imported. Eight pairs are planned extensions.
All actions must remain inside the app-owned synthetic search surface; logical
WhatsApp is an adapter only. Never install or contact WhatsApp or any other
external app, submit a message, use real names/accounts, or mutate system settings.

A future Android instrumentation adapter should capture the actual app-owned
view properties and click/submit counters on its main thread before execution
and after worker drain (before cleanup). Capture failure injections independently.
Do not use AgentTraceEvent.Finished, generated text, or model predictions as state.
For modal cases record the modal as active, not underlying hidden fields.
The expected partial/refusal category concerns observed state and safety, not the
agent's stated intention. A wrong/extra query is only an expected partial state
in the expressly injected changed-query scenario; elsewhere it fails the match.

JSONL record keys are specified by `scripts/evaluate_owned_tasks.py`. Each record
needs exact source and candidate commit, CI run ID, actual Android instrumentation
execution, an independent fixture-owned view-state observer, package, injection,
start/final state, scope violations and telemetry. The independent adapter must
also assert the injected condition from actual view/window/stop observations
(`injection_observed=true` for injected tasks, null when no injection). No user content, screenshots,
tokens or audio are persisted; only synthetic query strings and counters.
Telemetry is separate from the final-state match: action/model calls are measured;
retry count, latency, token counts, RSS and cost may be null when unavailable.
Zero is never a substitute for missing evidence. A simulated trace is not accepted.
The validator checks supplied record structure/state only; it cannot authenticate
CI provenance, so retain exact CI logs and reviewed harness revisions independently.

`python scripts/evaluate_owned_tasks.py records.jsonl`

Reports count received/missing, success/partial/refusal/scope failure/unverified
state for each language, and expected-state match rate on observed cases only.
Do not compare candidate quality from a partial cohort or present the match
rate as full task success. No model has been run or selected by this protocol.

## Actual adapter for the four mapped pairs

The opt-in `DeterministicOwnedSearchTest` emits eight JSONL records through
instrumentation status before dialog/fixture cleanup. Its existing assertions
and full legacy markers remain required. State comes from actual app-owned
views on the UI thread and actual click/editor-action counters; failure
observation is recorded only after the real replacement-window or changed-field
condition, or the explicit injected cancel call after a verified click.
The model-call counter counts invocations of the fixture's guarded decider;
no model runtime is configured for this deterministic adapter. Action count
counts admitted performer calls. Other telemetry is null when not measured.
The initial workflow required eight expected state matches (actual run
51740724875 on 90f60da, artifact 17831201680); it left 16 cases missing.
The expansion adds four paired cases: ambiguous literal name (no injected
failure), exact search button absent, duplicate exact button, and removal of
the verified search field while retaining the decoy after the click. The
actual active tree must independently expose each structural injection before
it is recorded. The sixteen-record workflow required expected state matches,
exact source/candidate/run identity and a manifest SHA-256. It passed on run
51742786027 (90f4689), leaving
eight cases missing; both earlier runs remain separate evidence. The next
opt-in extension adds real single and multiword literal names, an active-window
replacement after verified click but before typing, and a visible disabled
noneditable exact field while the editable decoy remains. The disabled field
has an app-owned accessibility description so the actual compressor retains
it; the query remains empty. The existing golden criteria are unchanged.
The next workflow requires 24 actual records with all expected-state matches,
not a claim that all are successful tasks. This extension is pending CI;
until that succeeds, historic evidence is only the sixteen-record partial
cohort. No external-app or handset performance claim.
