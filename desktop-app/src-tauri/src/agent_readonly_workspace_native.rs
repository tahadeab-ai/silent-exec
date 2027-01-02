//! Compiled, deliberately dormant native workspace admission seam.
//! No product endpoint, provider, transport invocation, AppState or IPC registration.
//! Test-only dispatch connects the exact review owner to the existing synthetic transport.
use super::*;
use crate::local_chat_attachment::agent_readonly_workspace as workspace;
use workspace::review::{ExactStop, Execution, MonotonicClock, Receipt, Review, ReviewOwner};
use std::sync::{Arc, OnceLock};
use std::time::Instant as AbsoluteInstant;

struct Active {
    key: workspace::RunKey,
    // Retain the exact admitted mutation owner, not just an address or
    // a later caller's unrelated store. Arc identity cannot be reused here.
    store: Arc<ChatStore>,
    // The exact global fence lives with its own execution and transfer slot.
    // Never convert unresolved ownership to the global blocked boolean.
    fence: crate::AuxiliaryAgentFence,
    execution: Option<Execution<MonotonicClock>>,
    deadline: Option<AbsoluteInstant>,
}
struct NativeState {
    review: ReviewOwner<MonotonicClock>,
    active: Option<Active>,
}
pub(super) struct WorkspaceNativeOwner {
    state: Mutex<NativeState>,
    slot: Mutex<TransferSlot>,
}

// Future explicit integration may only access the process-lifetime owner,
// which cannot be dropped on view/session close. Not initialized or called
// from any product entry point in this source slice.
static WORKSPACE_OWNER: OnceLock<Result<WorkspaceNativeOwner, workspace::Failure>> = OnceLock::new();
pub(super) fn process_owner() -> Result<&'static WorkspaceNativeOwner, workspace::Failure> {
    WORKSPACE_OWNER.get_or_init(WorkspaceNativeOwner::new).as_ref().map_err(|failure| *failure)
}

impl WorkspaceNativeOwner {
    pub(super) fn new() -> Result<Self, workspace::Failure> {
        Ok(Self { state: Mutex::new(NativeState {
            review: ReviewOwner::new_monotonic()?, active: None,
        }), slot: Mutex::new(TransferSlot::default()) })
    }

    pub(super) fn prepare(&self, goal: &str, explicit_model: &str,
        selected: &[(&str, &[u8])]) -> Result<Review, workspace::Failure> {
        validate_chat_tag(explicit_model).map_err(|_| workspace::Failure::InvalidSnapshot)?;
        let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
        if state.active.is_some() { return Err(workspace::Failure::Busy); }
        state.review.prepare(goal, explicit_model, selected)
    }

    pub(super) fn approve(&self, echo: &Review, approved: bool) -> Result<(), workspace::Failure> {
        let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
        if state.active.is_some() { return Err(workspace::Failure::Busy); }
        // The exact stop handle stays owned by ReviewOwner, never handed to
        // arbitrary caller or substituted by a different request.
        state.review.approve(echo, approved).map(|_: ExactStop| ())
    }

