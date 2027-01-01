//! Compiled selected-snapshot review domain. No provider, filesystem, IPC or native dispatch.
use super::*;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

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
    status: Mutex<(bool, bool)>, // (active, cancelled), changed atomically
}
impl ExactStop {
    fn new(key: RunKey) -> Self {
        Self(Arc::new(StopState { key, status: Mutex::new((true, false)) }))
    }
    pub(crate) fn request(&self, echoed: RunKey) -> bool {
        let Ok(mut status) = self.0.status.lock() else { return false; };
        if !status.0 || self.0.key != echoed { return false; }
        status.1 = true;
        true
    }
    fn cancelled(&self) -> bool {
        self.0.status.lock().map_or(true, |status| status.1)
    }
    fn retire_and_cancelled(&self) -> bool {
        match self.0.status.lock() {
            Ok(mut status) => {
                status.0 = false;
                status.1
            }
            Err(_) => true,
        }
    }
    fn retire(&self) { let _ = self.retire_and_cancelled(); }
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
    gate: Gate,
    phase: SessionPhase,
    clock: SessionClock<C>,
    last: Option<Receipt>,
}
impl<C: Clock> ReviewOwner<C> {
    pub(super) fn new(clock: C) -> Result<Self, Failure> {
        Ok(Self { gate: Gate::new()?, phase: SessionPhase::Idle,
            clock: SessionClock { clock, last: Mutex::new(None) }, last: None })
    }

    pub(crate) fn prepare(&mut self, goal: &str, model: &str, selected: &[(&str, &[u8])]) -> Result<Review, Failure> {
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
        self.gate.cancel(key)?;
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
            self.gate.cancel(key)?;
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

    pub(crate) fn begin_execution(&mut self, key: RunKey) -> Result<Execution, Failure> {
        self.check_ready(key)?;
        let SessionPhase::Approved { prepared, consent, stop, .. } =
            std::mem::replace(&mut self.phase, SessionPhase::Idle)
            else { return Err(Failure::Stale); };
        let deadline = prepared.deadline_ms;
        self.phase = SessionPhase::Running { key, stop: stop.clone() };
        Ok(Execution { key, prepared, consent, stop, deadline })
    }

    fn exact_running(&self, key: RunKey, stop: &ExactStop) -> bool {
        matches!(&self.phase, SessionPhase::Running { key: active, stop: owned }
            if *active == key && Arc::ptr_eq(&owned.0, &stop.0))
    }

    pub(crate) fn execute(&mut self, execution: Execution, backend: &mut impl Backend) -> Result<Executed, Failure> {
        if !self.exact_running(execution.key, &execution.stop) { return Err(Failure::Stale); }
        let result = self.gate.run(execution.prepared, execution.consent, backend,
            || self.clock.observe().unwrap_or(u64::MAX), || execution.stop.cancelled());
        Ok(Executed { key: execution.key, stop: execution.stop, deadline: execution.deadline, result })
    }

    // Called only after the actual native owner confirms its exact retirement.
    // No cleanup bool or simulated exit observation enters the compiled API.
    pub(crate) fn publish_after_verified_idle(&mut self, executed: Executed) -> Result<EvidenceReferenced, Failure> {
        if !self.exact_running(executed.key, &executed.stop) { return Err(Failure::Stale); }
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
        if !self.exact_running(executed.key, &executed.stop) { return Err(Failure::Stale); }
        executed.stop.retire();
        self.phase = SessionPhase::Retained(executed.key);
        // Drop potentially apparent evidence; no terminal receipt while held.
        Ok(())
    }

    pub(super) fn is_retained(&self, key: RunKey) -> bool {
        matches!(self.phase, SessionPhase::Retained(active) if active == key)
    }

    pub(crate) fn reconcile_after_exact_exit(&mut self, key: RunKey) -> Result<(), Failure> {
        if !matches!(self.phase, SessionPhase::Retained(active) if active == key) {
            return Err(Failure::Stale);
        }
        self.phase = SessionPhase::Idle;
        self.publish_failed(key, Failure::Backend);
        Ok(())
    }

    // Narrow no-dispatch path: the native owner still holds the exact
    // Execution token, and no backend has ever received it.
    pub(crate) fn retire_unstarted(&mut self, execution: Execution) -> Result<(), Failure> {
        if !self.exact_running(execution.key, &execution.stop) { return Err(Failure::Stale); }
        self.gate.cancel(execution.key)?;
        execution.stop.retire();
        self.phase = SessionPhase::Idle;
        self.publish_failed(execution.key, Failure::Cancelled);
        Ok(())
    }
}

pub(crate) struct Execution {
    pub(crate) key: RunKey,
    prepared: Prepared,
    consent: Consent,
    stop: ExactStop,
    deadline: u64,
}
pub(crate) struct Executed {
    pub(crate) key: RunKey,
    stop: ExactStop,
    deadline: u64,
    result: Result<EvidenceReferenced, Failure>,
}

impl ReviewOwner<MonotonicClock> {
    pub(crate) fn new_monotonic() -> Result<Self, Failure> { Self::new(MonotonicClock::new()) }
    pub(crate) fn absolute_deadline(&self, execution: &Execution) -> Result<Instant, Failure> {
        if !self.exact_running(execution.key, &execution.stop) { return Err(Failure::Stale); }
        self.clock.clock.deadline(execution.deadline)
    }
}

impl<C> Drop for ReviewOwner<C> {
    fn drop(&mut self) {
        if let SessionPhase::Approved { stop, .. } | SessionPhase::Running { stop, .. } = &self.phase {
            stop.retire();
        }
    }
}
