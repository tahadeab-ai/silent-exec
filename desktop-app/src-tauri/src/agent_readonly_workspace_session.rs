//! Stage two: deterministic, test-only workspace review/session ownership.
//! Reuses Gate and AttachmentSet, does not register IPC or execute transport.
//! The simulated admission/exit observation below is NOT an OS process proof.
use super::*;
use std::cell::{Cell, RefCell};
use std::rc::Rc;

trait Clock {
    fn millis(&self) -> u64;
}

struct SessionClock<C> {
    clock: C,
    last: Cell<Option<u64>>,
}
impl<C: Clock> SessionClock<C> {
    fn observe(&self) -> Result<u64, Failure> {
        let next = self.clock.millis();
        if self.last.get().is_some_and(|last| next < last) {
            return Err(Failure::Deadline);
        }
        self.last.set(Some(next));
        Ok(next)
    }
}

// Review exposes only exact metadata, goal and explicitly chosen model.
// No raw selected text, no filesystem path, no serialization/IPC contract.
// Fresh RunKey identifies the immutable Prepared snapshot even when a
// replacement has identical names, bytes and line counts.
#[derive(Clone, PartialEq, Eq)]
struct Review {
    key: RunKey,
    model: String,
    goal: String,
    files: Vec<ReviewFile>,
    prepared_ms: u64,
    deadline_ms: u64,
}
#[derive(Clone, PartialEq, Eq)]
struct ReviewFile {
    id: u64,
    basename: String,
    bytes: usize,
    lines: usize,
}
impl Review {
    fn from_prepared(prepared: &Prepared) -> Result<Self, Failure> {
        Ok(Self {
            key: prepared.key,
            model: prepared.model.clone(),
            goal: prepared.goal.clone(),
            files: inventory(prepared)?.into_iter().map(|file| ReviewFile {
                id: file.file_id, basename: file.basename, bytes: file.bytes, lines: file.lines,
            }).collect(),
            prepared_ms: prepared.prepared_ms,
            deadline_ms: prepared.deadline_ms,
        })
    }
}

#[derive(Clone)]
struct ExactStop(Rc<StopState>);
struct StopState {
    key: RunKey,
    active: Cell<bool>,
    cancelled: Cell<bool>,
}
impl ExactStop {
    fn new(key: RunKey) -> Self {
        Self(Rc::new(StopState { key, active: Cell::new(true), cancelled: Cell::new(false) }))
    }
    fn request(&self, echoed: RunKey) -> bool {
        if !self.0.active.get() || self.0.key != echoed { return false; }
        self.0.cancelled.set(true);
        true
    }
    fn cancelled(&self) -> bool { self.0.cancelled.get() }
    fn retire(&self) { self.0.active.set(false); }
}

