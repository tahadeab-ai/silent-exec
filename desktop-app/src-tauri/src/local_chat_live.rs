//! Fixed-loopback local Chat stream and explicit user-managed model discovery.
use super::*;
use std::{sync::atomic::{AtomicU64, Ordering}, time::{Duration, Instant as WallInstant}};
use tauri::{ipc::Channel, Manager};
use tokio::{sync::watch, time::Instant};
#[path = "chat_stream_parser.rs"] mod parser;
#[path = "chat_request_ticket.rs"] mod ticket;
#[path = "chat_owned_transport.rs"] mod transport;
#[cfg(all(test,windows,target_arch="x86_64"))]
#[path = "chat_workspace_llama_candidate.rs"] mod llama_candidate;
// Compiled dormant no-dispatch seam; no Tauri commands or provider calls.
#[allow(dead_code)]
#[path = "agent_readonly_workspace_native.rs"] mod workspace_native;
use parser::StreamAccumulator;
#[cfg(test)]
pub(super) fn length_limit() -> &'static str { parser::LENGTH_LIMIT }
use ticket::{Outcome, Receipt, Snapshot, StopResult, Ticket, TicketRegistry};
use transport::{Failure, Route, TransferSlot};

#[cfg(test)]
pub(super) fn trusted_curl() -> Result<(PathBuf, Option<PathBuf>), String> {
    transport::system_curl().map_err(|_| "Could not resolve trusted system curl.".into())
}
const PORT: u16 = 11434;
const RESERVATION_TTL: Duration = Duration::from_secs(30);
const DEADLINE: Duration = Duration::from_secs(120);

#[derive(Clone)]
struct Reservation {
    ticket: Ticket,
    snapshot: Snapshot,
    session_bytes: Vec<u8>,
    input: String,
    model: String,
    attachment: Option<AttachmentRef>,
    expires: WallInstant,
    cancel: watch::Sender<bool>,
}
#[derive(Default)]
struct ChatModels {
    selected: Option<String>,
    discovered: Vec<String>,
}
#[derive(Default)]
pub(super) struct StreamControl {
    registry: TicketRegistry,
    reservation: Mutex<Option<Reservation>>,
    slot: Mutex<TransferSlot>,
    epoch: AtomicU64,
    models: Mutex<ChatModels>,
    probe_ticket: Mutex<Option<Ticket>>,
}
impl StreamControl {
    pub(super) fn with_initial_model(tag: Option<String>) -> Self {
        // One-time migration hint, not an installed-model assertion and not
        // coupled to subsequent Agent configuration. No network or writes.
        let selected = tag.filter(|tag| validate_chat_tag(tag).is_ok());
        Self { models: Mutex::new(ChatModels { selected, discovered: Vec::new() }), ..Self::default() }
    }
    fn selected(&self) -> Result<Option<String>, String> {
        Ok(self.models.lock().map_err(|_| "Local Chat model state unavailable.")?.selected.clone())
    }
    pub(super) fn ensure_transport_idle(&self) -> Result<(), String> {
        let slot = self.slot.try_lock().map_err(|_| "Local stream cleanup in progress.")?;
        if slot.retained() { return Err("A local request still owns an unverified child. Refresh Models to inspect cleanup.".into()); }
        Ok(())
    }
    fn verified_auxiliary_idle(&self) -> bool {
        matches!(self.registry.current(), Ok(None)) &&
            self.slot.try_lock().is_ok_and(|slot| !slot.retained())
    }
    fn explicit_probe_boundary(&self) -> Result<(), String> {
        // Only explicit model refresh/test can reconcile its own auxiliary
        // child. Never mark another user's active Chat ticket as settled.
        let probe = *self.probe_ticket.lock().map_err(|_| "Local test state unavailable.")?;
        if let Some(ticket) = probe {
            if self.registry.current()? == Some(ticket) {
                let mut slot = self.slot.try_lock().map_err(|_| "Local test cleanup in progress.")?;
                if slot.retained() && !slot.observe_retained_exit() {
                    return Err("Previous local test cleanup remains unverified.".into());
                }
                drop(slot);
                self.settle_failed(ticket)?;
                *self.probe_ticket.lock().map_err(|_| "Local test state unavailable.")? = None;
                return Err("Previous local test cleanup was confirmed. Choose Refresh or Test again.".into());
            }
            *self.probe_ticket.lock().map_err(|_| "Local test state unavailable.")? = None;
        }
        self.ensure_idle()?;
        let mut slot = self.slot.try_lock().map_err(|_| "Local discovery cleanup in progress.")?;
        if slot.retained() {
            if !slot.observe_retained_exit() { return Err("Previous local discovery cleanup remains unverified.".into()); }
            return Err("Previous local discovery cleanup was confirmed. Choose Refresh again.".into());
        }
        Ok(())
    }
    // Caller holds ChatStore.0, so admission and mutation are atomic.
    pub(super) fn ensure_idle(&self) -> Result<(), String> {
        let mut saved = self.reservation.lock().map_err(|_| "Local stream state unavailable.")?;
        if let Some(current) = saved.as_ref() {
            if WallInstant::now() >= current.expires { let _ = self.registry.expire_reserved(current.ticket); }
        }
        if self.registry.current()?.is_some() {
            return Err("A local stream is reserved, active or awaiting cleanup.".into());
        }
        *saved = None;
        Ok(())
    }
    fn reservation(&self, ticket: Ticket) -> Result<Reservation, String> {
        self.reservation.lock().map_err(|_| "Local stream state unavailable.")?
            .as_ref().filter(|r| r.ticket == ticket).cloned().ok_or("Stale stream reservation.".into())
    }
    fn forget_finished(&self, ticket: Ticket) {
        if let Ok(mut saved) = self.reservation.lock() {
            if saved.as_ref().map(|r| r.ticket) == Some(ticket) { *saved = None; }
        }
    }
    fn settle_failed(&self, ticket: Ticket) -> Result<Receipt, String> {
        self.settle_incomplete(ticket, false)
    }
    fn settle_incomplete(&self, ticket: Ticket, capped: bool) -> Result<Receipt, String> {
        let slot = self.slot.try_lock().map_err(|_| "Local stream cleanup in progress.")?;
        if slot.retained() { return Err("Owned child has not exited; request remains blocked.".into()); }
        let receipt = if let Some(receipt) = self.registry.last_receipt(ticket)? { receipt } else if capped { self.registry.settle_incomplete(ticket, true)? } else { self.registry.settle_failure(ticket)? };
        self.forget_finished(ticket);
        Ok(receipt)
    }
}

// All app-owned mutation is under ChatStore.0. A durable request's
// expected history bytes, selected session and prompt must come from the
// same load, so an external A→B→A rewrite cannot select a different prompt
// while comparing against A. This is not an external-writer file lock.
struct Prepared {
    payload: Value,
    omitted: usize,
    attachment: Option<AttachmentReceipt>,
    session_bytes: Vec<u8>,
    expected_history: Option<Vec<u8>>,
}
fn snapshot_bytes(session: &ChatSession, temporary: Option<&TemporaryChat>) -> Result<Vec<u8>, String> {
    serde_json::to_vec(&session_dto(session, temporary)?)
        .map_err(|_| "Could not capture session snapshot.".into())
}
const RENDERER_HISTORY_STALE: &str = "LOCAL_CHAT_HISTORY_STALE";

struct BaselineSize(u64);
impl std::io::Write for BaselineSize {
    fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
        self.0 = self.0.checked_add(bytes.len() as u64).filter(|size| *size <= MAX_FILE)
            .ok_or_else(|| std::io::Error::new(std::io::ErrorKind::InvalidData, "Baseline size limit"))?;
        Ok(bytes.len())
    }
    fn flush(&mut self) -> std::io::Result<()> { Ok(()) }
}

fn bound_renderer_baseline(expected: &[ChatMessage]) -> Result<(), String> {
    // Stream the actual serde JSON size into a counting sink without a
    // second potentially large allocation. Same 8 MiB durable history cap.
    serde_json::to_writer(BaselineSize(0), expected)
        .map_err(|_| "Local Chat history baseline exceeds the supported size.".into())
}

fn verify_renderer_baseline(session: &ChatSession, expected: Option<&[ChatMessage]>) -> Result<(), String> {
    if let Some(expected) = expected {
        // Compare against the very session used for request/snapshot, not
        // a second disk read. The data is already renderer-visible, and
        // this exact comparison avoids digest collision and prefix-only
        // acceptance. Native-owned auxiliary probes have no renderer DTO.
        if expected.len() != session.messages.len() || expected.iter().zip(&session.messages)
            .any(|(a, b)| a.role != b.role || a.content != b.content) {
            return Err(RENDERER_HISTORY_STALE.into());
        }
    }
    Ok(())
}

