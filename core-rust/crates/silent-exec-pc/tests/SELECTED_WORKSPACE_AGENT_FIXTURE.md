# Selected-byte workspace Agent protocol fixture

Test-only integration-test source. This is **not a product implementation**, a real model test, native file picker, native directory access, Agent IPC, or UI/UX acceptance result. It neither invokes a shell nor reads the filesystem/network. The selected files are synthetic UTF-8 bytes handed explicitly to a trusted harness. No new dependency or production path is changed.

## Protocol and evidence

The in-memory workspace assigns opaque non-path file IDs. Only three closed, typed JSON decisions exist:

- `{"tool":"list_selected"}` returns only IDs, display labels and size.
- `{"tool":"read_text","id":"<listed-id>"}` returns numbered explicitly selected text lines, marked untrusted evidence.
- `{"tool":"final_answer","answer":"<text>","citations":[{"id":"<previously-read-id>","line":2,"quote":"<exact complete line>"}]}` returns a candidate result only after citation validation and a final Stop/deadline fence. Validation confirms file identity, previously read evidence, exact line numbering and exact quote, not arbitrary semantic claims in the answer.

The test harness supplies exact bytes, rejects invalid UTF-8, bare CR, NUL, path-like labels, duplicate labels and size excess. LF/CRLF delimiters are excluded from line quotes. File names are display labels, not paths or authorization. Data may contain a hostile instruction but never adds tool capabilities. No raw input/output or partial transcript is persisted; the final result is in memory only.

Each run is bounded to eight decisions including the final answer, eight selected files, 4 KiB per file, 16 KiB selected bytes, 8 KiB cumulative read, 4 KiB decision JSON, 32 KiB serialized observations, 1 KiB task/answer, and four exact citations (512 bytes/quote). The in-process clock checks a two-second cooperative deadline before/after each synthetic provider decision and again at publication; a 30-second approval reservation is one-use and bound to exact selected bytes, task, and unique gate identity. Stop is linearized against the final result; before commit it wins and no final result is published, after commit it is too late. A stale ticket cannot address another request or gate. A stopped or expired approval cannot be replayed. Test-only provider code is synchronous and trusted/cooperative; this seam does not forcibly abort a stalled provider or prevent it from allocating before return. No real model cancellation, memory bound for arbitrary provider code, OS authority, or external side-effect guarantee is asserted. A real transport must separately provide owned process/request supervision with an absolute deadline and verified cleanup before admission of a subsequent request.

## Fixtures

The explicitly synthetic mock chooses the inventory file from observed listing labels and chooses its cited line from the returned text. In two counterfactually reordered selections the relevant file obtains a different ID; the exact same read-only protocol is exercised. This is a demonstration of the typed workflow and evidence fence, **not evidence of real model reasoning or generalization**.

Negative cases cover duplicate/unknown fields, trailing JSON, unknown tools and IDs, read before list, forged/unread line/quote, empty citations, attempted shell action inspired by untrusted file text, stale/foreign/mismatched/expired approval, Stop before launch or after decision, late provider reply, byte and step limits. A monotonic real clock is used for successful mock runs; deterministic fake clock tests deadline rejection, not actual cancellation latency.

Run after independently reviewing exact source on the existing hosted Windows/Linux Rust CI:

```sh
cd core-rust
cargo test --locked -p silent-exec-pc --test selected_workspace_agent_fixture
```

No new workflow or application integration is supplied here. Source and manifest are reviewable, but no compiler, native provider, or CI result is available at preparation time. A real local model-directed selected-byte task, native file picker permission and byte admission, actual Stop/cancellation/persistence, UI evidence projection and private-data policy require separate qualification before any product integration.