    pub(super) fn admit_no_dispatch(&self, store: &Arc<ChatStore>,
        shared: Arc<Mutex<crate::AgentTaskState>>, key: workspace::RunKey) -> Result<(), workspace::Failure> {
        // Existing Chat mutation lock first, then both actual stream controls,
        // then this exact owner and slot, then actual shared Agent fence.
        let _chat = store.0.try_lock().map_err(|_| workspace::Failure::Busy)?;
        store.1.ensure_idle().map_err(|_| workspace::Failure::Busy)?;
        store.1.ensure_transport_idle().map_err(|_| workspace::Failure::Busy)?;
        store.2.ensure_idle().map_err(|_| workspace::Failure::Busy)?;
        store.2.ensure_transport_idle().map_err(|_| workspace::Failure::Busy)?;
        let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
        if state.active.is_some() { return Err(workspace::Failure::Busy); }
        let slot = self.slot.try_lock().map_err(|_| workspace::Failure::Busy)?;
        if slot.retained() { return Err(workspace::Failure::Busy); }
        state.review.check_ready(key)?;
        crate::AuxiliaryAgentFence::require_clear(&shared).map_err(|_| workspace::Failure::Busy)?;
        let fence = crate::AuxiliaryAgentFence::begin(shared).map_err(|_| workspace::Failure::Busy)?;
        // Recheck the original deadline/stop after the shared claim. A failure
        // here is still known no-dispatch. If exact release itself fails,
        // quarantine the actual fence rather than dropping it.
        let execution = match state.review.begin_execution(key) {
            Ok(execution) => execution,
            Err(failure) => {
                if fence.finish_verified_idle().is_err() {
                    state.active = Some(Active { key, store: Arc::clone(store), fence, execution: None, deadline: None });
                    return Err(workspace::Failure::Backend);
                }
                drop(fence);
                return Err(failure);
            }
        };
        let deadline = state.review.absolute_deadline(&execution);
        let absolute = deadline.as_ref().ok().copied();
        state.active = Some(Active { key, store: Arc::clone(store), fence, execution: Some(execution), deadline: absolute });
        // If conversion failed, hold the exact fence and unstarted token.
        // No caller can turn this into an analysis result.
        deadline.map(|_| ())
    }

    // Exact Stop can be requested while another operation holds ChatStore.0.
    // The running review and subscribed test transport share one cancellation value.
    pub(super) fn stop(&self, key: workspace::RunKey) -> bool {
        let Ok(state) = self.state.lock() else { return false; };
        if !state.active.as_ref().is_some_and(|active| active.key == key) { return false; }
        state.review.request_stop(key)
    }

    pub(super) fn deadline(&self, key: workspace::RunKey) -> Option<AbsoluteInstant> {
        self.state.lock().ok()?.active.as_ref().filter(|active| active.key == key)?.deadline
    }

    pub(super) fn receipt(&self, key: workspace::RunKey) -> Option<Receipt> {
        self.state.lock().ok()?.review.receipt(key)
    }

    // Test-only bridge to the existing real-process synthetic loopback adapter.
    // Take the unique execution token under the state lock, then release it
    // before blocking on transport. The original Chat mutation lock and exact
    // slot serialize native activity; neither is needed by exact Stop.
    #[cfg(test)]
    pub(super) fn run_fixture(&self, store: &Arc<ChatStore>, key: workspace::RunKey,
        dispatch: impl FnOnce(Execution<MonotonicClock>, &mut TransferSlot, Instant,
            watch::Receiver<bool>) -> workspace::review::Executed)
        -> Result<workspace::EvidenceReferenced, workspace::Failure> {
        self.run_fixture_checked(store,key,|execution,slot,deadline,cancel|
            Ok(dispatch(execution,slot,deadline,cancel)))
    }

    #[cfg(test)]
    fn run_fixture_checked(&self, store: &Arc<ChatStore>, key: workspace::RunKey,
        dispatch: impl FnOnce(Execution<MonotonicClock>, &mut TransferSlot, Instant,
            watch::Receiver<bool>) -> Result<workspace::review::Executed, workspace::Failure>)
        -> Result<workspace::EvidenceReferenced, workspace::Failure> {
        let _chat = store.0.try_lock().map_err(|_| workspace::Failure::Busy)?;
        store.1.ensure_idle().map_err(|_| workspace::Failure::Busy)?;
        store.1.ensure_transport_idle().map_err(|_| workspace::Failure::Busy)?;
        store.2.ensure_idle().map_err(|_| workspace::Failure::Busy)?;
        store.2.ensure_transport_idle().map_err(|_| workspace::Failure::Busy)?;
        let (execution, deadline, cancel, mut slot) = {
            let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
            let active = state.active.as_ref().filter(|active|
                active.key == key && Arc::ptr_eq(&active.store, store)).ok_or(workspace::Failure::Stale)?;
            let deadline = active.deadline.ok_or(workspace::Failure::Backend)?;
            state.review.check_unstarted(active.execution.as_ref().ok_or(workspace::Failure::Busy)?)?;
            let slot = self.slot.try_lock().map_err(|_| workspace::Failure::Busy)?;
            if slot.retained() { return Err(workspace::Failure::Busy); }
            let execution = state.active.as_mut().and_then(|active| active.execution.take())
                .ok_or(workspace::Failure::Busy)?;
            let cancel = execution.subscribe();
            (execution, Instant::from_std(deadline), cancel, slot)
        };
        // A dispatch-level ownership failure discards the returned evidence
        // and leaves the original active fence, with no reconciliation via
        // the unstarted or curl-only path (execution is already taken).
        let executed = dispatch(execution, &mut slot, deadline, cancel)?;
        let retained = slot.retained();
        drop(slot);
        let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
        let active = state.active.as_ref().filter(|active|
            active.key == key && Arc::ptr_eq(&active.store, store)
                && active.execution.is_none()).ok_or(workspace::Failure::Stale)?;
        // Key plus exact Stop Arc and returned Gate must be admitted before
        // clearing blocked state, even when the slot currently has no child.
        state.review.check_executed(&executed)?;
        if retained {
            state.review.hold_after_uncertain(executed)?;
            return Err(workspace::Failure::Backend);
        }
        // State still owns the exact active fence. Even if fence retirement
        // fails, no caller receives apparent success or a terminal receipt.
        active.fence.finish_verified_idle().map_err(|_| workspace::Failure::Backend)?;
        let outcome = state.review.publish_after_verified_idle(executed);
        // A domain mismatch is not a terminal retirement. Keep the owner.
        if state.review.receipt(key).is_none() { return Err(workspace::Failure::Backend); }
        drop(state.active.take());
        outcome
    }