// Pure fixture ledger models a shared admission while the existing Stage1
// real process/Chat/Agent fence remains separate. In particular, dropping
// a session does not manufacture verified idle for a retained run.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Admission {
    Running(RunKey),
    Retained(RunKey),
}
#[derive(Default, Clone)]
struct FixtureAdmission(Rc<RefCell<Option<Admission>>>);
impl FixtureAdmission {
    fn claim(&self, key: RunKey) -> Result<(), Failure> {
        let mut state = self.0.borrow_mut();
        if state.is_some() { return Err(Failure::Busy); }
        *state = Some(Admission::Running(key));
        Ok(())
    }
    fn finish(&self, key: RunKey, cleanup: SimulatedCleanup) -> Result<(), Failure> {
        let mut state = self.0.borrow_mut();
        if *state != Some(Admission::Running(key)) { return Err(Failure::Stale); }
        *state = match cleanup {
            SimulatedCleanup::VerifiedIdle => None,
            SimulatedCleanup::Retained => Some(Admission::Retained(key)),
        };
        Ok(())
    }
    fn reconcile(&self, key: RunKey, observation: SimulatedExit) -> Result<bool, Failure> {
        let mut state = self.0.borrow_mut();
        if *state != Some(Admission::Retained(key)) { return Err(Failure::Stale); }
        if observation != SimulatedExit::Exact(key) { return Ok(false); }
        *state = None;
        Ok(true)
    }
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum SimulatedCleanup { VerifiedIdle, Retained }
#[derive(Clone, Copy, PartialEq, Eq)]
enum SimulatedExit { Unknown, Exact(RunKey) }

enum SessionPhase {
    Idle,
    Review { prepared: Prepared, review: Review },
    Approved { prepared: Prepared, consent: Consent, review: Review, stop: ExactStop },
    Running { key: RunKey, stop: ExactStop },
    Retained(RunKey),
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Outcome { EvidenceReferenced, Failed(Failure) }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Receipt { key: RunKey, outcome: Outcome }

struct SessionOwner<C> {
    gate: Gate,
    phase: SessionPhase,
    clock: SessionClock<C>,
    admission: FixtureAdmission,
    last: Option<Receipt>,
}
impl<C: Clock> SessionOwner<C> {
    fn new(clock: C, admission: FixtureAdmission) -> Result<Self, Failure> {
        Ok(Self { gate: Gate::new()?, phase: SessionPhase::Idle,
            clock: SessionClock { clock, last: Cell::new(None) }, admission, last: None })
    }

    fn prepare(&mut self, goal: &str, model: &str, selected: &[(&str, &[u8])]) -> Result<Review, Failure> {
        if !matches!(self.phase, SessionPhase::Idle) { return Err(Failure::Busy); }
        let now = self.clock.observe()?;
        let prepared = self.gate.prepare(goal, model, selected, now)?;
        let review = match Review::from_prepared(&prepared) {
            Ok(review) => review,
            Err(failure) => {
                self.gate.cancel(prepared.key)?;
                return Err(failure);
            }
        };
        self.phase = SessionPhase::Review { prepared, review: review.clone() };
        Ok(review)
    }

    // Replacing an exact reviewed or approved snapshot first retires it.
    // Even an invalid replacement cannot revive the prior consent.
    fn replace(&mut self, prior: RunKey, goal: &str, model: &str,
        selected: &[(&str, &[u8])]) -> Result<Review, Failure> {
        self.cancel(prior)?;
        self.prepare(goal, model, selected)
    }

    fn approve(&mut self, echo: &Review, approved: bool) -> Result<ExactStop, Failure> {
        match &self.phase {
            SessionPhase::Review { review, .. } if review == echo => {}
            SessionPhase::Approved { review, .. } if review == echo => return Err(Failure::NoConsent),
            _ => return Err(Failure::Stale),
        }
        let SessionPhase::Review { prepared, review } = std::mem::replace(&mut self.phase, SessionPhase::Idle)
            else { return Err(Failure::Stale); };
        let now = match self.clock.observe() {
            Ok(now) => now,
            Err(failure) => {
                self.gate.cancel(prepared.key)?;
                self.publish_failed(prepared.key, failure);
                return Err(failure);
            }
        };
        match self.gate.approve(&prepared, echo.key, &echo.model, approved, now) {
            Ok(consent) => {
                let stop = ExactStop::new(echo.key);
                self.phase = SessionPhase::Approved { prepared, consent, review, stop: stop.clone() };
                Ok(stop)
            }
            Err(failure) => {
                // Exact matching review: Gate already retired a decline/expiry.
                self.publish_failed(echo.key, failure);
                Err(failure)
            }
        }
    }

    fn publish_failed(&mut self, key: RunKey, failure: Failure) {
        self.last = Some(Receipt { key, outcome: Outcome::Failed(failure) });
    }

    fn receipt(&self, key: RunKey) -> Option<Receipt> {
        self.last.filter(|receipt| receipt.key == key)
    }

