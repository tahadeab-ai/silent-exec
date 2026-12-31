//! Pure local Chat ticket/commit cancellation state machine candidate.
//! This owns no child or disk. Host must hold the actual session/history lock
//! while checking a freshly derived snapshot and crossing begin_commit.
//! Never take that history lock from cancel; no IO under this registry lock.
use std::sync::Mutex;
use serde::{Serialize, Deserialize};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Ticket {
    pub session_id: u64,
    pub request_id: u64,
}

// A server-owned, monotonically advanced version or collision-resistant
// snapshot identity must cover session history, attachment state and model
// configuration. These opaque values are never trusted from renderer input.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Snapshot {
    pub session_version: u64,
    pub evidence_version: u64,
    pub model_version: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase { Reserved, Active, CancelReserved, CancelActive, Committing }
const MAX_SAFE_JS_ID: u64 = (1 << 53) - 1;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Outcome { Committed, Cancelled, Failed, LengthLimited }

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct Receipt {
    pub ticket: Ticket,
    pub outcome: Outcome,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "state", content = "outcome", rename_all = "snake_case")]
pub enum StopResult { Accepted, AlreadyRequested, TooLate, Finished(Outcome), NotCurrent }

#[derive(Clone, Copy)]
struct Active {
    ticket: Ticket,
    snapshot: Snapshot,
    phase: Phase,
}

#[derive(Default)]
struct State {
    next_id: u64,
    active: Option<Active>,
    last_receipt: Option<Receipt>,
}

#[derive(Default)]
pub struct TicketRegistry(Mutex<State>);