    // Actual synthetic child Job is separate from the curl slot. The
    // concrete endpoint proof, not a caller-supplied cleanup bool, gates the
    // existing native terminal receipt. No weighted runtime or IPC is used.
    #[cfg(all(test,windows,target_arch="x86_64"))]
    pub(super) fn run_owned_workspace_fixture(&self, store:&Arc<ChatStore>, key:workspace::RunKey)
        -> Result<workspace::EvidenceReferenced,workspace::Failure> {
        self.run_fixture_checked(store,key,move |execution,slot,deadline,cancel| {
            // Only the admitted closure owns the exact review/run, shared
            // fence and transfer slot. Before opening a listener or child,
            // carry through its original monotonic deadline and Stop watch.
            if *cancel.borrow() || cancel.has_changed().is_err() { return Err(workspace::Failure::Cancelled); }
            if Instant::now() >= deadline { return Err(workspace::Failure::Deadline); }
            let mut endpoint=super::llama_candidate::owned_win::OwnedWorkspaceFixture::open(
                deadline.into_std(), &cancel).map_err(|_|workspace::Failure::Backend)?;
            let executed={
                let mut backend=super::llama_candidate::WorkspaceDecisionAdapter::new(
                    slot,&endpoint,deadline,cancel.clone());
                execution.run(&mut backend)
            };
            // Never retire on curl EOF, nor on a server process signal alone.
            // If proof is unavailable, retain the exact Job/process/image
            // handles until disposable test process retirement. No retry,
            // terminal receipt, or curl-only reconciliation can clear it.
            let live_before_reap=endpoint.check(super::llama_candidate::owned_win::WORKSPACE_ALIAS).is_ok();
            if slot.retained() || endpoint.finish().is_err() {
                std::mem::forget(endpoint);
                return Err(workspace::Failure::Backend);
            }
            if !live_before_reap || Instant::now()>=deadline { return Err(workspace::Failure::Backend); }
            Ok(executed)
        })
    }

    #[cfg(test)]
    pub(super) fn reconcile_fixture(&self, store: &Arc<ChatStore>, key: workspace::RunKey)
        -> Result<bool, workspace::Failure> {
        let _chat = store.0.try_lock().map_err(|_| workspace::Failure::Busy)?;
        let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
        let active = state.active.as_ref().filter(|active|
            active.key == key && Arc::ptr_eq(&active.store, store)).ok_or(workspace::Failure::Stale)?;
        if active.execution.is_some() || !state.review.is_retained(key) {
            return Ok(false);
        }
        state.review.check_retained(key)?;
        let mut slot = self.slot.try_lock().map_err(|_| workspace::Failure::Busy)?;
        if !slot.retained() || !slot.observe_retained_exit() { return Ok(false); }
        active.fence.finish_verified_idle().map_err(|_| workspace::Failure::Backend)?;
        state.review.reconcile_after_exact_exit(key)?;
        drop(state.active.take());
        Ok(true)
    }