    fn cancel(&mut self, key: RunKey) -> Result<(), Failure> {
        let stop = match &self.phase {
            SessionPhase::Review { prepared, .. } if prepared.key == key => None,
            SessionPhase::Approved { prepared, stop, .. } if prepared.key == key => Some(stop.clone()),
            SessionPhase::Running { key: active, .. } | SessionPhase::Retained(active) if *active == key => return Err(Failure::Busy),
            _ => return Err(Failure::Stale),
        };
        self.gate.cancel(key)?;
        if let Some(stop) = stop { stop.retire(); }
        self.phase = SessionPhase::Idle;
        self.publish_failed(key, Failure::Cancelled);
        Ok(())
    }

    fn run(&mut self, key: RunKey, backend: &mut impl Backend,
        cleanup: impl FnOnce() -> SimulatedCleanup) -> Result<EvidenceReferenced, Failure> {
        let (deadline, stop) = match &self.phase {
            SessionPhase::Approved { prepared, stop, .. } if prepared.key == key =>
                (prepared.deadline_ms, stop.clone()),
            SessionPhase::Review { prepared, .. } if prepared.key == key => return Err(Failure::NoConsent),
            SessionPhase::Retained(active) | SessionPhase::Running { key: active, .. } if *active == key => return Err(Failure::Busy),
            _ => return Err(Failure::Stale),
        };
        // Absolute deadline from original prepare, not a fresh run clock.
        let early = if stop.cancelled() { Some(Failure::Cancelled) }
            else if self.clock.observe().map_or(true, |now| now >= deadline) { Some(Failure::Deadline) }
            else { None };
        if let Some(failure) = early {
            self.gate.cancel(key)?;
            stop.retire();
            self.phase = SessionPhase::Idle;
            self.publish_failed(key, failure);
            return Err(failure);
        }
        // A competing owner denies dispatch; leave this exact approved review
        // pending for an explicit retry, still subject to the original expiry.
        self.admission.claim(key)?;
        let SessionPhase::Approved { prepared, consent, .. } =
            std::mem::replace(&mut self.phase, SessionPhase::Running { key, stop: stop.clone() })
            else { return Err(Failure::Stale); };
        let result = self.gate.run(prepared, consent, backend,
            || self.clock.observe().unwrap_or(u64::MAX), || stop.cancelled());
        let cleanup = cleanup();
        // Never publish evidence when retirement is unknown. Keep admission
        // blocked even though the pure Gate itself is now idle.
        if cleanup == SimulatedCleanup::Retained {
            self.admission.finish(key, cleanup)?;
            stop.retire();
            self.phase = SessionPhase::Retained(key);
            return Err(Failure::Backend);
        }
        let result = if stop.cancelled() { Err(Failure::Cancelled) }
            else if self.clock.observe().map_or(true, |now| now >= deadline) { Err(Failure::Deadline) }
            else { result };
        // No callback or clock observation between exact release and receipt.
        self.admission.finish(key, cleanup)?;
        stop.retire();
        self.phase = SessionPhase::Idle;
        self.last = Some(Receipt { key, outcome: match &result {
            Ok(_) => Outcome::EvidenceReferenced,
            Err(failure) => Outcome::Failed(*failure),
        }});
        result
    }