fn prepare(temp: &mut TemporaryChats, path: &Path, id: u64, model: &str,
    input: &str, reference: Option<AttachmentRef>) -> Result<Prepared, String> {
    prepare_checked(temp, path, id, model, input, reference, None)
}
fn prepare_checked(temp: &mut TemporaryChats, path: &Path, id: u64, model: &str,
    input: &str, reference: Option<AttachmentRef>, expected: Option<&[ChatMessage]>) -> Result<Prepared, String> {
    if id >= TEMP_ID_BASE {
        let entry = temp.find_mut(id).map_err(|err| if expected.is_some() {
            RENDERER_HISTORY_STALE.into()
        } else { err })?;
        verify_renderer_baseline(&entry.session, expected)?;
        if entry.session.messages.len() / 2 >= MAX_TEMP_TURNS {
            return Err("Temporary conversation turn limit reached (100).".into());
        }
        let attachment = reference.map(|r| entry.evidence.prepare_prompt(id, r, input, MAX_CONTEXT)).transpose()?;
        let (payload, omitted) = request_with_attachment(model, &entry.session, input, attachment.as_ref())?;
        let receipt = attachment.map(|p| AttachmentReceipt {
            reference: p.reference(), included_text_bytes: p.included_text_bytes(), source_text_bytes: p.source_text_bytes(),
        });
        Ok(Prepared { payload, omitted, attachment: receipt,
            session_bytes: snapshot_bytes(&entry.session, Some(entry))?, expected_history: None })
    } else {
        if reference.is_some() { return Err("Attachments require a separate temporary conversation.".into()); }
        let history = load(path)?;
        let session = history.sessions.iter().find(|s| s.id == id)
            .ok_or(if expected.is_some() { RENDERER_HISTORY_STALE } else { "Conversation not found." })?;
        verify_renderer_baseline(session, expected)?;
        let (payload, omitted) = request(model, session, input)?;
        Ok(Prepared { payload, omitted, attachment: None,
            session_bytes: snapshot_bytes(session, None)?,
            expected_history: Some(serde_json::to_vec(&history).map_err(|_| "Could not capture durable history.")?) })
    }
}
fn validate_chat_tag(model: &str) -> Result<(), String> {
    if model.trim().is_empty() || model.trim() != model || model.len() > 256 || model.chars().any(char::is_control) {
        return Err("Select an exact local Chat model tag.".into());
    }
    let lower = model.to_ascii_lowercase();
    if lower.ends_with(":cloud") || lower.ends_with("-cloud") {
        return Err("Cloud-backed Ollama models cannot be used in local Chat.".into());
    }
    Ok(())
}
pub(super) fn admission_model(ctl: &StreamControl, selected: &str) -> Result<(), String> {
    validate_chat_tag(selected)?;
    if ctl.selected()?.as_deref() != Some(selected) {
        return Err("The selected Chat model changed. Review and confirm the model again.".into());
    }
    Ok(())
}
fn discovered_tags(body: &Value) -> Result<Vec<String>, String> {
    let items = body.get("models").and_then(Value::as_array).ok_or("Invalid installed model list.")?;
    if items.len() > 512 { return Err("Too many installed models to review safely.".into()); }
    let mut tags = Vec::new();
    for item in items {
        let Some(tag) = item.get("name").and_then(Value::as_str) else { continue; };
        if validate_chat_tag(tag).is_ok() && validate_installed_model(body, tag).is_ok() {
            tags.push(tag.to_owned());
        }
    }
    tags.sort();
    tags.dedup();
    Ok(tags)
}
async fn discover_with_slot(slot: &mut TransferSlot, port: u16) -> Result<Vec<String>, String> {
    let (_cancel, mut rx) = watch::channel(false);
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut body = Vec::new();
    let report = transport::transfer(slot, Route::Tags, port, None, deadline, &mut rx,
        |bytes| { body.extend_from_slice(bytes); Ok(()) }).await;
    if report.result.is_err() || !report.reaped || report.pid.is_none() || slot.retained() {
        return Err("Local model discovery failed or cleanup is unverified. Check Ollama on this computer.".into());
    }
    check_deadline(deadline)?;
    discovered_tags(&unique_json_object(&body)?)
}
#[tauri::command]
pub async fn local_chat_model_selected(app: tauri::AppHandle) -> Result<Option<String>, String> {
    app.state::<ChatStore>().1.selected()
}
#[tauri::command]
pub async fn local_chat_model_discover(app: tauri::AppHandle) -> Result<Vec<String>, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let _guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        let ctl = &store.1;
        ctl.ensure_idle()?;
        ctl.ensure_transport_idle()?;
        let auxiliary = &store.2;
        let fence = crate::AuxiliaryAgentFence::begin(app.state::<crate::AppState>().agent_task.clone())?;
        let result = (|| {
            ctl.models.lock().map_err(|_| "Local Chat model state unavailable.")?.discovered.clear();
            auxiliary.explicit_probe_boundary()?;
            let mut slot = auxiliary.slot.try_lock().map_err(|_| "Local discovery cleanup in progress.")?;
            let tags = tauri::async_runtime::block_on(discover_with_slot(&mut slot, PORT))?;
            drop(slot);
            ctl.models.lock().map_err(|_| "Local Chat model state unavailable.")?.discovered = tags.clone();
            Ok(tags)
        })();
        if auxiliary.verified_auxiliary_idle() { fence.finish_verified_idle()?; }
        result
    }).await.map_err(|_| "Local model discovery task failed.")?
}
#[tauri::command]
pub async fn local_chat_model_select(app: tauri::AppHandle, model: String) -> Result<String, String> {
    let store = app.state::<ChatStore>();
    let _guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
    let ctl = &store.1;
    ctl.ensure_idle()?;
    ctl.ensure_transport_idle()?;
    store.2.ensure_idle()?;
    store.2.ensure_transport_idle()?;
    select_discovered(ctl, model)
}
fn select_discovered(ctl: &StreamControl, model: String) -> Result<String, String> {
    validate_chat_tag(&model)?;
    let mut state = ctl.models.lock().map_err(|_| "Local Chat model state unavailable.")?;
    if !state.discovered.iter().any(|tag| tag == &model) {
        return Err("Refresh the local Chat model list, then select a returned tag.".into());
    }
    state.selected = Some(model.clone());
    Ok(model)
}

fn reserve(temp: &mut TemporaryChats, path: &Path, ctl: &StreamControl, id: u64,
    input: String, model: String, attachment: Option<AttachmentRef>) -> Result<Ticket, String> {
    // Only native-owned synthetic probes/tests use this internal wrapper.
    reserve_checked(temp, path, ctl, id, input, model, attachment, None)
}
fn reserve_checked(temp: &mut TemporaryChats, path: &Path, ctl: &StreamControl, id: u64,
    input: String, model: String, attachment: Option<AttachmentRef>,
    expected: Option<&[ChatMessage]>) -> Result<Ticket, String> {
    ctl.ensure_idle()?;
    ctl.ensure_transport_idle()?;
    if let Some(expected) = expected { bound_renderer_baseline(expected)?; }
    let session_bytes = prepare_checked(temp, path, id, &model, &input, attachment, expected)?.session_bytes;
    let epoch = ctl.epoch.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| v.checked_add(1))
        .map_err(|_| "Local stream reservation versions exhausted.")? + 1;
    let snapshot = Snapshot { session_version: epoch, evidence_version: epoch, model_version: epoch };
    let (cancel, _) = watch::channel(false);
    let mut saved = ctl.reservation.lock().map_err(|_| "Local stream state unavailable.")?;
    let ticket = ctl.registry.reserve(id, snapshot)?;
    *saved = Some(Reservation { ticket, snapshot, session_bytes, input, model, attachment,
        cancel, expires: WallInstant::now() + RESERVATION_TTL });
    Ok(ticket)
}

#[tauri::command]
pub async fn local_chat_stream_reserve(app: tauri::AppHandle, session_id: u64,
    input: String, selected_model: String, trusted_ollama: bool, attachment: Option<AttachmentRef>,
    expected_messages: Vec<ChatMessage>) -> Result<Ticket, String> {
    if !trusted_ollama { return Err("Confirm that you trust your local Ollama server and have disabled its cloud features.".into()); }
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let mut temp = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        store.2.ensure_idle()?;
        store.2.ensure_transport_idle()?;
        crate::AuxiliaryAgentFence::require_clear(&app.state::<crate::AppState>().agent_task)?;
        admission_model(&store.1, &selected_model)?;
        reserve_checked(&mut temp, &history_path(), &store.1, session_id, input, selected_model, attachment,
            Some(&expected_messages))
    }).await.map_err(|_| "Local stream reservation task failed.")?
}

