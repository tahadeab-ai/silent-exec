//! Compiled selected-snapshot review domain. No provider, filesystem, IPC or native dispatch.
use super::*;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::watch;

pub(crate) trait Clock {
    fn millis(&self) -> u64;
}

struct SessionClock<C> {
    clock: C,
    last: Mutex<Option<u64>>,
}
impl<C: Clock> SessionClock<C> {
    fn observe(&self) -> Result<u64, Failure> {
        let next = self.clock.millis();
        let mut last = self.last.lock().map_err(|_| Failure::Deadline)?;
        if (*last).is_some_and(|previous| next < previous) {
            return Err(Failure::Deadline);
        }
        *last = Some(next);
        Ok(next)
    }
}

// Review exposes only exact metadata, goal and explicitly chosen model.
// No raw selected text, no filesystem path, no serialization/IPC contract.
// Fresh RunKey identifies the immutable Prepared snapshot even when a
// replacement has identical names, bytes and line counts.
#[derive(Clone, PartialEq, Eq)]
pub(crate) struct Review {
    pub(super) key: RunKey,
    pub(super) model: String,
    pub(super) goal: String,
    pub(super) files: Vec<ReviewFile>,
    pub(super) prepared_ms: u64,
    pub(super) deadline_ms: u64,
}
#[derive(Clone, PartialEq, Eq)]
pub(super) struct ReviewFile {
    pub(super) id: u64,
    pub(super) basename: String,
    pub(super) bytes: usize,
    pub(super) lines: usize,
}
impl Review {
    pub(crate) fn key(&self) -> RunKey { self.key }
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
pub(crate) struct ExactStop(Arc<StopState>);
struct StopState {
    key: RunKey,
    active: Mutex<bool>,
    cancel: watch::Sender<bool>, // one authoritative cancellation value
}
impl ExactStop {
    fn new(key: RunKey) -> Self {
        let (cancel, _) = watch::channel(false);
        Self(Arc::new(StopState { key, active: Mutex::new(true), cancel }))
    }
    pub(crate) fn request(&self, echoed: RunKey) -> bool {
        let Ok(active) = self.0.active.lock() else { return false; };
        if !*active || self.0.key != echoed { return false; }
        self.0.cancel.send_replace(true);
        true
    }
    fn cancelled(&self) -> bool {
        self.0.active.lock().map_or(true, |active| !*active || *self.0.cancel.borrow())
    }
    fn retire_and_cancelled(&self) -> bool {
        match self.0.active.lock() {
            Ok(mut active) => {
                let cancelled = !*active || *self.0.cancel.borrow();
                *active = false;
                cancelled
            }
            Err(_) => true,
        }
    }
    fn retire(&self) { let _ = self.retire_and_cancelled(); }
    fn abort_and_retire(&self) {
        if let Ok(mut active) = self.0.active.lock() {
            self.0.cancel.send_replace(true);
            *active = false;
        }
    }
    #[cfg(test)]
    pub(crate) fn subscribe(&self) -> watch::Receiver<bool> { self.0.cancel.subscribe() }
}

// One real monotonic epoch per review. A future transport must use this
// exact absolute deadline (Instant::from_std), never a new dispatch duration.
pub(crate) struct MonotonicClock {
    origin: Instant,
}
impl MonotonicClock {
    fn new() -> Self { Self { origin: Instant::now() } }
    fn deadline(&self, millis: u64) -> Result<Instant, Failure> {
        self.origin.checked_add(Duration::from_millis(millis)).ok_or(Failure::Deadline)
    }
}
impl Clock for MonotonicClock {
    fn millis(&self) -> u64 {
        self.origin.elapsed().as_millis().try_into().unwrap_or(u64::MAX)
    }
}

enum SessionPhase {
    Idle,
    Review { prepared: Prepared, review: Review },
    Approved { prepared: Prepared, consent: Consent, review: Review, stop: ExactStop },
    Running { key: RunKey, stop: ExactStop },
    Retained(RunKey),
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Outcome { EvidenceReferenced, Failed(Failure) }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Receipt { pub(crate) key: RunKey, pub(crate) outcome: Outcome }

pub(crate) struct ReviewOwner<C> {
    gate: Option<Gate>,
    phase: SessionPhase,
    clock: Arc<SessionClock<C>>,
    last: Option<Receipt>,
}
impl<C: Clock> ReviewOwner<C> {
    pub(super) fn new(clock: C) -> Result<Self, Failure> {
        Ok(Self { gate: Some(Gate::new()?), phase: SessionPhase::Idle,
            clock: Arc::new(SessionClock { clock, last: Mutex::new(None) }), last: None })
    }