    pub(super) fn retire_no_dispatch(&self, store: &Arc<ChatStore>, key: workspace::RunKey) -> Result<(), workspace::Failure> {
        // Snapshot the retained Arc under the state lock, then release that
        // lock before taking the original ChatStore mutation lock. Reprove
        // key and Arc identity after acquiring the actual original lock.
        let original = {
            let state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
            let active = state.active.as_ref().filter(|active| active.key == key)
                .ok_or(workspace::Failure::Stale)?;
            if !Arc::ptr_eq(&active.store, store) { return Err(workspace::Failure::Stale); }
            Arc::clone(&active.store)
        };
        let _chat = original.0.try_lock().map_err(|_| workspace::Failure::Busy)?;
        let mut state = self.state.lock().map_err(|_| workspace::Failure::Backend)?;
        let active = state.active.as_ref().filter(|active|
            active.key == key && Arc::ptr_eq(&active.store, &original) && Arc::ptr_eq(&active.store, store))
            .ok_or(workspace::Failure::Stale)?;
        let execution = active.execution.as_ref().ok_or(workspace::Failure::Backend)?;
        state.review.check_unstarted(execution)?;
        let slot = self.slot.try_lock().map_err(|_| workspace::Failure::Busy)?;
        // Even an unexpected retained slot blocks retirement. No observed
        // child exit, absence or caller cleanup assertion can reconcile it
        // here; this module has no transport dispatch or retained exit API.
        if slot.retained() { return Err(workspace::Failure::Busy); }
        active.fence.finish_verified_idle().map_err(|_| workspace::Failure::Backend)?;
        let execution = state.active.as_mut().and_then(|active| active.execution.take()).ok_or(workspace::Failure::Stale)?;
        // Exact unstarted token proves no backend ever received this run.
        // If domain retirement unexpectedly fails, keep the fence active.
        state.review.retire_unstarted(execution)?;
        drop(state.active.take());
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use workspace::review::Outcome;
    use std::sync::Arc;

    fn approved(owner: &WorkspaceNativeOwner, tag: &str) -> workspace::RunKey {
        let review = owner.prepare("Read selected report", tag, &[("report.txt", b"budget 7\n")]).ok().unwrap();
        let key = review.key();
        owner.approve(&review, true).unwrap();
        key
    }

    #[test]
    fn real_monotonic_review_keeps_one_absolute_deadline_and_no_dispatch_receipt() {
        let owner = WorkspaceNativeOwner::new().unwrap();
        let store = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        assert_eq!(owner.prepare("Read", "remote:cloud", &[("report.txt", b"x")]).err(), Some(workspace::Failure::InvalidSnapshot));
        let before = AbsoluteInstant::now();
        let key = approved(&owner, "fixture-local:one");
        owner.admit_no_dispatch(&store, shared.clone(), key).unwrap();
        let deadline = owner.deadline(key).unwrap();
        let after = AbsoluteInstant::now();
        assert!(deadline > before);
        assert!(deadline <= after + std::time::Duration::from_millis(90_000));
        assert_eq!(owner.deadline(key), Some(deadline));
        assert!(owner.receipt(key).is_none());
        owner.retire_no_dispatch(&store, key).unwrap();
        assert_eq!(owner.receipt(key).unwrap().outcome, Outcome::Failed(workspace::Failure::Cancelled));
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_ok());
    }