impl TicketRegistry {
    pub fn current(&self) -> Result<Option<Ticket>, &'static str> {
        let state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        Ok(state.active.map(|a| a.ticket))
    }
    // Atomic failure/cancel settlement, called only when no child is owned.
    pub fn settle_failure(&self, ticket: Ticket) -> Result<Receipt, &'static str> {
        self.settle_incomplete(ticket, false)
    }

    pub fn settle_incomplete(&self, ticket: Ticket, capped: bool) -> Result<Receipt, &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        let active = state.active.filter(|a| a.ticket == ticket).ok_or("Stale local request.")?;
        let outcome = match active.phase {
            Phase::CancelReserved | Phase::CancelActive => Outcome::Cancelled,
            Phase::Active if capped => Outcome::LengthLimited,
            _ => Outcome::Failed,
        };
        let receipt = Receipt { ticket, outcome };
        state.active = None;
        state.last_receipt = Some(receipt);
        Ok(receipt)
    }

    pub fn reserve(&self, session_id: u64, snapshot: Snapshot) -> Result<Ticket, &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        if session_id == 0 || session_id > MAX_SAFE_JS_ID {
            return Err("Invalid local session ID.");
        }
        if state.active.is_some() { return Err("A local request is already reserved or active."); }
        state.next_id = state.next_id.checked_add(1).filter(|id| *id <= MAX_SAFE_JS_ID)
            .ok_or("Chat request ID exhausted.")?;
        let ticket = Ticket { session_id, request_id: state.next_id };
        state.active = Some(Active { ticket, snapshot, phase: Phase::Reserved });
        Ok(ticket)
    }

    /// The worker must check the real session and its snapshot again before
    /// dispatching any transport. A cancelled reservation never starts.
    pub fn begin(&self, ticket: Ticket, observed: Snapshot) -> Result<(), &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        let active = state.active.as_mut().filter(|a| a.ticket == ticket).ok_or("Stale local request.")?;
        if active.phase != Phase::Reserved || active.snapshot != observed {
            return Err("Local request cancelled, already started or snapshot changed.");
        }
        active.phase = Phase::Active;
        Ok(())
    }

    /// Called by Cancel independently from the history lock. Accepted means
    /// cancellation requested, NOT transport stopped or model process killed.
    pub fn cancel(&self, ticket: Ticket) -> Result<StopResult, &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        if let Some(active) = state.active.as_mut().filter(|a| a.ticket == ticket) {
            return Ok(match active.phase {
                Phase::Reserved => {
                    active.phase = Phase::CancelReserved;
                    StopResult::Accepted
                }
                Phase::Active => {
                    active.phase = Phase::CancelActive;
                    StopResult::Accepted
                }
                Phase::CancelReserved | Phase::CancelActive => StopResult::AlreadyRequested,
                Phase::Committing => StopResult::TooLate,
            });
        }
        Ok(state.last_receipt.filter(|r| r.ticket == ticket)
            .map_or(StopResult::NotCurrent, |r| StopResult::Finished(r.outcome)))
    }

    /// A missing/stale ticket denies continuation. Supervisor polls this
    /// across all metadata/stream IO; only an active exact request can run.
    pub fn may_continue(&self, ticket: Ticket) -> Result<bool, &'static str> {
        let state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        Ok(state.active.is_some_and(|a| a.ticket == ticket && a.phase == Phase::Active))
    }

    /// Linearization point: after verified complete output, EOF, successful
    /// owned child exit and current snapshot check, cross this exact fence.
    /// Only the successful caller may record/save the complete turn.
    pub fn begin_commit(&self, ticket: Ticket, observed: Snapshot) -> Result<(), &'static str> {
        self.begin_commit_checked(ticket, observed, || true)
    }

    // Deadline is checked while holding the cancellation/commit lock, so
    // waiting for that lock cannot admit a late answer. Commit itself is
    // synchronous and not interruptible after this linearization point.
    pub fn begin_commit_checked(&self, ticket: Ticket, observed: Snapshot, in_time: impl FnOnce() -> bool) -> Result<(), &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        let active = state.active.as_mut().filter(|a| a.ticket == ticket).ok_or("Stale local request.")?;
        if active.phase != Phase::Active || active.snapshot != observed {
            return Err("Local request cancelled or snapshot changed.");
        }
        if !in_time() { return Err("Local request deadline exceeded before commit."); }
        active.phase = Phase::Committing;
        Ok(())
    }

    /// Host calls once after owned child cleanup and after any permitted save.
    /// Commit success is authoritative even if final renderer Channel receipt
    /// delivery fails; query last_receipt/reload instead of inventing cancel.
    /// A failed save in Committing may report Failed only if no data was
    /// committed; if outcome is uncertain, reconcile durable state first.
    pub fn finish(&self, ticket: Ticket, outcome: Outcome) -> Result<Receipt, &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        let active = state.active.filter(|a| a.ticket == ticket).ok_or("Stale local request.")?;
        let legal = match outcome {
            Outcome::Committed => active.phase == Phase::Committing,
            Outcome::Cancelled => matches!(active.phase, Phase::CancelReserved | Phase::CancelActive),
            Outcome::Failed => matches!(active.phase, Phase::Reserved | Phase::Active | Phase::Committing),
            Outcome::LengthLimited => active.phase == Phase::Active,
        };
        if !legal { return Err("Invalid local request outcome."); }
        let receipt = Receipt { ticket, outcome };
        state.active = None;
        state.last_receipt = Some(receipt);
        Ok(receipt)
    }

    /// Expiry is explicit and bounded by the host's monotonic reservation
    /// timer. This cannot expire an already active/committing operation.
    pub fn expire_reserved(&self, ticket: Ticket) -> Result<Receipt, &'static str> {
        let mut state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        let active = state.active.filter(|a| a.ticket == ticket).ok_or("Stale local request.")?;
        let outcome = match active.phase {
            Phase::Reserved => Outcome::Failed,
            Phase::CancelReserved => Outcome::Cancelled,
            _ => return Err("Local reservation already in use."),
        };
        let receipt = Receipt { ticket, outcome };
        state.active = None;
        state.last_receipt = Some(receipt);
        Ok(receipt)
    }

    /// Bounded one-receipt cache. Older/different tickets never authorize
    /// access or mutation. If receipt evicted, reload authoritative history.
    pub fn last_receipt(&self, ticket: Ticket) -> Result<Option<Receipt>, &'static str> {
        let state = self.0.lock().map_err(|_| "Chat ticket registry unavailable.")?;
        Ok(state.last_receipt.filter(|r| r.ticket == ticket))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{sync::{Arc, Barrier}, thread};

    fn snap() -> Snapshot {
        Snapshot { session_version: 1, evidence_version: 2, model_version: 3 }
    }

    #[test]
    fn cancel_before_start_and_repeat_preserves_single_slot() {
        let r = TicketRegistry::default();
        let ticket = r.reserve(7, snap()).unwrap();
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::Accepted);
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::AlreadyRequested);
        assert!(r.begin(ticket, snap()).is_err());
        assert!(!r.may_continue(ticket).unwrap());
        assert!(r.reserve(7, snap()).is_err());
        assert!(r.finish(ticket, Outcome::Committed).is_err());
        assert!(r.finish(ticket, Outcome::Failed).is_err());
        assert_eq!(r.finish(ticket, Outcome::Cancelled).unwrap().outcome, Outcome::Cancelled);
        let next = r.reserve(7, snap()).unwrap();
        assert_ne!(ticket, next);
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::Finished(Outcome::Cancelled));
        r.begin(next, snap()).unwrap();
        assert!(r.may_continue(next).unwrap());
    }

    #[test]
    fn wrong_session_stale_ticket_and_snapshot_mismatch_deny() {
        let r = TicketRegistry::default();
        let ticket = r.reserve(7, snap()).unwrap();
        let wrong = Ticket { session_id: 8, request_id: ticket.request_id };
        let changed = Snapshot { model_version: 4, ..snap() };
        assert_eq!(r.cancel(wrong).unwrap(), StopResult::NotCurrent);
        assert!(r.begin(wrong, snap()).is_err());
        assert!(r.begin(ticket, changed).is_err());
        r.begin(ticket, snap()).unwrap();
        assert!(r.begin_commit(ticket, changed).is_err());
        assert!(r.begin_commit(wrong, snap()).is_err());
        assert!(r.finish(wrong, Outcome::Failed).is_err());
        assert!(r.expire_reserved(ticket).is_err());
        assert_eq!(r.finish(ticket, Outcome::Failed).unwrap().outcome, Outcome::Failed);
    }

    #[test]
    fn deterministic_cancel_before_commit() {
        let r = TicketRegistry::default();
        let ticket = r.reserve(7, snap()).unwrap();
        r.begin(ticket, snap()).unwrap();
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::Accepted);
        assert!(r.begin_commit(ticket, snap()).is_err());
        assert!(r.finish(ticket, Outcome::Committed).is_err());
        assert_eq!(r.finish(ticket, Outcome::Cancelled).unwrap().outcome, Outcome::Cancelled);
        assert_eq!(r.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Cancelled);
    }

    #[test]
    fn deterministic_commit_before_cancel() {
        let r = TicketRegistry::default();
        let ticket = r.reserve(7, snap()).unwrap();
        r.begin(ticket, snap()).unwrap();
        r.begin_commit(ticket, snap()).unwrap();
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::TooLate);
        assert!(r.finish(ticket, Outcome::Cancelled).is_err());
        assert_eq!(r.finish(ticket, Outcome::Committed).unwrap().outcome, Outcome::Committed);
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::Finished(Outcome::Committed));
    }

    #[test]
    fn cancel_and_commit_have_one_linearized_winner() {
        for _ in 0..64 {
            let r = Arc::new(TicketRegistry::default());
            let ticket = r.reserve(7, snap()).unwrap();
            r.begin(ticket, snap()).unwrap();
            let barrier = Arc::new(Barrier::new(3));
            let commit_r = Arc::clone(&r);
            let commit_b = Arc::clone(&barrier);
            let commit = thread::spawn(move || {
                commit_b.wait();
                commit_r.begin_commit(ticket, snap()).is_ok()
            });
            let cancel_r = Arc::clone(&r);
            let cancel_b = Arc::clone(&barrier);
            let cancel = thread::spawn(move || {
                cancel_b.wait();
                cancel_r.cancel(ticket).unwrap()
            });
            barrier.wait();
            let committed = commit.join().unwrap();
            let stopped = cancel.join().unwrap();
            let expected = if committed {
                assert_eq!(stopped, StopResult::TooLate);
                Outcome::Committed
            } else {
                assert_eq!(stopped, StopResult::Accepted);
                Outcome::Cancelled
            };
            assert_eq!(r.finish(ticket, expected).unwrap().outcome, expected);
            assert_eq!(r.cancel(ticket).unwrap(), StopResult::Finished(expected));
            assert_eq!(r.last_receipt(ticket).unwrap().unwrap().outcome, expected);
        }
    }

    #[test]
    fn after_commit_channel_failure_uses_authoritative_receipt() {
        let r = TicketRegistry::default();
        let ticket = r.reserve(7, snap()).unwrap();
        r.begin(ticket, snap()).unwrap();
        r.begin_commit(ticket, snap()).unwrap();
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::TooLate);
        // Actual persistence happens in host, not this fixture.
        let receipt = r.finish(ticket, Outcome::Committed).unwrap();
        // Renderer channel loss cannot retroactively turn committed into cancelled.
        assert!(r.finish(ticket, Outcome::Cancelled).is_err());
        assert_eq!(r.last_receipt(ticket).unwrap(), Some(receipt));
        let next = r.reserve(7, snap()).unwrap();
        assert_eq!(r.expire_reserved(next).unwrap().outcome, Outcome::Failed);
        assert_eq!(r.last_receipt(ticket).unwrap(), None);
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::NotCurrent);
    }

    #[test]
    fn abandoned_cancelled_reservation_can_expire_but_active_cannot() {
        let r = TicketRegistry::default();
        assert!(r.reserve(0, snap()).is_err());
        assert!(r.reserve(MAX_SAFE_JS_ID + 1, snap()).is_err());
        let ticket = r.reserve(7, snap()).unwrap();
        r.cancel(ticket).unwrap();
        assert_eq!(r.expire_reserved(ticket).unwrap().outcome, Outcome::Cancelled);
        let next = r.reserve(MAX_SAFE_JS_ID, snap()).unwrap();
        r.begin(next, snap()).unwrap();
        r.cancel(next).unwrap();
        assert!(r.expire_reserved(next).is_err());
        assert!(r.reserve(7, snap()).is_err());
        r.finish(next, Outcome::Cancelled).unwrap();
    }

    #[test]
    fn capped_receipt_is_not_committed_and_cancel_wins() {
        let r = TicketRegistry::default();
        let first = r.reserve(7, snap()).unwrap();
        r.begin(first, snap()).unwrap();
        assert_eq!(r.settle_incomplete(first, true).unwrap().outcome, Outcome::LengthLimited);
        assert_eq!(r.cancel(first).unwrap(), StopResult::Finished(Outcome::LengthLimited));
        let second = r.reserve(7, snap()).unwrap();
        r.begin(second, snap()).unwrap();
        assert_eq!(r.cancel(second).unwrap(), StopResult::Accepted);
        assert_eq!(r.settle_incomplete(second, true).unwrap().outcome, Outcome::Cancelled);
    }

    #[test]
    fn failed_save_during_commit_is_not_success() {
        let r = TicketRegistry::default();
        let ticket = r.reserve(7, snap()).unwrap();
        r.begin(ticket, snap()).unwrap();
        r.begin_commit(ticket, snap()).unwrap();
        assert_eq!(r.finish(ticket, Outcome::Failed).unwrap().outcome, Outcome::Failed);
        assert_eq!(r.cancel(ticket).unwrap(), StopResult::Finished(Outcome::Failed));
        assert!(r.reserve(7, snap()).is_ok());
    }
}