#[derive(Clone, Serialize)]
pub struct StreamDelta { ticket: Ticket, sequence: u64, text: String }
#[derive(Serialize)]
pub struct StreamResult { receipt: Receipt, session: ChatSessionDto }

fn check_deadline(deadline: Instant) -> Result<(), String> {
    if Instant::now() >= deadline { return Err("Local stream deadline exceeded.".into()); }
    Ok(())
}

async fn generate<F>(slot: &mut TransferSlot, port: u16, mut payload: Value,
    model: &str, rx: &mut watch::Receiver<bool>, deadline: Instant, mut preview: F) -> Result<String, String>
where F: FnMut(String) -> Result<(), Failure> {
    let check = |report: transport::Report| -> Result<(), String> {
        if report.result.is_ok() && (!report.reaped || report.pid.is_none()) { return Err("Local stream process exit was not verified.".into()); }
        report.result.map_err(|e| format!("Local Ollama stream failed: {e:?}."))?;
        check_deadline(deadline)
    };
    let mut tags = Vec::new();
    check(transport::transfer(slot, Route::Tags, port, None, deadline, rx, |b| {tags.extend_from_slice(b); Ok(())}).await)?;
    validate_installed_model(&unique_json_object(&tags)?, model)?;
    check_deadline(deadline)?;
    let show = serde_json::to_vec(&json!({"model":model})).map_err(|_| "Could not encode request.")?;
    let mut metadata = Vec::new();
    check(transport::transfer(slot, Route::Show, port, Some(&show), deadline, rx, |b| {metadata.extend_from_slice(b); Ok(())}).await)?;
    validate_model_metadata(&unique_json_object(&metadata)?)?;
    check_deadline(deadline)?;
    payload["stream"] = json!(true);
    let body = serde_json::to_vec(&payload).map_err(|_| "Could not encode request.")?;
    let mut parser = StreamAccumulator::new(model)?;
    check(transport::transfer(slot, Route::Chat, port, Some(&body), deadline, rx, |b| {
        let delta = parser.push(b).map_err(|_| Failure::Parser)?;
        if !delta.is_empty() { preview(delta)?; }
        Ok(())
    }).await)?;
    check_deadline(deadline)?;
    let answer = parser.finish()?;
    check_deadline(deadline)?;
    Ok(answer)
}
fn commit_pair(temp: &mut TemporaryChats, path: &Path, ctl: &StreamControl, reserved: &Reservation,
    expected_history: Option<&[u8]>, omitted: usize, attachment: Option<AttachmentReceipt>,
    answer: String, deadline: Instant) -> Result<StreamResult, String> {
    check_deadline(deadline)?;
    let id = reserved.ticket.session_id;
    // Build candidate session and DTO before crossing the cancellation fence.
    let dto = if id >= TEMP_ID_BASE {
        let entry = temp.find_mut(id)?;
        if snapshot_bytes(&entry.session, Some(entry))? != reserved.session_bytes {
            return Err("Conversation changed; stream was not saved.".into());
        }
        let mut candidate = entry.clone();
        record_exchange(&mut candidate.session, &reserved.input, answer, omitted);
        candidate.last_attachment = attachment;
        let dto = session_dto(&candidate.session, Some(&candidate))?;
        ctl.registry.begin_commit_checked(reserved.ticket, reserved.snapshot, || Instant::now() < deadline)?;
        *entry = candidate;
        dto
    } else {
        let _write_lock = history_write_lock(path)?;
        let mut history = load(path)?;
        let before = history_snapshot(&history)?;
        if expected_history != Some(before.as_slice()) { return Err("History changed; stream was not saved.".into()); }
        let session = history.sessions.iter_mut().find(|s| s.id == id).ok_or("Conversation not found.")?;
        if snapshot_bytes(session, None)? != reserved.session_bytes {
            return Err("Conversation changed; stream was not saved.".into());
        }
        record_exchange(session, &reserved.input, answer, omitted);
        let dto = session_dto(session, None)?;
        ctl.registry.begin_commit_checked(reserved.ticket, reserved.snapshot, || Instant::now() < deadline)?;
        save(path, &history)?;
        dto
    };
    // No await/channel send after successful mutation and before receipt.
    let receipt = ctl.registry.finish(reserved.ticket, Outcome::Committed)?;
    ctl.forget_finished(reserved.ticket);
    Ok(StreamResult { receipt, session: dto })
}
fn run<F, V>(temp: &mut TemporaryChats, path: &Path, ctl: &StreamControl,
    ticket: Ticket, port: u16, preview: F, revalidate_model: V) -> Result<StreamResult, String>
where F: FnMut(String) -> Result<(), Failure>, V: FnOnce() -> Result<(), String> {
    run_until(temp, path, ctl, ticket, port, preview, revalidate_model, Instant::now() + DEADLINE)
}
fn run_until<F, V>(temp: &mut TemporaryChats, path: &Path, ctl: &StreamControl,
    ticket: Ticket, port: u16, preview: F, revalidate_model: V, deadline: Instant) -> Result<StreamResult, String>
where F: FnMut(String) -> Result<(), Failure>, V: FnOnce() -> Result<(), String> {
    let reserved = ctl.reservation(ticket)?;
    let result = (|| {
        if WallInstant::now() >= reserved.expires { return Err("Local stream reservation expired.".into()); }
        check_deadline(deadline)?;
        let Prepared { payload, omitted, attachment, session_bytes, expected_history } =
            prepare(temp, path, ticket.session_id, &reserved.model, &reserved.input, reserved.attachment)?;
        if session_bytes != reserved.session_bytes {
            return Err("Conversation changed; stream was not started.".into());
        }
        check_deadline(deadline)?;
        ctl.registry.begin(ticket, reserved.snapshot)?;
        let mut slot = ctl.slot.try_lock().map_err(|_| "Local stream cleanup in progress.")?;
        let mut rx = reserved.cancel.subscribe();
        let answer = tauri::async_runtime::block_on(generate(&mut slot, port, payload, &reserved.model, &mut rx, deadline, preview))?;
        if slot.retained() { return Err("Owned child has not exited.".into()); }
        drop(slot);
        check_deadline(deadline)?;
        revalidate_model()?;
        check_deadline(deadline)?;
        commit_pair(temp, path, ctl, &reserved, expected_history.as_deref(), omitted, attachment, answer, deadline)
    })();
    if let Err(err) = &result {
        if ctl.registry.current()? == Some(ticket) {
            let _ = ctl.settle_incomplete(ticket, err == parser::LENGTH_LIMIT);
        }
    }
    result
}