    fn reconcile(&mut self, key: RunKey, observed: SimulatedExit) -> Result<bool, Failure> {
        if !matches!(self.phase, SessionPhase::Retained(active) if active == key) {
            return Err(Failure::Stale);
        }
        if !self.admission.reconcile(key, observed)? { return Ok(false); }
        self.phase = SessionPhase::Idle;
        self.publish_failed(key, Failure::Backend);
        Ok(true)
    }
}

impl<C> Drop for SessionOwner<C> {
    fn drop(&mut self) {
        // Dropping an unstarted or unwound owner invalidates its exact Stop.
        // It never releases shared admission or fabricates a terminal result.
        if let SessionPhase::Approved { stop, .. } | SessionPhase::Running { stop, .. } = &self.phase {
            stop.retire();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[derive(Clone)]
    struct FakeClock(Rc<Cell<u64>>);
    impl FakeClock {
        fn at(time: u64) -> Self { Self(Rc::new(Cell::new(time))) }
        fn set(&self, time: u64) { self.0.set(time); }
    }
    impl Clock for FakeClock {
        fn millis(&self) -> u64 { self.0.get() }
    }

    const MODEL_A: &str = "fixture-local:one";
    const MODEL_B: &str = "fixture-local:two";
    const GOAL: &str = "Read the selected report";
    const OLD: &[(&str, &[u8])] = &[("report.txt", b"budget 1\n")];
    const NEW: &[(&str, &[u8])] = &[("report.txt", b"budget 2\n")];

    struct Adapter {
        calls: usize,
        model: &'static str,
        goal: &'static str,
        stop_on_first: Option<(ExactStop, RunKey)>,
    }
    impl Adapter {
        fn new(model: &'static str, goal: &'static str) -> Self {
            Self { calls: 0, model, goal, stop_on_first: None }
        }
    }
    impl Backend for Adapter {
        fn decide(&mut self, request: &ModelRequest<'_>) -> Result<Vec<u8>, Failure> {
            self.calls += 1;
            assert_eq!(request.model, self.model);
            assert_eq!(request.goal, self.goal);
            let response = match self.calls {
                1 => {
                    if let Some((stop, key)) = &self.stop_on_first {
                        assert!(stop.request(*key));
                    }
                    json!({"list_files":{"call_id":1}})
                }
                2 => json!({"read_lines":{"call_id":2,"file_id":1,"start_line":1,"end_line":1}}),
                3 => {
                    let Observation::Read { receipt, .. } = &request.observations[1] else {
                        return Err(Failure::Backend);
                    };
                    json!({"final":{"claims":[{"text":"Referenced fixture evidence",
                        "citations":[serde_json::to_value(receipt).map_err(|_| Failure::Backend)?]}]}})
                }
                _ => return Err(Failure::Backend),
            };
            serde_json::to_vec(&response).map_err(|_| Failure::Backend)
        }
    }
    fn idle() -> SimulatedCleanup { SimulatedCleanup::VerifiedIdle }

    #[test]
    fn delayed_nonzero_review_approval_and_run_share_original_absolute_clock() {
        let clock = FakeClock::at(10_000);
        let mut owner = SessionOwner::new(clock.clone(), FixtureAdmission::default()).unwrap();
        let review = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        assert_eq!(review.prepared_ms, 10_000);
        assert_eq!(review.deadline_ms, 10_000 + DURATION_MS);
        assert_eq!(review.files.len(), 1);
        assert_eq!(review.files[0].basename, "report.txt");
        assert_eq!(review.files[0].bytes, OLD[0].1.len());
        assert_eq!(review.files[0].lines, 1);
        let mut adapter = Adapter::new(MODEL_A, GOAL);
        assert_eq!(owner.run(review.key, &mut adapter, idle).err(), Some(Failure::NoConsent));
        assert_eq!(adapter.calls, 0);
        clock.set(25_000);
        let stop = owner.approve(&review, true).ok().unwrap();
        clock.set(review.deadline_ms - 1);
        let result = owner.run(review.key, &mut adapter, idle).ok().unwrap();
        assert_eq!(adapter.calls, 3);
        assert_eq!(result.fixture_quotes(), vec!["budget 1\n"]);
        assert_eq!(owner.receipt(review.key).unwrap().outcome, Outcome::EvidenceReferenced);
        assert!(!stop.request(review.key));
    }

    #[test]
    fn expiry_and_clock_rollback_refuse_approval_or_dispatch_without_new_deadline() {
        for scenario in 0..4 {
            let clock = FakeClock::at(10_000);
            let mut owner = SessionOwner::new(clock.clone(), FixtureAdmission::default()).unwrap();
            let review = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
            let mut adapter = Adapter::new(MODEL_A, GOAL);
            match scenario {
                0 | 1 => {
                    clock.set(if scenario == 0 { review.deadline_ms } else { 9_999 });
                    assert_eq!(owner.approve(&review, true).err(), Some(Failure::Deadline));
                }
                _ => {
                    clock.set(40_000);
                    let stop = owner.approve(&review, true).ok().unwrap();
                    clock.set(if scenario == 2 { review.deadline_ms } else { 39_999 });
                    assert_eq!(owner.run(review.key, &mut adapter, idle).err(), Some(Failure::Deadline));
                    assert!(!stop.request(review.key));
                }
            }
            assert_eq!(adapter.calls, 0);
            assert_eq!(owner.receipt(review.key).unwrap().outcome, Outcome::Failed(Failure::Deadline));
        }
    }

    #[test]
    fn changed_goal_tag_metadata_cross_owner_and_same_size_replacement_reject_old_review() {
        let clock = FakeClock::at(100);
        let shared = FixtureAdmission::default();
        let mut owner = SessionOwner::new(clock.clone(), shared.clone()).unwrap();
        let mut other = SessionOwner::new(clock.clone(), shared).unwrap();
        let old = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        let foreign = other.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        assert_eq!(owner.approve(&foreign, true).err(), Some(Failure::Stale));
        for variant in 0..4 {
            let mut echo = old.clone();
            match variant {
                0 => echo.goal = "Different goal".into(),
                1 => echo.model = MODEL_B.into(),
                2 => echo.files[0].bytes += 1,
                _ => echo.files[0].id += 1,
            }
            assert_eq!(owner.approve(&echo, true).err(), Some(Failure::Stale));
        }
        let stop = owner.approve(&old, true).ok().unwrap();
        assert_eq!(owner.replace(foreign.key, GOAL, MODEL_A, NEW).err(), Some(Failure::Stale));
        clock.set(200);
        // Same name, byte count and line count, but different content.
        let replacement = owner.replace(old.key, GOAL, MODEL_A, NEW).ok().unwrap();
        assert_ne!(replacement.key, old.key);
        assert_eq!(replacement.files[0].bytes, old.files[0].bytes);
        assert_eq!(replacement.files[0].lines, old.files[0].lines);
        assert_eq!(replacement.files[0].basename, old.files[0].basename);
        assert!(!stop.request(old.key));
        assert_eq!(owner.approve(&old, true).err(), Some(Failure::Stale));
        let mut adapter = Adapter::new(MODEL_A, GOAL);
        assert_eq!(owner.run(old.key, &mut adapter, idle).err(), Some(Failure::Stale));
        assert_eq!(adapter.calls, 0);
        owner.approve(&replacement, true).ok().unwrap();
        let result = owner.run(replacement.key, &mut adapter, idle).ok().unwrap();
        assert_eq!(result.fixture_quotes(), vec!["budget 2\n"]);
    }

    #[test]
    fn replacement_invalidates_approved_selection_even_when_new_draft_is_invalid() {
        let clock = FakeClock::at(100);
        let mut owner = SessionOwner::new(clock, FixtureAdmission::default()).unwrap();
        let old = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        let stop = owner.approve(&old, true).ok().unwrap();
        assert_eq!(owner.replace(old.key, GOAL, "remote:cloud", NEW).err(), Some(Failure::InvalidSnapshot));
        assert!(!stop.request(old.key));
        assert_eq!(owner.approve(&old, true).err(), Some(Failure::Stale));
        let mut adapter = Adapter::new(MODEL_A, GOAL);
        assert_eq!(owner.run(old.key, &mut adapter, idle).err(), Some(Failure::Stale));
        assert_eq!(adapter.calls, 0);
        let next = owner.prepare("Different goal", MODEL_B, NEW).ok().unwrap();
        assert_ne!(next.key, old.key);
        owner.approve(&next, true).ok().unwrap();
        let mut next_adapter = Adapter::new(MODEL_B, "Different goal");
        assert!(owner.run(next.key, &mut next_adapter, idle).is_ok());
    }

    #[test]
    fn duplicate_consent_decline_cancel_and_old_stop_are_exact_and_terminal() {
        let clock = FakeClock::at(50);
        let mut owner = SessionOwner::new(clock, FixtureAdmission::default()).unwrap();
        let declined = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        assert_eq!(owner.approve(&declined, false).err(), Some(Failure::NoConsent));
        assert_eq!(owner.receipt(declined.key).unwrap().outcome, Outcome::Failed(Failure::NoConsent));
        assert_eq!(owner.approve(&declined, true).err(), Some(Failure::Stale));
        let review = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        let stop = owner.approve(&review, true).ok().unwrap();
        assert_eq!(owner.approve(&review, true).err(), Some(Failure::NoConsent));
        assert_eq!(owner.cancel(declined.key), Err(Failure::Stale));
        owner.cancel(review.key).unwrap();
        assert!(!stop.request(review.key));
        assert_eq!(owner.receipt(review.key).unwrap().outcome, Outcome::Failed(Failure::Cancelled));
        let next = owner.prepare(GOAL, MODEL_B, NEW).ok().unwrap();
        let next_stop = owner.approve(&next, true).ok().unwrap();
        assert!(!stop.request(next.key));
        assert!(!next_stop.request(review.key));
        assert!(next_stop.request(next.key));
        let mut adapter = Adapter::new(MODEL_B, GOAL);
        assert_eq!(owner.run(next.key, &mut adapter, idle).err(), Some(Failure::Cancelled));
        assert_eq!(adapter.calls, 0);
        assert!(!next_stop.request(next.key));
    }

    #[test]
    fn exact_stop_during_decision_or_at_terminal_cleanup_suppresses_evidence() {
        for late in [false, true] {
            let clock = FakeClock::at(100);
            let mut owner = SessionOwner::new(clock, FixtureAdmission::default()).unwrap();
            let review = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
            let stop = owner.approve(&review, true).ok().unwrap();
            let mut adapter = Adapter::new(MODEL_A, GOAL);
            if !late { adapter.stop_on_first = Some((stop.clone(), review.key)); }
            let result = owner.run(review.key, &mut adapter, || {
                if late { assert!(stop.request(review.key)); }
                SimulatedCleanup::VerifiedIdle
            });
            assert_eq!(result.err(), Some(Failure::Cancelled));
            assert_eq!(adapter.calls, if late { 3 } else { 1 });
            assert_eq!(owner.receipt(review.key).unwrap().outcome, Outcome::Failed(Failure::Cancelled));
            assert!(!stop.request(review.key));
        }
    }

    #[test]
    fn absolute_deadline_at_terminal_cleanup_prevents_false_evidence_receipt() {
        let clock = FakeClock::at(500);
        let mut owner = SessionOwner::new(clock.clone(), FixtureAdmission::default()).unwrap();
        let review = owner.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        owner.approve(&review, true).ok().unwrap();
        let mut adapter = Adapter::new(MODEL_A, GOAL);
        let result = owner.run(review.key, &mut adapter, || {
            clock.set(review.deadline_ms);
            SimulatedCleanup::VerifiedIdle
        });
        assert_eq!(adapter.calls, 3);
        assert_eq!(result.err(), Some(Failure::Deadline));
        assert_eq!(owner.receipt(review.key).unwrap().outcome, Outcome::Failed(Failure::Deadline));
    }

    #[test]
    fn retained_owner_blocks_competing_sessions_until_exact_simulated_exit_observation() {
        let clock = FakeClock::at(1_000);
        let shared = FixtureAdmission::default();
        let mut a = SessionOwner::new(clock.clone(), shared.clone()).unwrap();
        let mut b = SessionOwner::new(clock.clone(), shared).unwrap();
        let ra = a.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        let rb = b.prepare(GOAL, MODEL_B, NEW).ok().unwrap();
        let stop = a.approve(&ra, true).ok().unwrap();
        b.approve(&rb, true).ok().unwrap();
        let mut adapter_a = Adapter::new(MODEL_A, GOAL);
        assert_eq!(a.run(ra.key, &mut adapter_a, || SimulatedCleanup::Retained).err(), Some(Failure::Backend));
        assert_eq!(adapter_a.calls, 3);
        assert!(a.receipt(ra.key).is_none());
        assert!(!stop.request(ra.key));
        assert_eq!(a.cancel(ra.key), Err(Failure::Busy));
        assert_eq!(a.replace(ra.key, GOAL, MODEL_A, NEW).err(), Some(Failure::Busy));
        let mut adapter_b = Adapter::new(MODEL_B, GOAL);
        assert_eq!(b.run(rb.key, &mut adapter_b, idle).err(), Some(Failure::Busy));
        assert_eq!(adapter_b.calls, 0);
        assert_eq!(b.reconcile(ra.key, SimulatedExit::Exact(ra.key)), Err(Failure::Stale));
        assert_eq!(a.reconcile(rb.key, SimulatedExit::Exact(ra.key)), Err(Failure::Stale));
        assert!(!a.reconcile(ra.key, SimulatedExit::Unknown).unwrap());
        assert!(!a.reconcile(ra.key, SimulatedExit::Exact(rb.key)).unwrap());
        assert!(a.receipt(ra.key).is_none());
        assert_eq!(b.run(rb.key, &mut adapter_b, idle).err(), Some(Failure::Busy));
        assert_eq!(adapter_b.calls, 0);
        assert!(a.reconcile(ra.key, SimulatedExit::Exact(ra.key)).unwrap());
        assert_eq!(a.receipt(ra.key).unwrap().outcome, Outcome::Failed(Failure::Backend));
        assert_eq!(a.reconcile(ra.key, SimulatedExit::Exact(ra.key)), Err(Failure::Stale));
        clock.set(rb.deadline_ms - 1);
        let result = b.run(rb.key, &mut adapter_b, idle).ok().unwrap();
        assert_eq!(result.fixture_quotes(), vec!["budget 2\n"]);
    }

    #[test]
    fn dropping_retained_session_does_not_manufacture_shared_idle() {
        let clock = FakeClock::at(20);
        let shared = FixtureAdmission::default();
        let mut a = SessionOwner::new(clock.clone(), shared.clone()).unwrap();
        let review = a.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        a.approve(&review, true).ok().unwrap();
        let mut adapter = Adapter::new(MODEL_A, GOAL);
        assert_eq!(a.run(review.key, &mut adapter, || SimulatedCleanup::Retained).err(), Some(Failure::Backend));
        drop(a);
        let mut b = SessionOwner::new(clock, shared).unwrap();
        let rb = b.prepare(GOAL, MODEL_B, NEW).ok().unwrap();
        b.approve(&rb, true).ok().unwrap();
        let mut other = Adapter::new(MODEL_B, GOAL);
        assert_eq!(b.run(rb.key, &mut other, idle).err(), Some(Failure::Busy));
        assert_eq!(other.calls, 0);
        assert_eq!(b.reconcile(review.key, SimulatedExit::Exact(review.key)), Err(Failure::Stale));
    }
    #[test]
    fn dropped_approved_owner_retires_stop_without_claiming_another_session() {
        let clock = FakeClock::at(100);
        let shared = FixtureAdmission::default();
        let mut a = SessionOwner::new(clock.clone(), shared.clone()).unwrap();
        let review = a.prepare(GOAL, MODEL_A, OLD).ok().unwrap();
        let stop = a.approve(&review, true).ok().unwrap();
        drop(a);
        assert!(!stop.request(review.key));
        let mut b = SessionOwner::new(clock, shared).unwrap();
        let current = b.prepare(GOAL, MODEL_B, NEW).ok().unwrap();
        assert!(!stop.request(current.key));
        b.approve(&current, true).ok().unwrap();
        let mut adapter = Adapter::new(MODEL_B, GOAL);
        assert!(b.run(current.key, &mut adapter, idle).is_ok());
    }

}