    #[test]
    fn actual_reserved_chat_and_busy_agent_deny_without_consuming_approval() {
        let owner = WorkspaceNativeOwner::new().unwrap();
        let store = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        let key = approved(&owner, "fixture-local:one");
        let ticket = store.1.registry.reserve(1, Snapshot { session_version:1, evidence_version:1, model_version:1 }).unwrap();
        assert_eq!(owner.admit_no_dispatch(&store, shared.clone(), key), Err(workspace::Failure::Busy));
        assert_eq!(store.1.registry.current().unwrap(), Some(ticket));
        assert!(owner.receipt(key).is_none());
        assert_eq!(store.1.registry.cancel(ticket).unwrap(), StopResult::Accepted);
        store.1.registry.expire_reserved(ticket).unwrap();
        let agent = crate::AgentLease::begin(shared.clone()).unwrap();
        assert_eq!(owner.admit_no_dispatch(&store, shared.clone(), key), Err(workspace::Failure::Busy));
        assert!(owner.receipt(key).is_none());
        drop(agent);
        owner.admit_no_dispatch(&store, shared.clone(), key).unwrap();
        owner.retire_no_dispatch(&store, key).unwrap();
    }

    #[test]
    fn exact_workspace_fence_denies_other_owner_agent_and_probe_until_verified_unstarted_retirement() {
        let a = WorkspaceNativeOwner::new().unwrap();
        let b = WorkspaceNativeOwner::new().unwrap();
        let store = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        let ka = approved(&a, "fixture-local:one");
        let kb = approved(&b, "fixture-local:two");
        a.admit_no_dispatch(&store, shared.clone(), ka).unwrap();
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_err());
        assert!(crate::AgentLease::begin(shared.clone()).is_err());
        assert!(crate::AuxiliaryAgentFence::begin(shared.clone()).is_err());
        assert_eq!(b.admit_no_dispatch(&store, shared.clone(), kb), Err(workspace::Failure::Busy));
        assert_eq!(a.retire_no_dispatch(&store, kb), Err(workspace::Failure::Stale));
        assert!(!a.stop(kb));
        {
            let _chat = store.0.lock().unwrap();
            assert!(a.stop(ka)); // Stop does not take the ChatStore lock.
        }
        assert!(a.receipt(ka).is_none());
        a.retire_no_dispatch(&store, ka).unwrap();
        assert!(!a.stop(ka));
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_ok());
        b.admit_no_dispatch(&store, shared.clone(), kb).unwrap();
        b.retire_no_dispatch(&store, kb).unwrap();
    }

    #[test]
    fn unavailable_actual_slot_cannot_drop_exact_fence_or_publish_terminal_receipt() {
        let owner = WorkspaceNativeOwner::new().unwrap();
        let store = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        let key = approved(&owner, "fixture-local:one");
        owner.admit_no_dispatch(&store, shared.clone(), key).unwrap();
        {
            // Actual slot lock unavailable, not a simulated unkillable child.
            let _slot = owner.slot.lock().unwrap();
            assert_eq!(owner.retire_no_dispatch(&store, key), Err(workspace::Failure::Busy));
            assert!(owner.receipt(key).is_none());
            assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_err());
            assert!(crate::AuxiliaryAgentFence::begin(shared.clone()).is_err());
            assert!(crate::AgentLease::begin(shared.clone()).is_err());
        }
        owner.retire_no_dispatch(&store, key).unwrap();
        assert_eq!(owner.receipt(key).unwrap().outcome, Outcome::Failed(workspace::Failure::Cancelled));
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_ok());
    }
    #[test]
    fn foreign_store_cannot_retire_exact_owner_while_original_mutation_lock_is_held() {
        let owner = WorkspaceNativeOwner::new().unwrap();
        let original = Arc::new(ChatStore::default());
        let foreign = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        let key = approved(&owner, "fixture-local:one");
        owner.admit_no_dispatch(&original, shared.clone(), key).unwrap();
        assert!(!Arc::ptr_eq(&original, &foreign));
        assert_eq!(Arc::strong_count(&original), 2);
        {
            let _held_original = original.0.lock().unwrap();
            assert!(foreign.0.try_lock().is_ok());
            assert_eq!(owner.retire_no_dispatch(&foreign, key), Err(workspace::Failure::Stale));
            assert_eq!(owner.retire_no_dispatch(&original, key), Err(workspace::Failure::Busy));
            assert!(owner.receipt(key).is_none());
            assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_err());
            assert!(crate::AuxiliaryAgentFence::begin(shared.clone()).is_err());
        }
        assert_eq!(owner.retire_no_dispatch(&foreign, key), Err(workspace::Failure::Stale));
        assert!(owner.receipt(key).is_none());
        owner.retire_no_dispatch(&original, key).unwrap();
        assert_eq!(Arc::strong_count(&original), 1);
        assert_eq!(owner.receipt(key).unwrap().outcome, Outcome::Failed(workspace::Failure::Cancelled));
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_ok());
    }

    #[test]
    fn stage4_simulated_uncertain_without_exact_child_keeps_fence_and_no_receipt() {
        // Deliberate simulated missing observation, never evidence of a real
        // retained process. No backend or child is launched.
        struct Never;
        impl workspace::Backend for Never {
            fn decide(&mut self, _: &workspace::ModelRequest<'_>) -> Result<Vec<u8>, workspace::Failure> {
                panic!("stopped execution must not dispatch")
            }
        }
        let owner = WorkspaceNativeOwner::new().unwrap();
        let store = Arc::new(ChatStore::default());
        let foreign = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        let key = approved(&owner, "fixture-local:one");
        owner.admit_no_dispatch(&store, shared.clone(), key).unwrap();
        assert!(owner.stop(key));
        {
            let mut state = owner.state.lock().unwrap();
            let execution = state.active.as_mut().unwrap().execution.take().unwrap();
            let executed = execution.run(&mut Never);
            state.review.hold_after_uncertain(executed).unwrap();
        }
        assert!(!owner.slot.lock().unwrap().retained());
        assert_eq!(owner.reconcile_fixture(&foreign, key), Err(workspace::Failure::Stale));
        assert!(!owner.reconcile_fixture(&store, key).unwrap());
        assert_eq!(owner.retire_no_dispatch(&store, key), Err(workspace::Failure::Backend));
        assert!(owner.receipt(key).is_none());
        assert!(!owner.stop(key));
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_err());
        assert!(crate::AuxiliaryAgentFence::begin(shared.clone()).is_err());
    }

    #[test]
    fn stage4_foreign_executed_forged_echo_cannot_clear_original_fence() {
        // Test-only corruption of a foreign returned envelope. No endpoint,
        // model or real child. The original execution is intentionally lost.
        struct Never;
        impl workspace::Backend for Never {
            fn decide(&mut self, _: &workspace::ModelRequest<'_>) -> Result<Vec<u8>, workspace::Failure> {
                panic!("stopped execution must not dispatch")
            }
        }
        let owner = WorkspaceNativeOwner::new().unwrap();
        let store = Arc::new(ChatStore::default());
        let shared = Arc::new(Mutex::new(crate::AgentTaskState::default()));
        let key = approved(&owner, "fixture-local:one");
        owner.admit_no_dispatch(&store, shared.clone(), key).unwrap();
        let mut foreign = ReviewOwner::new_monotonic().unwrap();
        let foreign_review = foreign.prepare("Read other", "fixture-local:one", &[("other.txt", b"other")]).ok().unwrap();
        let foreign_key = foreign_review.key();
        let foreign_stop = foreign.approve(&foreign_review, true).unwrap();
        let foreign_execution = foreign.begin_execution(foreign_key).unwrap();
        assert!(foreign_stop.request(foreign_key));
        let wrong = foreign_execution.run(&mut Never).fixture_echo_wrong_key(key);
        assert_eq!(owner.run_fixture(&store, key, |_execution, _slot, _deadline, _cancel| wrong).err(),
            Some(workspace::Failure::Stale));
        assert!(owner.receipt(key).is_none());
        assert_eq!(owner.retire_no_dispatch(&store, key), Err(workspace::Failure::Backend));
        assert!(!owner.reconcile_fixture(&store, key).unwrap());
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_err());
        assert!(crate::AuxiliaryAgentFence::begin(shared.clone()).is_err());
        assert!(crate::AgentLease::begin(shared.clone()).is_err());
        assert!(owner.stop(key));
        // A local test owner may be dropped; this must not clear blocked
        // state or permit an immediate shared Agent. The dormant production
        // owner is process-lifetime, not droppable by a view or other caller.
        drop(owner);
        assert!(crate::AuxiliaryAgentFence::require_clear(&shared).is_err());
        assert!(crate::AgentLease::begin(shared.clone()).is_err());
    }

}