#[tauri::command]
pub async fn local_chat_stream_start(app: tauri::AppHandle, ticket: Ticket, channel: Channel<StreamDelta>) -> Result<StreamResult, String> {
    // Synchronous mutex guards live entirely inside owned blocking worker.
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let mut temp = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        let ctl = &store.1;
        let reserved = ctl.reservation(ticket)?;
        // Chat selection is independent of Agent configuration; the
        // ChatStore lock prevents model selection during this ticket.
        if let Err(err) = admission_model(ctl, &reserved.model) {
            if ctl.registry.current()? == Some(ticket) { let _ = ctl.settle_failed(ticket); }
            return Err(err);
        }
        let mut sequence = 0u64;
        run(&mut temp, &history_path(), ctl, ticket, PORT, |text| {
            sequence = sequence.checked_add(1).ok_or(Failure::ResponseLimit)?;
            // Channel::send success is enqueue/IPC acceptance, not a renderer
            // delivery ACK. Explicit Stop and authoritative receipt/reload
            // are the lifecycle contract; a closed renderer may not signal Err.
            channel.send(StreamDelta { ticket, sequence, text }).map_err(|_| Failure::Io)
        }, || admission_model(ctl, &reserved.model))
    }).await.map_err(|_| "Local stream task failed; inspect request status before retrying.")?
}
// Explicit synthetic provider test uses the exact ordinary Chat reservation,
// transport, parser, commit and receipt. Its private temporary session is
// never inserted into visible history; only its unique process ID is spent.
fn run_model_probe(temp: &mut TemporaryChats, path: &Path, chat: &StreamControl,
    ctl: &StreamControl, model: String, port: u16) -> Result<Receipt, String> {
    // Isolate auxiliary ticket/receipts from real Chat. A provider test
    // must never overwrite a user receipt awaiting renderer reconciliation.
    chat.ensure_idle()?;
    chat.ensure_transport_idle()?;
    ctl.explicit_probe_boundary()?;
    admission_model(chat, &model)?;
    let mut scratch = TemporaryChats { entries: Vec::new(), next_id: temp.next_id };
    let session = scratch.create()?;
    temp.next_id = scratch.next_id;
    let mut probe = ctl.probe_ticket.lock().map_err(|_| "Local test state unavailable.")?;
    let ticket = reserve(&mut scratch, path, ctl, session.id,
        "Reply briefly to this synthetic connectivity test.".into(), model.clone(), None)?;
    *probe = Some(ticket);
    drop(probe);
    let result = run(&mut scratch, path, ctl, ticket, port, |_| Ok(()), || admission_model(chat, &model));
    if ctl.registry.current()? != Some(ticket) {
        *ctl.probe_ticket.lock().map_err(|_| "Local test state unavailable.")? = None;
    }
    // A retained child keeps the exact test ticket blocked. An explicit
    // refresh/test can observe its exit and settle; never auto-retry.
    let response = result.map_err(|_| "Local Chat test failed or cleanup is pending. No user history was changed.")?;
    if response.receipt.ticket != ticket || response.receipt.outcome != Outcome::Committed ||
        response.session.id != session.id || response.session.messages.len() != 2 {
        return Err("Local Chat test receipt did not establish a complete text exchange.".into());
    }
    Ok(response.receipt)
}
fn validate_probe_request(ctl: &StreamControl, expected_model: &str, request_id: u64) -> Result<(), String> {
    if request_id == 0 || request_id > (1u64 << 53) - 1 { return Err("Invalid local test request identifier.".into()); }
    admission_model(ctl, expected_model)
}
#[tauri::command]
pub async fn local_chat_model_test(app: tauri::AppHandle, expected_model: String,
    request_id: u64) -> Result<crate::BackendTestResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let mut temp = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        let ctl = &store.1;
        // Bind this request to the explicitly selected renderer tag under
        // the same store admission lock, before creating a probe or child.
        validate_probe_request(ctl, &expected_model, request_id)?;
        let model = expected_model;
        let started = WallInstant::now();
        ctl.ensure_idle()?;
        ctl.ensure_transport_idle()?;
        let fence = crate::AuxiliaryAgentFence::begin(app.state::<crate::AppState>().agent_task.clone())?;
        let result = run_model_probe(&mut temp, &history_path(), ctl, &store.2, model.clone(), PORT);
        if store.2.verified_auxiliary_idle() { fence.finish_verified_idle()?; }
        Ok(crate::BackendTestResult {
            model,
            request_id,
            success: result.is_ok(),
            latency_ms: started.elapsed().as_millis() as u64,
            message: match result {
                Ok(_) => "Fixed-loopback Chat returned a complete text exchange. No user history was changed. This does not prove offline inference or Agent readiness.".into(),
                Err(error) => error,
            },
        })
    }).await.map_err(|_| "Local Chat test task failed.")?
}