    pub(crate) fn prepare(&mut self, goal: &str, model: &str, selected: &[(&str, &[u8])]) -> Result<Review, Failure> {
        if !matches!(self.phase, SessionPhase::Idle) { return Err(Failure::Busy); }
        let now = self.clock.observe()?;
        let prepared = self.gate.as_mut().ok_or(Failure::Backend)?.prepare(goal, model, selected, now)?;
        let review = match Review::from_prepared(&prepared) {
            Ok(review) => review,
            Err(failure) => {
                self.gate.as_mut().ok_or(Failure::Backend)?.cancel(prepared.key)?;
                return Err(failure);
            }
        };
        self.phase = SessionPhase::Review { prepared, review: review.clone() };
        Ok(review)
    }

    // Replacing an exact reviewed or approved snapshot first retires it.
    // Even an invalid replacement cannot revive the prior consent.
    pub(crate) fn replace(&mut self, prior: RunKey, goal: &str, model: &str,
        selected: &[(&str, &[u8])]) -> Result<Review, Failure> {
        self.cancel(prior)?;
        self.prepare(goal, model, selected)
    }

    pub(crate) fn approve(&mut self, echo: &Review, approved: bool) -> Result<ExactStop, Failure> {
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
                self.gate.as_mut().ok_or(Failure::Backend)?.cancel(prepared.key)?;
                self.publish_failed(prepared.key, failure);
                return Err(failure);
            }
        };
        match self.gate.as_mut().ok_or(Failure::Backend)?.approve(&prepared, echo.key, &echo.model, approved, now) {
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

    pub(crate) fn receipt(&self, key: RunKey) -> Option<Receipt> {
        self.last.filter(|receipt| receipt.key == key)
    }

    pub(crate) fn cancel(&mut self, key: RunKey) -> Result<(), Failure> {
        let stop = match &self.phase {
            SessionPhase::Review { prepared, .. } if prepared.key == key => None,
            SessionPhase::Approved { prepared, stop, .. } if prepared.key == key => Some(stop.clone()),
            SessionPhase::Running { key: active, .. } | SessionPhase::Retained(active) if *active == key => return Err(Failure::Busy),
            _ => return Err(Failure::Stale),
        };
        self.gate.as_mut().ok_or(Failure::Backend)?.cancel(key)?;
        if let Some(stop) = stop { stop.retire(); }
        self.phase = SessionPhase::Idle;
        self.publish_failed(key, Failure::Cancelled);
        Ok(())
    }

    // Preflight consumes only exact expired/cancelled approval. Busy native
    // admission can be refused without consuming a valid pending review.
    pub(crate) fn check_ready(&mut self, key: RunKey) -> Result<(), Failure> {
        let (deadline, stop) = match &self.phase {
            SessionPhase::Approved { prepared, stop, .. } if prepared.key == key =>
                (prepared.deadline_ms, stop.clone()),
            SessionPhase::Review { prepared, .. } if prepared.key == key => return Err(Failure::NoConsent),
            SessionPhase::Retained(active) | SessionPhase::Running { key: active, .. } if *active == key => return Err(Failure::Busy),
            _ => return Err(Failure::Stale),
        };
        let early = if stop.cancelled() { Some(Failure::Cancelled) }
            else if self.clock.observe().map_or(true, |now| now >= deadline) { Some(Failure::Deadline) }
            else { None };
        if let Some(failure) = early {
            self.gate.as_mut().ok_or(Failure::Backend)?.cancel(key)?;
            stop.retire();
            self.phase = SessionPhase::Idle;
            self.publish_failed(key, failure);
            return Err(failure);
        }
        Ok(())
    }

    pub(crate) fn request_stop(&self, key: RunKey) -> bool {
        match &self.phase {
            SessionPhase::Approved { prepared, stop, .. } if prepared.key == key => stop.request(key),
            SessionPhase::Running { key: active, stop } if *active == key => stop.request(key),
            _ => false,
        }
    }

    pub(crate) fn begin_execution(&mut self, key: RunKey) -> Result<Execution<C>, Failure> {
        self.check_ready(key)?;
        let gate = self.gate.take().ok_or(Failure::Backend)?;
        let SessionPhase::Approved { prepared, consent, stop, .. } =
            std::mem::replace(&mut self.phase, SessionPhase::Idle)
            else { return Err(Failure::Stale); };
        let deadline = prepared.deadline_ms;
        self.phase = SessionPhase::Running { key, stop: stop.clone() };
        Ok(Execution { key, prepared, consent, stop, deadline, gate, clock: Arc::clone(&self.clock) })
    }

    fn exact_running(&self, key: RunKey, stop: &ExactStop) -> bool {
        matches!(&self.phase, SessionPhase::Running { key: active, stop: owned }
            if *active == key && Arc::ptr_eq(&owned.0, &stop.0))
    }

    // Complete ownership checks run under the native state lock before
    // clearing the exact shared fence and again at domain publication.
    pub(crate) fn check_unstarted(&self, execution: &Execution<C>) -> Result<(), Failure> {
        if !self.exact_running(execution.key, &execution.stop) || self.gate.is_some()
            || execution.gate.session != execution.key.session || execution.gate.next != execution.key.run
            || execution.gate.active != Some(execution.key) || !execution.gate.approved {
            return Err(Failure::Stale);
        }
        Ok(())
    }

    pub(crate) fn check_executed(&self, executed: &Executed) -> Result<(), Failure> {
        if !self.exact_running(executed.key, &executed.stop) || self.gate.is_some()
            || executed.gate.session != executed.key.session || executed.gate.next != executed.key.run
            || executed.gate.active.is_some() || executed.gate.approved {
            return Err(Failure::Stale);
        }
        Ok(())
    }

    pub(crate) fn execute(&mut self, execution: Execution<C>, backend: &mut impl Backend) -> Result<Executed, Failure> {
        self.check_unstarted(&execution)?;
        Ok(execution.run(backend))
    }

    // Called only after the actual native owner confirms its exact retirement.
    // No cleanup bool or simulated exit observation enters the compiled API.
    pub(crate) fn publish_after_verified_idle(&mut self, executed: Executed) -> Result<EvidenceReferenced, Failure> {
        self.check_executed(&executed)?;
        self.gate = Some(executed.gate);
        // Stop and retirement share one locked transition: no Stop may be
        // accepted after the terminal decision has captured cancellation.
        let result = if executed.stop.retire_and_cancelled() { Err(Failure::Cancelled) }
            else if self.clock.observe().map_or(true, |now| now >= executed.deadline) { Err(Failure::Deadline) }
            else { executed.result };
        self.phase = SessionPhase::Idle;
        self.last = Some(Receipt { key: executed.key, outcome: match &result {
            Ok(_) => Outcome::EvidenceReferenced,
            Err(failure) => Outcome::Failed(*failure),
        }});
        result
    }

    pub(crate) fn hold_after_uncertain(&mut self, executed: Executed) -> Result<(), Failure> {
        self.check_executed(&executed)?;
        self.gate = Some(executed.gate);
        executed.stop.retire();
        self.phase = SessionPhase::Retained(executed.key);
        // Drop potentially apparent evidence; no terminal receipt while held.
        Ok(())
    }

    pub(crate) fn is_retained(&self, key: RunKey) -> bool {
        matches!(self.phase, SessionPhase::Retained(active) if active == key)
    }

    pub(crate) fn check_retained(&self, key: RunKey) -> Result<(), Failure> {
        if !self.is_retained(key) || !self.gate.as_ref().is_some_and(|gate|
            gate.session == key.session && gate.next == key.run && gate.active.is_none() && !gate.approved) {
            return Err(Failure::Stale);
        }
        Ok(())
    }

    pub(crate) fn reconcile_after_exact_exit(&mut self, key: RunKey) -> Result<(), Failure> {
        self.check_retained(key)?;
        self.phase = SessionPhase::Idle;
        self.publish_failed(key, Failure::Backend);
        Ok(())
    }

    // Narrow no-dispatch path: the native owner still holds the exact
    // Execution token, and no backend has ever received it.
    pub(crate) fn retire_unstarted(&mut self, mut execution: Execution<C>) -> Result<(), Failure> {
        self.check_unstarted(&execution)?;
        execution.gate.cancel(execution.key)?;
        self.gate = Some(execution.gate);
        execution.stop.retire();
        self.phase = SessionPhase::Idle;
        self.publish_failed(execution.key, Failure::Cancelled);
        Ok(())
    }
}

pub(crate) struct Execution<C> {
    key: RunKey,
    prepared: Prepared,
    consent: Consent,
    stop: ExactStop,
    deadline: u64,
    gate: Gate,
    clock: Arc<SessionClock<C>>,
}
impl<C: Clock> Execution<C> {
    pub(crate) fn run(mut self, backend: &mut impl Backend) -> Executed {
        let result = self.gate.run(self.prepared, self.consent, backend,
            || self.clock.observe().unwrap_or(u64::MAX), || self.stop.cancelled());
        Executed { key: self.key, stop: self.stop, deadline: self.deadline, result, gate: self.gate }
    }
    #[cfg(test)]
    pub(crate) fn subscribe(&self) -> watch::Receiver<bool> { self.stop.subscribe() }
}
pub(crate) struct Executed {
    key: RunKey,
    stop: ExactStop,
    deadline: u64,
    result: Result<EvidenceReferenced, Failure>,
    gate: Gate,
}

impl Executed {
    // Only the regression can fabricate a mismatched echo. Normal callers
    // cannot mutate the private identity, Stop or returned Gate.
    #[cfg(test)]
    pub(crate) fn fixture_echo_wrong_key(mut self, echoed: RunKey) -> Self {
        self.key = echoed;
        self
    }
}

impl ReviewOwner<MonotonicClock> {
    pub(crate) fn new_monotonic() -> Result<Self, Failure> { Self::new(MonotonicClock::new()) }
    pub(crate) fn absolute_deadline(&self, execution: &Execution<MonotonicClock>) -> Result<Instant, Failure> {
        self.check_unstarted(execution)?;
        self.clock.clock.deadline(execution.deadline)
    }
}

impl<C> Drop for ReviewOwner<C> {
    fn drop(&mut self) {
        if let SessionPhase::Approved { stop, .. } | SessionPhase::Running { stop, .. } = &self.phase {
            stop.abort_and_retire();
        }
    }
}

#[cfg(test)]
mod stage4_tests {
    use super::*;
    #[test]
    fn stage4_dropped_review_cancels_detached_execution_before_dispatch() {
        struct Never;
        impl Backend for Never {
            fn decide(&mut self, _: &ModelRequest<'_>) -> Result<Vec<u8>, Failure> {
                panic!("retired owner must not dispatch")
            }
        }
        let mut owner = ReviewOwner::new_monotonic().unwrap();
        let review = owner.prepare("Read", "fixture-local:one", &[("file.txt", b"x")]).ok().unwrap();
        let key = review.key();
        let stop = owner.approve(&review, true).unwrap();
        let execution = owner.begin_execution(key).unwrap();
        let receiver = execution.subscribe();
        drop(owner);
        assert!(*receiver.borrow());
        assert!(!stop.request(key));
        assert_eq!(execution.run(&mut Never).result.err(), Some(Failure::Cancelled));
    }
}
