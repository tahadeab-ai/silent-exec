//! Private, bounded Agent task summaries. Deliberately not a transcript or replay log.
use super::local_chat::{is_regular_non_reparse, try_history_lock, HistoryLock};
use serde::{Deserialize, Serialize};
use std::{
    fs::{self, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::Mutex,
    time::{SystemTime, UNIX_EPOCH},
};

const MAX_RECORDS: usize = 100;
const MAX_STEPS: usize = silent_exec_pc::executor::MAX_AGENT_TASK_RECORDS;
const MAX_BYTES: u64 = 512 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum GoalKind {
    Open,
    Search,
    Read,
    Write,
    Organize,
    Device,
    System,
    Other,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TaskStatus {
    Running,
    AwaitingApproval,
    CancelRequested,
    Cancelled,
    Declined,
    Preview,
    Blocked,
    Failed,
    Unverified,
    Interrupted,
}

impl TaskStatus {
    fn active(self) -> bool {
        matches!(
            self,
            Self::Running | Self::AwaitingApproval | Self::CancelRequested
        )
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StepLabel {
    OpenFolder,
    OpenFile,
    LaunchApp,
    SearchFiles,
    SetVolume,
    SetBrightness,
    CreateNote,
    CopyToClipboard,
    DeleteFile,
    MoveFile,
    SystemPower,
    OpenUrl,
    UiClick,
    UiType,
    UiScroll,
    UiBack,
    UiHome,
    ReadFile,
    WriteFile,
    MemorySave,
    Reply,
    Done,
    Other,
}

impl StepLabel {
    fn from_action(action: Option<&str>) -> Self {
        match action.unwrap_or("") {
            "open_folder" => Self::OpenFolder,
            "open_file" => Self::OpenFile,
            "launch_app" => Self::LaunchApp,
            "search_files" => Self::SearchFiles,
            "set_volume" => Self::SetVolume,
            "set_brightness" => Self::SetBrightness,
            "create_note" => Self::CreateNote,
            "copy_to_clipboard" => Self::CopyToClipboard,
            "delete_file" => Self::DeleteFile,
            "move_file" => Self::MoveFile,
            "system_power" => Self::SystemPower,
            "open_url" => Self::OpenUrl,
            "ui_click" => Self::UiClick,
            "ui_type" => Self::UiType,
            "ui_scroll" => Self::UiScroll,
            "ui_back" => Self::UiBack,
            "ui_home" => Self::UiHome,
            "read_file" => Self::ReadFile,
            "write_file" => Self::WriteFile,
            "memory_save" => Self::MemorySave,
            "reply" => Self::Reply,
            "done" => Self::Done,
            _ => Self::Other,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StepStatus {
    Dispatched,
    Preview,
    Failed,
    Blocked,
    AwaitingApproval,
    Reply,
    Unverified,
    Recorded,
}

impl StepStatus {
    fn from_stage(stage: &str) -> Self {
        match stage {
            "dispatched" => Self::Dispatched,
            "preview" => Self::Preview,
            "failed" => Self::Failed,
            "blocked" => Self::Blocked,
            "awaiting_confirm" => Self::AwaitingApproval,
            "reply" => Self::Reply,
            "unverified" => Self::Unverified,
            _ => Self::Recorded,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct StepSummary {
    pub label: StepLabel,
    pub status: StepStatus,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TaskRecord {
    pub id: u64,
    pub created_ms: u64,
    pub updated_ms: u64,
    pub goal: Vec<GoalKind>,
    pub status: TaskStatus,
    pub steps: Vec<StepSummary>,
    // Only records created under the cooperative OS lock can be recovered
    // automatically. Older active records have no provable lock ownership.
    #[serde(default, skip_serializing_if = "is_false")]
    ownership_protected: bool,
}

fn is_false(value: &bool) -> bool { !*value }

#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct History {
    next_id: u64,
    records: Vec<TaskRecord>,
}

/// Process-local authority for one live Agent task. The OS lock stays held
/// through the running worker and parked approval, and drops on terminal
/// completion, abandonment or process exit. No PID or replayable token is saved.
pub(super) struct HistoryOwner {
    id: u64,
    path: PathBuf,
    _lock: fs::File,
}
impl HistoryOwner {
    pub(super) fn id(&self) -> u64 { self.id }
}

pub struct AgentHistoryStore {
    path: PathBuf,
    gate: Mutex<()>,
}

impl Default for AgentHistoryStore {
    fn default() -> Self {
        Self::new(silent_exec_pc::AppConfig::default_config_dir().join("agent-task-summaries.json"))
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis()
        .min(u64::MAX as u128) as u64
}

/// Only coarse intent tags are persisted. No user token, name, address, path,
/// identifier, URL, or arbitrary text ever enters the serialized history.
fn goal_kinds(goal: &str) -> Vec<GoalKind> {
    let mut result = Vec::new();
    // Classify a bounded UTF-8 prefix. Classification is best effort, not an LLM instruction.
    let prefix: String = goal.chars().take(1024).collect::<String>().to_lowercase();
    let words: Vec<&str> = prefix.split(|ch: char| !ch.is_alphabetic()).collect();
    let mapping: &[(GoalKind, &[&str])] = &[
        (
            GoalKind::Open,
            &["open", "launch", "start", "افتح", "وافتح", "شغل", "تشغيل"],
        ),
        (
            GoalKind::Search,
            &["search", "find", "ابحث", "وابحث", "بحث"],
        ),
        (
            GoalKind::Read,
            &["read", "summarize", "اقرأ", "اقرا", "لخص", "تلخيص"],
        ),
        (
            GoalKind::Write,
            &["write", "create", "اكتب", "واكتب", "انشئ", "أنشئ"],
        ),
        (
            GoalKind::Organize,
            &["organize", "move", "delete", "sort", "رتب", "احذف", "انقل"],
        ),
        (
            GoalKind::Device,
            &["phone", "android", "device", "هاتف", "الهاتف", "الجهاز"],
        ),
        (
            GoalKind::System,
            &[
                "system",
                "volume",
                "brightness",
                "memory",
                "النظام",
                "الصوت",
                "الذاكرة",
            ],
        ),
    ];
    for (kind, aliases) in mapping {
        if aliases.iter().any(|alias| words.contains(alias)) {
            result.push(*kind);
        }
    }
    if result.is_empty() {
        result.push(GoalKind::Other);
    }
    result
}

fn inspect_history(path: &Path) -> Result<Option<fs::Metadata>, String> {
    match fs::symlink_metadata(path) {
        Ok(meta) if !is_regular_non_reparse(&meta) => {
            Err("Agent history is not a regular non-reparse file.".into())
        }
        Ok(meta) => Ok(Some(meta)),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(_) => Err("Could not inspect private Agent history.".into()),
    }
}

fn load(path: &Path) -> Result<History, String> {
    let Some(_before) = inspect_history(path)? else {
        return Ok(History::default());
    };
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        // Inspect the opened object itself; a cooperating writer may atomically
        // replace the file while another instance reads its snapshot.
        options.custom_flags(0x00200000).share_mode(0x00000007);
    }
    #[cfg(target_os = "linux")]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(0x20000 | 0x800); // O_NOFOLLOW | O_NONBLOCK
    }
    #[cfg(target_os = "macos")]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(0x100 | 0x4); // O_NOFOLLOW | O_NONBLOCK
    }
    let file = options.open(path).map_err(|_| "Could not open private Agent history.")?;
    let opened = file.metadata().map_err(|_| "Could not verify private Agent history.")?;
    if !is_regular_non_reparse(&opened) {
        return Err("Agent history is not a regular non-reparse file.".into());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let current = inspect_history(path)?.ok_or("Agent history identity changed.")?;
        if current.dev() != opened.dev() || current.ino() != opened.ino()
            || _before.dev() != opened.dev() || _before.ino() != opened.ino()
        {
            return Err("Agent history identity changed.".into());
        }
    }
    let mut bytes = Vec::new();
    file.take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "Could not read Agent history.")?;
    if bytes.len() as u64 > MAX_BYTES {
        return Err("Agent history exceeds its size limit.".into());
    }
    let history: History = serde_json::from_slice(&bytes)
        .map_err(|_| "Agent history is invalid; it was not reset.")?;
    if history.records.len() > MAX_RECORDS
        || history
            .records
            .windows(2)
            .any(|pair| pair[0].id >= pair[1].id)
        || history.next_id > 9_007_199_254_740_991
        || history.records.iter().any(|r| {
            r.id == 0
                || r.id > history.next_id
                || r.goal.is_empty()
                || r.goal.len() > 8
                || r.steps.len() > MAX_STEPS
                || r.updated_ms < r.created_ms
        })
    {
        return Err("Agent history is invalid; it was not reset.".into());
    }
    Ok(history)
}

fn save(path: &Path, history: &History) -> Result<(), String> {
    inspect_history(path)?;
    let bytes = serde_json::to_vec(history).map_err(|_| "Could not serialize Agent history.")?;
    if bytes.len() as u64 > MAX_BYTES {
        return Err("Agent history exceeds its size limit.".into());
    }
    let parent = path.parent().ok_or("Invalid Agent history location.")?;
    fs::create_dir_all(parent).map_err(|_| "Could not create private Agent history directory.")?;
    let mut tmp = None;
    for nonce in 0..100 {
        let candidate = path.with_extension(format!("{}.{}.tmp", std::process::id(), nonce));
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        match options.open(&candidate) {
            Ok(file) => {
                tmp = Some((candidate, file));
                break;
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return Err("Could not create private Agent history temporary file.".into()),
        }
    }
    let (tmp_path, mut file) =
        tmp.ok_or("Could not create private Agent history temporary file.")?;
    let written = file.write_all(&bytes).and_then(|_| file.sync_all());
    drop(file);
    if written.is_err() || inspect_history(path).is_err() || fs::rename(&tmp_path, path).is_err() {
        let _ = fs::remove_file(&tmp_path);
        return Err("Could not save Agent history; previous history was preserved.".into());
    }
    Ok(())
}

fn has_legacy_active(history: &History) -> bool {
    history.records.iter().any(|r| r.status.active() && !r.ownership_protected)
}

fn reconcile(history: &mut History) -> bool {
    // An older instance may still write this entire file without honoring
    // our lock. Never rewrite any record while an unprotected active row exists.
    if has_legacy_active(history) {
        return false;
    }
    let mut changed = false;
    for r in &mut history.records {
        if r.status.active() && r.ownership_protected {
            r.status = TaskStatus::Interrupted;
            r.updated_ms = r.updated_ms.max(now_ms());
            changed = true;
        }
    }
    changed
}

impl AgentHistoryStore {
    pub(super) fn new(path: PathBuf) -> Self {
        Self {
            path,
            gate: Mutex::new(()),
        }
    }

    pub(super) fn begin(&self, goal: &str) -> Result<HistoryOwner, String> {
        let _guard = self
            .gate
            .lock()
            .map_err(|_| "Agent history state unavailable.")?;
        let owner_lock = match try_history_lock(&self.path).map_err(|_| "Agent history ownership lock unavailable.")? {
            HistoryLock::Acquired(lock) => lock,
            HistoryLock::Busy => return Err("Another app instance owns an active Agent task. No action was dispatched.".into()),
        };
        // Only an exclusive, acquired OS lock permits reconciliation and mutation.
        let mut history = load(&self.path)?;
        // Legacy active records were created without this OS protocol. A
        // free lock cannot establish that an older app has stopped using them.
        if has_legacy_active(&history) {
            return Err("A legacy active Agent task was preserved; no action was dispatched. Fully exit every SilentExec desktop/CLI instance (tray Quit, not Hide to Tray) before archiving agent-task-summaries.json (never delete it or the lock). Recovery: https://github.com/tahadeab-ai/silent-exec/blob/main/docs/desktop/legacy-agent-history-recovery.md".into());
        }
        reconcile(&mut history);
        if history.records.len() == MAX_RECORDS {
            history.records.remove(0);
        }
        history.next_id = history
            .next_id
            .checked_add(1)
            .ok_or("Agent history ID exhausted.")?;
        let id = history.next_id;
        if id > 9_007_199_254_740_991 {
            return Err("Agent history ID exhausted.".into());
        }
        let now = now_ms();
        history.records.push(TaskRecord {
            id,
            created_ms: now,
            updated_ms: now,
            goal: goal_kinds(goal),
            status: TaskStatus::Running,
            steps: vec![],
            ownership_protected: true,
        });
        save(&self.path, &history)?;
        Ok(HistoryOwner { id, path: self.path.clone(), _lock: owner_lock })
    }

    pub(super) fn list(&self, owner: Option<&HistoryOwner>) -> Result<Vec<TaskRecord>, String> {
        let _guard = self
            .gate
            .lock()
            .map_err(|_| "Agent history state unavailable.")?;
        // If a live owner (local or another cooperating process) holds the
        // lock, read an atomic snapshot only; never mark the live record stale.
        let reconcile_lock = if let Some(owner) = owner {
            if owner.path != self.path { return Err("Agent history owner mismatch.".into()); }
            None
        } else {
            match try_history_lock(&self.path).map_err(|_| "Agent history ownership lock unavailable.")? {
                HistoryLock::Acquired(lock) => Some(lock),
                HistoryLock::Busy => None,
            }
        };
        let mut history = load(&self.path)?;
        if reconcile_lock.is_some() && reconcile(&mut history) {
            save(&self.path, &history)?;
        }
        history.records.reverse();
        Ok(history.records)
    }

    /// Only the live lock-owning lease may update its record. A historic
    /// record cannot be reopened, resumed or used to dispatch.
    pub(super) fn update(&self, owner: &HistoryOwner, status: TaskStatus, steps: &[StepSummary]) -> Result<(), String> {
        let _guard = self
            .gate
            .lock()
            .map_err(|_| "Agent history state unavailable.")?;
        if owner.path != self.path { return Err("Agent history owner mismatch.".into()); }
        let mut history = load(&self.path)?;
        if has_legacy_active(&history) {
            return Err("Legacy active Agent history was preserved; no history update was made.".into());
        }
        let record = history
            .records
            .iter_mut()
            .find(|r| r.id == owner.id())
            .ok_or("Live Agent history record is unavailable.")?;
        if !record.ownership_protected || !record.status.active() {
            return Err("Historic Agent tasks cannot be resumed.".into());
        }
        let valid = match record.status {
            TaskStatus::Running => !matches!(status, TaskStatus::Running),
            TaskStatus::AwaitingApproval => matches!(
                status,
                TaskStatus::Running
                    | TaskStatus::CancelRequested
                    | TaskStatus::Cancelled
                    | TaskStatus::Interrupted
            ),
            TaskStatus::CancelRequested => {
                matches!(status, TaskStatus::Cancelled | TaskStatus::Interrupted)
            }
            _ => false,
        };
        if !valid {
            return Err("Invalid Agent history state transition.".into());
        }
        record.status = status;
        record.updated_ms = record.updated_ms.max(now_ms());
        let room = MAX_STEPS.saturating_sub(record.steps.len());
        record.steps.extend(steps.iter().take(room).cloned());
        save(&self.path, &history)
    }
}

pub fn summary(report: &super::ExecutionReport) -> (TaskStatus, Vec<StepSummary>) {
    let steps: Vec<_> = report
        .steps
        .iter()
        .take(MAX_STEPS)
        .map(|step| StepSummary {
            label: StepLabel::from_action(step.action.as_deref()),
            status: StepStatus::from_stage(&step.stage),
        })
        .collect();
    let status = if report.requires_confirm {
        TaskStatus::AwaitingApproval
    } else if steps.iter().any(|step| step.status == StepStatus::Failed) {
        TaskStatus::Failed
    } else if steps.iter().any(|step| step.status == StepStatus::Blocked) {
        TaskStatus::Blocked
    } else if steps.iter().any(|step| step.status == StepStatus::Preview)
        && !steps
            .iter()
            .any(|step| step.status == StepStatus::Dispatched)
    {
        TaskStatus::Preview
    } else {
        // Even a model "done" and successful OS dispatch are not independent proof.
        TaskStatus::Unverified
    };
    (status, steps)
}

#[cfg(test)]
mod tests {
    use super::*;

    // No real app-data path, model, subprocess or network used in these tests.
    fn fixture(name: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "silentexec-agent-history-{}-{}-{}",
            std::process::id(),
            now_ms(),
            name
        ))
    }

    #[test]
    fn history_is_inert_and_keeps_no_arbitrary_user_or_report_data() {
        let dir = fixture("private");
        fs::create_dir_all(&dir).unwrap();
        let separate_chat = dir.join("local-chat-history.json");
        fs::write(&separate_chat, b"untouched chat fixture").unwrap();
        let path = dir.join("agent-task-summaries.json");
        let store = AgentHistoryStore::new(path.clone());
        let owner = store
            .begin("افتح WhatsApp and search alice@example.com secret=R4ND0M")
            .unwrap();
        let id = owner.id();
        let report = super::super::ExecutionReport {
            success: true,
            query: "SECRET_QUERY".into(),
            message: "SECRET_OUTPUT".into(),
            requires_confirm: true,
            pending_step_index: Some(999999),
            steps: vec![super::super::StepInfo {
                step_index: 1,
                total_steps: 1,
                stage: "awaiting_confirm".into(),
                description: "SECRET_DESCRIPTION".into(),
                action: Some("SECRET_ACTION".into()),
                details: Some("SECRET_DETAILS".into()),
                thought: Some("SECRET_THOUGHT".into()),
            }],
        };
        let (status, steps) = summary(&report);
        store.update(&owner, status, &steps).unwrap();
        let raw = fs::read_to_string(&path).unwrap();
        for value in [
            "WhatsApp",
            "alice@example.com",
            "R4ND0M",
            "SECRET",
            "999999",
            "pending_step_index",
        ] {
            assert!(!raw.contains(value), "Sensitive text persisted");
        }
        let restored = AgentHistoryStore::new(path);
        assert_eq!(restored.list(None).unwrap()[0].status, TaskStatus::AwaitingApproval);
        assert!(restored.begin("other instance").is_err());
        drop(owner);
        let records = restored.list(None).unwrap();
        assert_eq!(records[0].status, TaskStatus::Interrupted);
        assert_eq!(records[0].goal, vec![GoalKind::Open, GoalKind::Search]);
        assert_eq!(records[0].steps[0].label, StepLabel::Other);
        let next = restored.begin("read file").unwrap();
        assert!(next.id() > id);
        assert_eq!(fs::read(separate_chat).unwrap(), b"untouched chat fixture");
        drop(next);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn live_record_is_not_interrupted_and_cancellation_cannot_be_replayed() {
        let dir = fixture("live");
        let store = AgentHistoryStore::new(dir.join("agent-task-summaries.json"));
        let owner = store.begin("search").unwrap();
        assert_eq!(store.list(Some(&owner)).unwrap()[0].status, TaskStatus::Running);
        store.update(&owner, TaskStatus::CancelRequested, &[]).unwrap();
        store.update(&owner, TaskStatus::Cancelled, &[]).unwrap();
        assert!(store.update(&owner, TaskStatus::Running, &[]).is_err());
        drop(owner);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn busy_history_absent_or_invalid_is_read_only() {
        let dir = fixture("busy");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        let lock = match try_history_lock(&path).unwrap() {
            HistoryLock::Acquired(lock) => lock,
            HistoryLock::Busy => panic!("Isolated fixture unexpectedly locked"),
        };
        let other = AgentHistoryStore::new(path.clone());
        assert!(other.list(None).unwrap().is_empty());
        assert!(!path.exists());
        assert!(other.begin("open").is_err());
        fs::write(&path, b"invalid busy fixture").unwrap();
        assert!(other.list(None).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"invalid busy fixture");
        drop(lock);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn legacy_active_record_is_preserved_and_new_task_refused() {
        let dir = fixture("legacy");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        let legacy = History {
            next_id: 1,
            records: vec![TaskRecord {
                id: 1,
                created_ms: 1,
                updated_ms: 1,
                goal: vec![GoalKind::Open],
                status: TaskStatus::Running,
                steps: vec![],
                ownership_protected: false,
            }],
        };
        let bytes = serde_json::to_vec(&legacy).unwrap();
        assert!(!String::from_utf8_lossy(&bytes).contains("ownership_protected"));
        fs::write(&path, &bytes).unwrap();
        let store = AgentHistoryStore::new(path.clone());
        assert_eq!(store.list(None).unwrap()[0].status, TaskStatus::Running);
        assert!(store.begin("new").err().unwrap().contains("legacy active"));
        assert_eq!(fs::read(&path).unwrap(), bytes);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn offline_legacy_archive_preserves_bytes_and_allows_fresh_history() {
        // This fixture owns every path and has no older process. It models
        // the documented offline archive procedure, not OS process detection.
        let dir = fixture("legacy-offline-archive");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        let archive = dir.join("agent-task-summaries.legacy-fixture.archive.json");
        let legacy = History {
            next_id: 1,
            records: vec![TaskRecord {
                id: 1,
                created_ms: 1,
                updated_ms: 1,
                goal: vec![GoalKind::Open],
                status: TaskStatus::Running,
                steps: vec![],
                ownership_protected: false,
            }],
        };
        let bytes = serde_json::to_vec(&legacy).unwrap();
        fs::write(&path, &bytes).unwrap();
        let store = AgentHistoryStore::new(path.clone());
        let error = store.begin("new").err().unwrap();
        assert!(error.contains("legacy active"));
        assert!(error.contains("Fully exit every SilentExec desktop/CLI instance"));
        assert!(error.contains("tray Quit, not Hide to Tray"));
        assert!(error.contains("https://github.com/tahadeab-ai/silent-exec/blob/main/docs/desktop/legacy-agent-history-recovery.md"));
        assert_eq!(fs::read(&path).unwrap(), bytes);
        drop(store);
        assert!(!archive.exists());

        // No current owner or old writer exists in this owned fixture.
        // Never change the persistent lock file.
        let lock = path.with_extension("lock");
        assert!(lock.is_file());
        let lock_bytes = fs::read(&lock).unwrap();
        fs::rename(&path, &archive).unwrap();
        assert!(!path.exists());
        assert_eq!(fs::read(&archive).unwrap(), bytes);
        assert_eq!(fs::read(&lock).unwrap(), lock_bytes);
        let store = AgentHistoryStore::new(path.clone());
        assert!(store.list(None).unwrap().is_empty());
        let owner = store.begin("search fixture").unwrap();
        let records = store.list(Some(&owner)).unwrap();
        assert_eq!(records.len(), 1);
        assert_eq!(records[0].goal, vec![GoalKind::Search]);
        assert!(records[0].ownership_protected);
        assert_eq!(records[0].status, TaskStatus::Running);
        assert_eq!(fs::read(&archive).unwrap(), bytes);
        assert!(lock.is_file());
        store.update(&owner, TaskStatus::Cancelled, &[]).unwrap();
        drop(owner);
        assert_eq!(fs::read(&lock).unwrap(), lock_bytes);
        assert_eq!(fs::read(&archive).unwrap(), bytes);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn mixed_legacy_and_protected_active_history_is_read_only() {
        let dir = fixture("mixed-legacy");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        let store = AgentHistoryStore::new(path.clone());
        let owner = store.begin("protected active").unwrap();
        let mut history = load(&path).unwrap();
        history.next_id += 1;
        history.records.push(TaskRecord {
            id: history.next_id,
            created_ms: 1,
            updated_ms: 1,
            goal: vec![GoalKind::Open],
            status: TaskStatus::Running,
            steps: vec![],
            ownership_protected: false,
        });
        let bytes = serde_json::to_vec_pretty(&history).unwrap();
        fs::write(&path, &bytes).unwrap();
        assert!(store.update(&owner, TaskStatus::Cancelled, &[]).is_err());
        assert_eq!(store.list(Some(&owner)).unwrap()[1].status, TaskStatus::Running);
        drop(owner);
        let records = store.list(None).unwrap();
        assert_eq!(records.len(), 2);
        assert!(records.iter().all(|r| r.status == TaskStatus::Running));
        assert!(store.begin("new").err().unwrap().contains("legacy active"));
        assert_eq!(fs::read(&path).unwrap(), bytes);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn nonregular_history_path_is_rejected_without_replacement() {
        let dir = fixture("not-regular");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        fs::create_dir(&path).unwrap();
        let marker = path.join("preserve");
        fs::write(&marker, b"untouched").unwrap();
        let store = AgentHistoryStore::new(path.clone());
        assert!(store.list(None).is_err());
        assert!(store.begin("new").is_err());
        assert!(save(&path, &History::default()).is_err());
        assert!(path.is_dir());
        assert_eq!(fs::read(&marker).unwrap(), b"untouched");
        fs::remove_dir_all(dir).unwrap();
    }

    #[cfg(any(unix, windows))]
    #[test]
    fn linked_history_path_is_rejected_without_read_or_replacement() {
        let dir = fixture("linked");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        let target = dir.join("target");
        let bytes = serde_json::to_vec(&History::default()).unwrap();
        fs::write(&target, &bytes).unwrap();
        #[cfg(unix)]
        let linked = std::os::unix::fs::symlink(&target, &path);
        #[cfg(windows)]
        let linked = std::os::windows::fs::symlink_file(&target, &path);
        if let Err(error) = linked {
            #[cfg(windows)]
            if error.raw_os_error() == Some(1314) {
                // Windows runners without symlink privilege still execute the
                // deterministic nonregular-path regression above.
                eprintln!("Windows symlink privilege unavailable; link fixture not exercised");
                fs::remove_dir_all(dir).unwrap();
                return;
            }
            panic!("Could not create isolated link fixture: {error}");
        }
        let store = AgentHistoryStore::new(path.clone());
        assert!(store.list(None).is_err());
        assert!(store.begin("new").is_err());
        assert!(save(&path, &History::default()).is_err());
        assert!(fs::symlink_metadata(&path).unwrap().file_type().is_symlink());
        assert_eq!(fs::read(&target).unwrap(), bytes);
        fs::remove_dir_all(dir).unwrap();
    }

    const OWNER_CHILD_ENV: &str = "SILENTEXEC_AGENT_HISTORY_TEST_ROOT";
    const OWNER_CHILD_TEST: &str = "agent_history::tests::agent_history_owner_child";

    #[test]
    #[ignore = "Only spawned by the exact ownership regression parent"]
    fn agent_history_owner_child() {
        let Some(root) = std::env::var_os(OWNER_CHILD_ENV) else { return; };
        let root = PathBuf::from(root);
        let name = root.file_name().and_then(|n| n.to_str()).unwrap();
        assert!(name.starts_with("silentexec-agent-history-") && name.ends_with("-child-owner"));
        let meta = fs::symlink_metadata(&root).unwrap();
        assert!(meta.is_dir() && !meta.file_type().is_symlink());
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            assert_eq!(meta.file_attributes() & 0x400, 0);
        }
        assert_eq!(root.parent().unwrap().canonicalize().unwrap(), std::env::temp_dir().canonicalize().unwrap());
        let store = AgentHistoryStore::new(root.join("agent-task-summaries.json"));
        let owner = store.begin("open fixture").unwrap();
        store.update(&owner, TaskStatus::AwaitingApproval, &[StepSummary {
            label: StepLabel::OpenFolder,
            status: StepStatus::Dispatched,
        }]).unwrap();
        OpenOptions::new().write(true).create_new(true).open(root.join("ready")).unwrap();
        // Finite fallback; normally the parent deliberately terminates this
        // exact child to prove OS lock recovery after abrupt owner exit.
        std::thread::sleep(std::time::Duration::from_secs(20));
        drop(owner);
    }

    struct ChildGuard(std::process::Child);
    impl ChildGuard {
        fn wait_bounded(&mut self) -> bool {
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
            loop {
                match self.0.try_wait() {
                    Ok(Some(_)) => return true,
                    Ok(None) if std::time::Instant::now() < deadline => {
                        std::thread::sleep(std::time::Duration::from_millis(20));
                    }
                    _ => return false,
                }
            }
        }
    }
    impl Drop for ChildGuard {
        fn drop(&mut self) {
            if matches!(self.0.try_wait(), Ok(None)) {
                let _ = self.0.kill();
                let _ = self.wait_bounded();
            }
        }
    }

    #[test]
    fn other_process_active_history_survives_until_exact_owner_termination() {
        let dir = fixture("child-owner");
        fs::create_dir(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        let mut command = std::process::Command::new(std::env::current_exe().unwrap());
        command.args(["--ignored", "--exact", OWNER_CHILD_TEST, "--test-threads=1"])
            .env_clear()
            .env(OWNER_CHILD_ENV, &dir)
            .env("TEMP", std::env::temp_dir())
            .env("TMP", std::env::temp_dir())
            .env("TMPDIR", std::env::temp_dir())
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        if let Some(system_root) = std::env::var_os("SystemRoot") {
            command.env("SystemRoot", system_root);
        }
        let mut child = ChildGuard(command.spawn().unwrap());
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(8);
        while !dir.join("ready").is_file() {
            assert!(child.0.try_wait().unwrap().is_none(), "Fixture owner exited before readiness");
            assert!(std::time::Instant::now() < deadline, "Fixture owner readiness timed out");
            std::thread::sleep(std::time::Duration::from_millis(20));
        }
        let other = AgentHistoryStore::new(path.clone());
        let before = fs::read(&path).unwrap();
        let active = other.list(None).unwrap();
        assert_eq!(active[0].status, TaskStatus::AwaitingApproval);
        assert_eq!(active[0].steps.len(), 1);
        assert!(other.begin("unrelated task").is_err());
        assert_eq!(fs::read(&path).unwrap(), before);
        assert!(child.0.try_wait().unwrap().is_none());
        child.0.kill().unwrap();
        assert!(child.wait_bounded(), "Fixture owner did not exit");
        let recovered = other.list(None).unwrap();
        assert_eq!(recovered[0].status, TaskStatus::Interrupted);
        assert_eq!(recovered[0].id, active[0].id);
        assert_eq!(recovered[0].steps, active[0].steps);
        let next = other.begin("new owner").unwrap();
        assert!(next.id() > recovered[0].id);
        drop(next);
        drop(child);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn malformed_history_is_not_silently_reset() {
        let dir = fixture("invalid");
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("agent-task-summaries.json");
        fs::write(&path, b"invalid").unwrap();
        let store = AgentHistoryStore::new(path.clone());
        assert!(store.begin("open").is_err());
        assert_eq!(fs::read(path).unwrap(), b"invalid");
        fs::remove_dir_all(dir).unwrap();
    }
}