fn cancel_request(ctl: &StreamControl, ticket: Ticket) -> Result<StopResult, String> {
    let stopped = ctl.registry.cancel(ticket)?;
    if matches!(stopped, StopResult::Accepted | StopResult::AlreadyRequested) {
        if let Ok(r) = ctl.reservation(ticket) { r.cancel.send_replace(true); }
        // Pre-start cancellation has no child. Active cancellation cannot expire.
        if ctl.registry.expire_reserved(ticket).is_ok() { ctl.forget_finished(ticket); }
    }
    Ok(stopped)
}
#[tauri::command]
pub async fn local_chat_stream_cancel(app: tauri::AppHandle, ticket: Ticket) -> Result<StopResult, String> {
    let store = app.state::<ChatStore>();
    cancel_request(&store.1, ticket)
}
#[tauri::command]
pub async fn local_chat_stream_receipt(app: tauri::AppHandle, ticket: Ticket) -> Result<Option<Receipt>, String> {
    let store = app.state::<ChatStore>();
    if let Ok(_guard) = store.0.try_lock() { let _ = store.1.ensure_idle(); }
    Ok(store.1.registry.last_receipt(ticket)?)
}
#[tauri::command]
pub async fn local_chat_stream_reconcile(app: tauri::AppHandle, ticket: Ticket) -> Result<Option<Receipt>, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let _guard = store.0.try_lock().map_err(|_| "Local stream still active.")?;
        let ctl = &store.1;
        if ctl.registry.current()? != Some(ticket) { return Ok(ctl.registry.last_receipt(ticket)?); }
        let mut slot = ctl.slot.try_lock().map_err(|_| "Local stream cleanup in progress.")?;
        if !slot.retained() || !slot.observe_retained_exit() { return Ok(None); }
        drop(slot);
        Ok(Some(ctl.settle_failed(ticket)?))
    }).await.map_err(|_| "Local stream cleanup check failed.")?
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::{BufRead, BufReader}, net::{TcpListener, TcpStream}, sync::{mpsc, Arc}, thread};
    const MODEL: &str = "fixture:latest";
    const MARKER: &str = "fixture-only-7621";
    static FIXTURE_SEQUENCE: AtomicU64 = AtomicU64::new(0);
    struct FixtureDir(PathBuf);
    impl FixtureDir {
        fn new() -> Self {
            let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
            Self::create_in(&std::env::temp_dir(), stamp, &FIXTURE_SEQUENCE)
        }
        fn name(stamp: u128, serial: u64) -> String {
            format!("silentexec-live-chat-fixture-{}-{stamp}-{serial}", std::process::id())
        }
        fn create_in(parent: &Path, stamp: u128, sequence: &AtomicU64) -> Self {
            // Windows clock resolution can give parallel tests the same stamp.
            // The process-local sequence separates them; only the successful
            // atomic create owns a path. Never adopt or remove an occupied one.
            for _ in 0..64 {
                let serial = sequence.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
                    .expect("fixture sequence exhausted");
                let path = parent.join(Self::name(stamp, serial));
                match fs::create_dir(&path) {
                    Ok(()) => return Self(path),
                    Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                    Err(e) => panic!("fixture directory creation failed: {e}"),
                }
            }
            panic!("fixture directory collision limit reached");
        }
        fn path(&self) -> PathBuf { self.0.join("history.json") }
    }
    impl Drop for FixtureDir {
        fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
    }
    #[test]
    fn fixture_dirs_with_same_stamp_are_unique_and_preserve_occupied_path() {
        let parent = FixtureDir::new();
        let stamp = 7;
        let sequence = AtomicU64::new(0);
        let occupied = parent.0.join(FixtureDir::name(stamp, 0));
        fs::create_dir(&occupied).unwrap();
        fs::write(occupied.join("sentinel"), b"prior fixture").unwrap();

        let first = FixtureDir::create_in(&parent.0, stamp, &sequence);
        assert_eq!(first.0, parent.0.join(FixtureDir::name(stamp, 1)));
        let peers = thread::scope(|scope| {
            let handles: Vec<_> = (0..8).map(|_| {
                let root = &parent.0;
                let sequence = &sequence;
                scope.spawn(move || FixtureDir::create_in(root, stamp, sequence))
            }).collect();
            handles.into_iter().map(|h| h.join().unwrap()).collect::<Vec<_>>()
        });
        let mut paths = std::collections::HashSet::new();
        assert!(paths.insert(first.0.clone()));
        for peer in &peers {
            assert!(paths.insert(peer.0.clone()));
            assert!(peer.0.is_dir());
            assert_ne!(peer.0, occupied);
        }
        assert_eq!(paths.len(), 9);
        drop(peers);
        drop(first);
        assert!(paths.iter().all(|path| !path.exists()));
        assert_eq!(fs::read(occupied.join("sentinel")).unwrap().as_slice(), b"prior fixture");
    }
    fn accept(listener: &TcpListener, route: &str) -> (TcpStream, Value) {
        let deadline = WallInstant::now() + Duration::from_secs(15);
        let mut socket = loop {
            match listener.accept() {
                Ok((socket, peer)) => { assert!(peer.ip().is_loopback()); break socket; }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    assert!(WallInstant::now() < deadline, "fixture accept timeout");
                    thread::sleep(Duration::from_millis(10));
                }
                Err(e) => panic!("fixture accept failed: {e}"),
            }
        };
        socket.set_nonblocking(false).unwrap();
        socket.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        socket.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
        let mut reader = BufReader::new(&mut socket);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        let method = if route == "/api/tags" { "GET" } else { "POST" };
        assert_eq!(line, format!("{method} {route} HTTP/1.1\r\n"));
        let mut length = 0usize;
        let mut total = line.len();
        loop {
            line.clear();
            assert!(reader.read_line(&mut line).unwrap() > 0);
            total += line.len(); assert!(total < 8192);
            if line == "\r\n" { break; }
            let (key, value) = line.split_once(':').unwrap();
            assert!(!key.eq_ignore_ascii_case("authorization"));
            if key.eq_ignore_ascii_case("content-length") { length = value.trim().parse().unwrap(); }
        }
        assert!(length <= 16 * 1024);
        let mut body = vec![0u8; length];
        reader.read_exact(&mut body).unwrap();
        drop(reader);
        let body = if length == 0 { Value::Null } else { serde_json::from_slice(&body).unwrap() };
        (socket, body)
    }
    fn raw_reply(mut socket: TcpStream, status: &str, body: &[u8]) {
        write!(socket, "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len()).unwrap();
        socket.write_all(body).unwrap();
    }
    fn reply(socket: TcpStream, value: Value) {
        raw_reply(socket, "200 OK", &serde_json::to_vec(&value).unwrap());
    }
    fn frame(text: &str, done: bool) -> Vec<u8> {
        let mut v = json!({"model":MODEL,"message":{"role":"assistant","content":text},"done":done});
        if done {v["done_reason"] = json!("stop");}
        let mut bytes = serde_json::to_vec(&v).unwrap(); bytes.push(b'\n'); bytes
    }
    fn chunk(socket: &mut TcpStream, bytes: &[u8]) {
        write!(socket, "{:x}\r\n", bytes.len()).unwrap();
        socket.write_all(bytes).unwrap(); socket.write_all(b"\r\n").unwrap();
    }
    fn serve_tags(listener: &TcpListener) {
        let (tags, body) = accept(listener, "/api/tags"); assert_eq!(body, Value::Null);
        reply(tags, json!({"models":[{"name":MODEL,"model":MODEL,"size":1,"digest":"a".repeat(64)}]}));
    }
    fn serve_show(listener: &TcpListener) {
        let (show, body) = accept(listener, "/api/show"); assert_eq!(body["model"], MODEL);
        reply(show, json!({"details":{"format":"gguf"},"model_info":{"fixture":1},"capabilities":["completion"]}));
    }
    fn serve(listener: TcpListener, selected_file: bool, abort: bool, preview: mpsc::Receiver<()>) {
        serve_tags(&listener); serve_show(&listener);
        let (mut chat, body) = accept(&listener, "/api/chat");
        assert_eq!(body["model"], MODEL); assert_eq!(body["stream"], true);
        assert_eq!(body.to_string().contains(MARKER), selected_file);
        chat.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n").unwrap();
        chunk(&mut chat, &frame("أهلاً", false));
        // The real generate callback must receive the first delta before the
        // synthetic listener sends a terminal frame.
        preview.recv_timeout(Duration::from_secs(10)).unwrap();
        if abort {
            let mut one = [0u8; 1];
            assert!(match chat.read(&mut one) {
                Ok(0) => true,
                Err(e) => matches!(e.kind(), std::io::ErrorKind::ConnectionReset | std::io::ErrorKind::ConnectionAborted),
                _ => false,
            });
        } else {
            chunk(&mut chat, &frame(if selected_file { MARKER } else { " world" }, true));
            chat.write_all(b"0\r\n\r\n").unwrap();
        }
    }
    fn listener() -> (TcpListener, u16) {
        let l = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        l.set_nonblocking(true).unwrap();
        let port = l.local_addr().unwrap().port(); (l, port)
    }

    #[test]
    fn explicit_chat_model_selection_is_independent_and_filters_unverified_tags() {
        let ctl = StreamControl::with_initial_model(Some("legacy-agent:2b".into()));
        assert!(admission_model(&ctl, "legacy-agent:2b").is_ok());
        let body = json!({"models":[
            {"name":MODEL,"model":MODEL,"size":1,"digest":"a".repeat(64)},
            {"name":"bad:cloud","size":1,"digest":"a".repeat(64)},
            {"name":"remote","size":1,"digest":"a".repeat(64),"remote_host":"https://example.invalid"},
            {"name":"dup","size":1,"digest":"a".repeat(64)},
            {"name":"dup","size":1,"digest":"a".repeat(64)},
            {"name":"duplicate-conflict","size":1,"digest":"a".repeat(64)},
            {"name":"duplicate-conflict","model":"other","size":1,"digest":"a".repeat(64)},
            {"name":"malformed-model","model":null,"size":1,"digest":"a".repeat(64)},
            {"name":"missing-digest","size":1}
        ]});
        let tags = discovered_tags(&body).unwrap();
        assert_eq!(tags, vec![MODEL.to_owned()]);
        assert!(select_discovered(&ctl, MODEL.into()).is_err());
        ctl.models.lock().unwrap().discovered = tags;
        assert_eq!(select_discovered(&ctl, MODEL.into()).unwrap(), MODEL);
        assert!(admission_model(&ctl, "legacy-agent:2b").is_err());
        assert!(admission_model(&ctl, MODEL).is_ok());
        assert!(select_discovered(&ctl, "remote".into()).is_err());
        assert!(discovered_tags(&json!({"models":vec![json!({});513]})).is_err());
    }

    #[test]
    fn explicit_model_test_request_must_match_selection_before_dispatch() {
        let ctl = StreamControl::with_initial_model(Some(MODEL.into()));
        assert!(validate_probe_request(&ctl, MODEL, 1).is_ok());
        assert!(validate_probe_request(&ctl, "stale:tag", 2).is_err());
        assert!(validate_probe_request(&ctl, MODEL, 0).is_err());
        assert!(validate_probe_request(&ctl, MODEL, 1u64 << 53).is_err());
        assert!(validate_probe_request(&StreamControl::default(), MODEL, 1).is_err());
        assert!(ctl.registry.current().unwrap().is_none());
        assert!(!ctl.slot.lock().unwrap().retained());
    }

    #[test]
    fn explicit_model_discovery_uses_owned_bounded_loopback_only() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();
        let worker = thread::spawn(move || serve_tags(&listener));
        let mut slot = TransferSlot::default();
        let result = tauri::async_runtime::block_on(discover_with_slot(&mut slot, port)).unwrap();
        assert_eq!(result, vec![MODEL.to_owned()]);
        assert!(!slot.retained());
        worker.join().unwrap();
    }

    #[test]
    fn explicit_model_test_uses_chat_stream_receipt_without_user_history() {
        let fixture = FixtureDir::new();
        let path = fixture.path();
        let mut history = History::default();
        create_session(&mut history).unwrap();
        save(&path, &history).unwrap();
        let before = fs::read(&path).unwrap();
        let mut temporary = TemporaryChats::default();
        let existing = temporary.create().unwrap();
        let ctl = StreamControl::with_initial_model(Some(MODEL.into()));
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();
        let worker = thread::spawn(move || {
            serve_tags(&listener);
            serve_show(&listener);
            let (chat, body) = accept(&listener, "/api/chat");
            assert_eq!(body["model"], MODEL);
            assert_eq!(body["stream"], true);
            assert!(body.to_string().contains("synthetic connectivity test"));
            let mut frames = frame("Ready", false);
            frames.extend(frame("", true));
            raw_reply(chat, "200 OK", &frames);
        });
        let probe = StreamControl::default();
        let prior = ctl.registry.reserve(existing.id, Snapshot {session_version:1,evidence_version:1,model_version:1}).unwrap();
        let prior_receipt = ctl.registry.settle_failure(prior).unwrap();
        let receipt = run_model_probe(&mut temporary, &path, &ctl, &probe, MODEL.into(), port).unwrap();
        assert_eq!(ctl.registry.last_receipt(prior).unwrap(), Some(prior_receipt));
        assert_eq!(receipt.outcome, Outcome::Committed);
        assert_ne!(receipt.ticket.session_id, existing.id);
        assert_eq!(probe.registry.last_receipt(receipt.ticket).unwrap(), Some(receipt));
        assert!(probe.probe_ticket.lock().unwrap().is_none());
        assert!(!probe.slot.lock().unwrap().retained());
        assert_eq!(temporary.entries.len(), 1);
        assert!(temporary.entries[0].session.messages.is_empty());
        assert_eq!(fs::read(&path).unwrap(), before);
        worker.join().unwrap();
    }

    #[test]
    fn auxiliary_boundary_reconciles_only_its_explicit_probe_ticket() {
        let ctl = StreamControl::default();
        let ticket = ctl.registry.reserve(TEMP_ID_BASE, Snapshot {
            session_version:1,evidence_version:1,model_version:1 }).unwrap();
        assert!(ctl.explicit_probe_boundary().is_err());
        assert_eq!(ctl.registry.current().unwrap(), Some(ticket));
        assert!(ctl.registry.last_receipt(ticket).unwrap().is_none());
        *ctl.probe_ticket.lock().unwrap() = Some(ticket);
        assert!(ctl.explicit_probe_boundary().is_err()); // explicit acknowledgement, not automatic retry
        assert_eq!(ctl.registry.current().unwrap(), None);
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap(), Some(Receipt { ticket, outcome: Outcome::Failed }));
        assert!(ctl.explicit_probe_boundary().is_ok());
    }

    #[test]
    fn explicit_model_test_rejects_remote_metadata_with_failed_receipt() {
        let fixture = FixtureDir::new();
        let path = fixture.path();
        let mut history = History::default();
        create_session(&mut history).unwrap();
        save(&path, &history).unwrap();
        let before = fs::read(&path).unwrap();
        let mut temporary = TemporaryChats::default();
        let existing = temporary.create().unwrap();
        let ctl = StreamControl::with_initial_model(Some(MODEL.into()));
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();
        let worker = thread::spawn(move || {
            let (tags, body) = accept(&listener, "/api/tags");
            assert_eq!(body, Value::Null);
            reply(tags, json!({"models":[{"name":MODEL,"size":1,"digest":"a".repeat(64),
                "remote_host":"https://example.invalid"}]}));
        });
        let ticket = Ticket { session_id: existing.id + 1, request_id: 1 };
        let probe = StreamControl::default();
        assert!(run_model_probe(&mut temporary, &path, &ctl, &probe, MODEL.into(), port).is_err());
        assert_eq!(probe.registry.last_receipt(ticket).unwrap(), Some(Receipt { ticket, outcome: Outcome::Failed }));
        assert!(probe.probe_ticket.lock().unwrap().is_none());
        assert!(!probe.slot.lock().unwrap().retained());
        assert_eq!(temporary.entries.len(), 1);
        assert!(temporary.entries[0].session.messages.is_empty());
        assert_eq!(fs::read(&path).unwrap(), before);
        worker.join().unwrap();
    }

    #[test]
    fn renderer_baseline_denies_intervening_append_and_same_length_change_before_reserve() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut history = History::default();
        let id = create_session(&mut history).unwrap().id;
        exchange(&mut history, id, MODEL, "prior question", |_| Ok("prior answer".into())).unwrap();
        save(&path, &history).unwrap();
        let stale = history.sessions[0].messages.clone();

        // A second cooperating app instance saves the same user input that
        // the first renderer is about to Send, before native reservation.
        {
            let _second_writer = history_write_lock(&path).unwrap();
            let mut changed = load(&path).unwrap();
            exchange(&mut changed, id, MODEL, "question", |_| Ok("external answer".into())).unwrap();
            save(&path, &changed).unwrap();
        }
        let external_bytes = fs::read(&path).unwrap();
        let current = load(&path).unwrap().sessions[0].messages.clone();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let mut same_length_mismatch = current.clone();
        same_length_mismatch[1].content = "old different answer".into();
        for baseline in [&stale, &same_length_mismatch] {
            let error = reserve_checked(&mut temp, &path, ctl, id, "question".into(), MODEL.into(),
                None, Some(baseline)).err().unwrap();
            assert_eq!(error, RENDERER_HISTORY_STALE);
            assert!(ctl.registry.current().unwrap().is_none());
            assert!(ctl.reservation.lock().unwrap().is_none());
            assert_eq!(ctl.epoch.load(Ordering::Relaxed), 0);
            assert!(!ctl.slot.lock().unwrap().retained());
            assert_eq!(fs::read(&path).unwrap(), external_bytes);
        }
        let oversized = vec![ChatMessage { role: Role::User, content: "x".repeat(MAX_FILE as usize) }];
        assert!(bound_renderer_baseline(&oversized).is_err());

        // A fresh renderer explicitly reviews the loaded history and sends
        // once. It may use the same input text; the resulting pair is new.
        let ticket = reserve_checked(&mut temp, &path, ctl, id, "question".into(), MODEL.into(),
            None, Some(&current)).unwrap();
        let (listener, port) = listener();
        thread::scope(|scope| {
            let server = scope.spawn(move || {
                serve_tags(&listener); serve_show(&listener);
                let (chat, body) = accept(&listener, "/api/chat");
                assert!(body.to_string().contains("external answer"));
                raw_reply(chat, "200 OK", &frame("fresh answer", true));
            });
            let result = run(&mut temp, &path, ctl, ticket, port, |_| Ok(()), || Ok(())).unwrap();
            assert_eq!(result.receipt.outcome, Outcome::Committed);
            assert_eq!(result.session.messages.len(), current.len() + 2);
            assert_eq!(result.session.messages.last().unwrap().content, "fresh answer");
            server.join().unwrap();
        });
        let saved = load(&path).unwrap();
        let messages = &saved.sessions[0].messages;
        assert_eq!(messages.len(), current.len() + 2);
        assert!(messages[..current.len()].iter().zip(&current)
            .all(|(a,b)| a.role == b.role && a.content == b.content));
        assert_eq!(messages[current.len()].content, "question");
        assert_eq!(messages[current.len()+1].content, "fresh answer");
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Committed);
    }

    #[test]
    fn durable_real_stream_commits_full_pair_then_receipt_survives_result_drop() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
        assert!(ctl.ensure_idle().is_err());
        let (listener, port) = listener(); let (tx, rx) = mpsc::channel();
        thread::scope(|scope| {
            let server = scope.spawn(move || serve(listener, false, false, rx));
            let mut first = true;
            let result = run(&mut temp, &path, ctl, ticket, port, |delta| {
                if first { assert_eq!(delta, "أهلاً"); first = false; tx.send(()).unwrap(); }
                Ok(())
            }, || Ok(())).unwrap();
            assert_eq!(result.receipt.outcome, Outcome::Committed);
            assert_eq!(result.session.messages.len(), 2);
            drop(result); // Final renderer result is intentionally not consumed further.
            server.join().unwrap();
        });
        let h = load(&path).unwrap(); assert_eq!(h.sessions[0].messages.len(), 2);
        assert_eq!(h.sessions[0].messages[1].content, "أهلاً world");
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Committed);
        assert_eq!(ctl.registry.cancel(ticket).unwrap(), StopResult::Finished(Outcome::Committed));
    }

    #[test]
    fn temporary_real_stream_cancel_and_channel_failure_then_retry_never_touch_disk() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); create_session(&mut h).unwrap(); save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let id = temp.create().unwrap().id;
        let reference = temp.add(id, "fixture.txt", MARKER.as_bytes()).unwrap().attachments[0].reference;
        for mode in [0, 1, 2] {
            let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), Some(reference)).unwrap();
            let (listener, port) = listener(); let (tx, rx) = mpsc::channel();
            thread::scope(|scope| {
                let server = scope.spawn(move || serve(listener, true, mode != 2, rx));
                let mut first = true;
                let result = run(&mut temp, &path, ctl, ticket, port, |_| {
                    if first {
                        first = false; tx.send(()).unwrap();
                        if mode == 0 {
                            assert_eq!(cancel_request(ctl, ticket).unwrap(), StopResult::Accepted);
                        } else if mode == 1 {
                            // Simulated Tauri Channel send error at the exact callback seam.
                            return Err(Failure::Io);
                        }
                    }
                    Ok(())
                }, || Ok(()));
                server.join().unwrap();
                if mode == 2 { assert_eq!(result.unwrap().session.messages.len(), 2); }
                else { assert!(result.is_err()); assert!(temp.find_mut(id).unwrap().session.messages.is_empty()); }
            });
            let expected = match mode {0 => Outcome::Cancelled, 1 => Outcome::Failed, _ => Outcome::Committed};
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, expected);
            assert_eq!(temp.find_mut(id).unwrap().evidence.metadata(id).unwrap()[0].reference, reference);
            assert_eq!(fs::read(&path).unwrap(), saved);
            assert_eq!(fs::read_dir(&dir.0).unwrap().count(), 1);
        }
        let entry = temp.find_mut(id).unwrap();
        assert!(entry.session.messages[1].content.contains(MARKER));
        assert_eq!(entry.last_attachment.as_ref().unwrap().reference, reference);
        assert!(!String::from_utf8(saved).unwrap().contains(MARKER));
    }
    #[test]
    fn temporary_real_stream_reselects_csv_and_removal_keeps_only_prior_quotes() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let durable_id = create_session(&mut h).unwrap().id;
        save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let id = temp.create().unwrap().id;
        let other_id = temp.create().unwrap().id;
        const SOURCE: &str = "sku,notes\nA1,بيانات fixture-raw-not-quoted";
        const QUESTION: [&str; 3] = ["Read the row", "Repeat the row", "What was quoted earlier?"];
        const ANSWER: [&str; 3] = ["Row A1", "Row A1 again", "Earlier quote: A1"];
        let imported = temp.add(id, "fixture.csv", SOURCE.as_bytes()).unwrap();
        let reference = imported.attachments[0].reference;
        assert_eq!(imported.attachments[0].text_bytes, SOURCE.len());
        assert!(!serde_json::to_string(&imported).unwrap().contains("fixture-raw-not-quoted"));
        assert!(reserve(&mut temp, &path, ctl, other_id, "wrong session".into(), MODEL.into(), Some(reference)).is_err());
        assert!(reserve(&mut temp, &path, ctl, durable_id, "wrong kind".into(), MODEL.into(), Some(reference)).is_err());
        assert!(ctl.registry.current().unwrap().is_none());
        for turn in 0..3 {
            let selected = if turn == 2 {
                temp.remove(id, reference).unwrap();
                assert!(reserve(&mut temp, &path, ctl, id, "stale file".into(), MODEL.into(), Some(reference)).is_err());
                assert!(ctl.registry.current().unwrap().is_none());
                None
            } else { Some(reference) };
            let ticket = reserve(&mut temp, &path, ctl, id, QUESTION[turn].into(), MODEL.into(), selected).unwrap();
            let (listener, port) = listener(); let (tx, rx) = mpsc::channel();
            thread::scope(|scope| {
                let server = scope.spawn(move || {
                    serve_tags(&listener); serve_show(&listener);
                    let (mut chat, body) = accept(&listener, "/api/chat");
                    assert_eq!(body["model"], MODEL);
                    assert_eq!(body["stream"], true);
                    assert!(body.get("tools").is_none());
                    let messages = body["messages"].as_array().unwrap();
                    let start = if selected.is_some() { 1 } else { 0 };
                    assert_eq!(messages.len(), start + 2 * turn + 1);
                    for previous in 0..turn {
                        assert_eq!(messages[start + previous * 2], json!({"role":"user","content":QUESTION[previous]}));
                        assert_eq!(messages[start + previous * 2 + 1], json!({"role":"assistant","content":ANSWER[previous]}));
                    }
                    let last = messages.last().unwrap();
                    assert_eq!(last["role"], "user");
                    if selected.is_some() {
                        assert_eq!(messages[0]["role"], "system");
                        let payload: Value = serde_json::from_str(last["content"].as_str().unwrap()).unwrap();
                        assert_eq!(payload["question"], QUESTION[turn]);
                        assert_eq!(payload["attachment"], json!({"kind":"csv_text","source_text_bytes":SOURCE.len(),
                            "included_text_bytes":SOURCE.len(),"truncated":false,"text":SOURCE}));
                    } else {
                        assert_eq!(last["content"], QUESTION[turn]);
                        assert!(!body.to_string().contains("fixture-raw-not-quoted"));
                    }
                    chat.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n").unwrap();
                    chunk(&mut chat, &frame(ANSWER[turn], false));
                    rx.recv_timeout(Duration::from_secs(10)).unwrap();
                    chunk(&mut chat, &frame("", true));
                    chat.write_all(b"0\r\n\r\n").unwrap();
                });
                let mut first = true;
                let result = run(&mut temp, &path, ctl, ticket, port, |delta| {
                    if first { assert_eq!(delta, ANSWER[turn]); first = false; tx.send(()).unwrap(); }
                    Ok(())
                }, || Ok(())).unwrap();
                assert_eq!(result.receipt.outcome, Outcome::Committed);
                assert_eq!(result.session.messages.len(), 2 * (turn + 1));
                assert_eq!(result.session.messages.last().unwrap().content, ANSWER[turn]);
                if selected.is_some() {
                    let receipt = result.session.last_attachment.unwrap();
                    assert_eq!(receipt.reference, reference);
                    assert_eq!(receipt.source_text_bytes, SOURCE.len());
                    assert_eq!(receipt.included_text_bytes, SOURCE.len());
                } else {
                    assert!(result.session.last_attachment.is_none());
                    assert!(result.session.attachments.is_empty());
                }
                server.join().unwrap();
            });
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Committed);
            assert_eq!(fs::read(&path).unwrap(), saved);
            assert_eq!(fs::read_dir(&dir.0).unwrap().count(), 1);
        }
        assert!(temp.find_mut(other_id).unwrap().session.messages.is_empty());
        temp.close(id).unwrap();
        assert!(temp.find_mut(id).is_err());
        assert!(TemporaryChats::default().entries.is_empty());
        assert_eq!(fs::read(&path).unwrap(), saved);
        assert!(!String::from_utf8(saved).unwrap().contains("fixture-raw-not-quoted"));
    }

    #[test]
    fn real_stream_model_revalidation_failure_keeps_durable_history() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
        let (listener, port) = listener(); let (tx, rx) = mpsc::channel();
        thread::scope(|scope| {
            let server = scope.spawn(move || serve(listener, false, false, rx));
            let mut first = true;
            let result = run(&mut temp, &path, ctl, ticket, port, |_| {
                if first { first = false; tx.send(()).unwrap(); }
                Ok(())
            }, || Err("synthetic selected-model change".into()));
            assert!(result.is_err()); server.join().unwrap();
        });
        assert_eq!(fs::read(&path).unwrap(), saved);
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
    }

    #[test]
    fn late_successful_preview_or_model_revalidation_cannot_save() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        for delay_preview in [true, false] {
            let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
            let (listener, port) = listener(); let (tx, rx) = mpsc::channel();
            let deadline = Instant::now() + Duration::from_secs(5);
            let sleep_past = || thread::sleep(deadline.saturating_duration_since(Instant::now()) + Duration::from_millis(100));
            let mut first = true;
            let mut revalidated = false;
            thread::scope(|scope| {
                let server = scope.spawn(move || serve(listener, false, false, rx));
                let result = run_until(&mut temp, &path, ctl, ticket, port, |_| {
                    if first {
                        first = false; tx.send(()).unwrap();
                        if delay_preview { sleep_past(); }
                    }
                    Ok(())
                }, || {
                    revalidated = true;
                    if !delay_preview { sleep_past(); }
                    Ok(())
                }, deadline);
                assert!(result.is_err());
                server.join().unwrap();
            });
            assert!(!first, "must reach the real preview callback");
            if !delay_preview { assert!(revalidated, "must reach final revalidation"); }
            assert_eq!(fs::read(&path).unwrap(), saved);
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
            assert!(!ctl.slot.lock().unwrap().retained());
        }
    }

    #[test]
    fn valid_terminal_body_with_redirect_status_is_never_committed() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
        let (listener, port) = listener();
        thread::scope(|scope| {
            let server = scope.spawn(move || {
                serve_tags(&listener); serve_show(&listener);
                let (chat, _) = accept(&listener, "/api/chat");
                raw_reply(chat, "302 Found", &frame("otherwise valid", true));
            });
            let result = run(&mut temp, &path, ctl, ticket, port, |_| Ok(()), || Ok(()));
            assert!(result.err().unwrap().contains("Http")); server.join().unwrap();
        });
        assert_eq!(fs::read(&path).unwrap(), saved);
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
    }

    #[test]
    fn duplicate_metadata_rejected_before_any_chat_request() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        for find_remote_in_tags in [true, false] {
            let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
            let (listener, port) = listener();
            thread::scope(|scope| {
                let server = scope.spawn(move || {
                    if find_remote_in_tags {
                        let (socket, _) = accept(&listener, "/api/tags");
                        let body = format!(r#"{{"models":[{{"name":"{MODEL}","model":"{MODEL}","size":1,"digest":"{}","remote_host":"remote","remote_host":null}}]}}"#, "a".repeat(64));
                        raw_reply(socket, "200 OK", body.as_bytes());
                    } else {
                        serve_tags(&listener);
                        let (socket, _) = accept(&listener, "/api/show");
                        raw_reply(socket, "200 OK", br#"{"details":{"format":"gguf"},"model_info":{"fixture":1},"capabilities":["completion"],"remote_model":"remote","remote_model":null}"#);
                    }
                    // Keep listener open until run returns and use a separate
                    // synchronization below; this fixture only serves metadata.
                    listener
                });
                let result = run_until(&mut temp, &path, ctl, ticket, port, |_| panic!("unexpected Chat preview"), || Ok(()), Instant::now() + Duration::from_secs(10));
                let listener = server.join().unwrap();
                assert!(result.err().unwrap().contains("ambiguous JSON"));
                assert!(matches!(listener.accept(), Err(e) if e.kind() == std::io::ErrorKind::WouldBlock));
            });
            assert_eq!(fs::read(&path).unwrap(), saved);
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
        }
    }

    #[test]
    fn externally_requested_stop_interrupts_stalled_metadata_in_hosted_blocking_worker() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        let store = Arc::new(ChatStore::default());
        let ticket = reserve(&mut store.0.lock().unwrap(), &path, &store.1, id, "question".into(), MODEL.into(), None).unwrap();
        let (listener, port) = listener();
        let (tx, rx) = mpsc::channel();
        let server = thread::spawn(move || {
            let (mut socket, _) = accept(&listener, "/api/tags");
            tx.send(()).unwrap();
            let mut one = [0u8; 1];
            assert!(match socket.read(&mut one) {
                Ok(0) => true,
                Err(e) => matches!(e.kind(), std::io::ErrorKind::ConnectionReset | std::io::ErrorKind::ConnectionAborted),
                _ => false,
            });
        });
        let stopping = Arc::clone(&store);
        let stopper = thread::spawn(move || {
            rx.recv_timeout(Duration::from_secs(10)).unwrap();
            assert_eq!(cancel_request(&stopping.1, ticket).unwrap(), StopResult::Accepted);
        });
        let worker = Arc::clone(&store); let worker_path = path.clone();
        // Production's owned blocking worker and nested runtime block_on,
        // not a real Tauri AppHandle, command or renderer Channel test.
        let result = tauri::async_runtime::block_on(async move {
            tauri::async_runtime::spawn_blocking(move || {
                let mut temp = worker.0.lock().unwrap();
                run(&mut temp, &worker_path, &worker.1, ticket, port,
                    |_| panic!("unexpected Chat preview"), || Ok(()))
            }).await.unwrap()
        });
        stopper.join().unwrap(); server.join().unwrap();
        assert!(result.is_err());
        assert_eq!(store.1.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Cancelled);
        assert!(!store.1.slot.lock().unwrap().retained());
        assert_eq!(fs::read(&path).unwrap(), saved);
    }

    #[test]
    fn save_failure_after_commit_fence_keeps_prior_history_and_failed_receipt() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let saved = fs::read(&path).unwrap();
        // All 100 synthetic temp-path candidates occupied. Existing save
        // must fail before rename, without overwriting any fixture bytes.
        for nonce in 0..100 {
            fs::write(path.with_extension(format!("{}.{}.tmp", std::process::id(), nonce)), b"occupied").unwrap();
        }
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
        let (listener, port) = listener(); let (tx, rx) = mpsc::channel();
        thread::scope(|scope| {
            let server = scope.spawn(move || serve(listener, false, false, rx));
            let mut first = true;
            let result = run(&mut temp, &path, ctl, ticket, port, |_| {
                if first { first = false; tx.send(()).unwrap(); }
                Ok(())
            }, || Ok(()));
            assert!(result.err().unwrap().contains("Could not create temporary chat history"));
            server.join().unwrap();
        });
        assert_eq!(fs::read(&path).unwrap(), saved);
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
        for nonce in 0..100 {
            assert_eq!(fs::read(path.with_extension(format!("{}.{}.tmp", std::process::id(), nonce))).unwrap(), b"occupied");
        }
    }


    #[test]
    fn durable_request_and_compare_share_one_snapshot_preserve_external_observed_change() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default();
        let id = create_session(&mut h).unwrap().id;
        let other = create_session(&mut h).unwrap().id;
        exchange(&mut h, id, MODEL, "prior selected", |_| Ok("red".into())).unwrap();
        exchange(&mut h, other, MODEL, "other private", |_| Ok("blue".into())).unwrap();
        save(&path, &h).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let prepared = prepare(&mut temp, &path, id, MODEL, "follow up", None).unwrap();
        let snapshot: History = serde_json::from_slice(prepared.expected_history.as_ref().unwrap()).unwrap();
        let selected = snapshot.sessions.iter().find(|s| s.id == id).unwrap();
        assert_eq!(snapshot_bytes(selected, None).unwrap(), prepared.session_bytes);
        assert_eq!(request(MODEL, selected, "follow up").unwrap().0, prepared.payload);
        let ticket = reserve(&mut temp, &path, ctl, id, "follow up".into(), MODEL.into(), None).unwrap();
        let (listener, port) = listener();
        let mut external_bytes = Vec::new();
        thread::scope(|scope| {
            let server = scope.spawn(move || {
                serve_tags(&listener); serve_show(&listener);
                let (chat, body) = accept(&listener, "/api/chat");
                assert!(body.to_string().contains("prior selected"));
                assert!(!body.to_string().contains("other private"));
                raw_reply(chat, "200 OK", &frame("red", true));
            });
            let result = run(&mut temp, &path, ctl, ticket, port, |_| Ok(()), || {
                // A cooperating second app can mutate a different session
                // during inference; the later stale commit must fail.
                let _second_writer = history_write_lock(&path)?;
                let mut changed = load(&path)?;
                exchange(&mut changed, other, MODEL, "external edit", |_| Ok("preserve".into()))?;
                save(&path, &changed)?;
                external_bytes = fs::read(&path).unwrap();
                Ok(())
            });
            assert!(result.err().unwrap().contains("History changed"));
            server.join().unwrap();
        });
        assert!(!external_bytes.is_empty());
        assert_eq!(fs::read(&path).unwrap(), external_bytes);
        assert_eq!(load(&path).unwrap().sessions.iter().find(|s| s.id == id).unwrap().messages.len(), 2);
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
    }


    #[test]
    fn capped_real_stream_preserves_preview_but_never_records_durable_or_temporary_turn() {
        let dir = FixtureDir::new(); let path = dir.path();
        let mut h = History::default(); let durable = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let before = fs::read(&path).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let temporary = temp.create().unwrap().id;
        for (id, visible) in [(durable, true), (temporary, true), (durable, false), (temporary, false)] {
            let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), MODEL.into(), None).unwrap();
            let (listener, port) = listener();
            let mut preview = String::new();
            thread::scope(|scope| {
                let server = scope.spawn(move || {
                    serve_tags(&listener); serve_show(&listener);
                    let (chat, _) = accept(&listener, "/api/chat");
                    let mut frames = if visible { frame("partial", false) } else { Vec::new() };
                    let mut capped = json!({"model":MODEL,"done":true,"done_reason":"length",
                        "message":{"role":"assistant","content":if visible { " final" } else { "" }}}).to_string().into_bytes();
                    capped.push(b'\n');
                    frames.extend(capped);
                    raw_reply(chat, "200 OK", &frames);
                });
                let result = run(&mut temp, &path, ctl, ticket, port, |delta| {
                    preview.push_str(&delta);
                    Ok(())
                }, || panic!("capped reply must never reach commit preparation"));
                assert_eq!(result.err().unwrap(), parser::LENGTH_LIMIT);
                server.join().unwrap();
            });
            assert_eq!(preview, if visible { "partial final" } else { "" });
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::LengthLimited);
            assert_eq!(fs::read(&path).unwrap(), before);
            assert!(temp.find_mut(temporary).unwrap().session.messages.is_empty());
        }
    }

    #[test]
    fn expired_final_commit_fence_does_not_consume_stop_authority() {
        let registry = TicketRegistry::default();
        let snapshot = Snapshot { session_version: 1, evidence_version: 1, model_version: 1 };
        let ticket = registry.reserve(7, snapshot).unwrap();
        registry.begin(ticket, snapshot).unwrap();
        assert!(registry.begin_commit_checked(ticket, snapshot, || false).is_err());
        assert_eq!(registry.cancel(ticket).unwrap(), StopResult::Accepted);
        assert_eq!(registry.settle_failure(ticket).unwrap().outcome, Outcome::Cancelled);
    }

    mod readonly_workspace_loopback {
        include!("agent_readonly_workspace_loopback.rs");
    }
}
