//! Private, bounded Agent task summaries. Deliberately not a transcript or replay log.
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
}

#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct History {
    next_id: u64,
    records: Vec<TaskRecord>,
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

fn load(path: &Path) -> Result<History, String> {
    match fs::symlink_metadata(path) {
        Ok(meta) if !meta.file_type().is_file() => {
            return Err("Agent history is not a regular file.".into())
        }
        Ok(_) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(History::default()),
        Err(_) => return Err("Could not inspect private Agent history.".into()),
    }
    let file = fs::File::open(path).map_err(|_| "Could not open private Agent history.")?;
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
    if written.is_err() || fs::rename(&tmp_path, path).is_err() {
        let _ = fs::remove_file(&tmp_path);
        return Err("Could not save Agent history; previous history was preserved.".into());
    }
    Ok(())
}

fn reconcile(history: &mut History, active_id: Option<u64>) -> bool {
    let mut changed = false;
    for r in &mut history.records {
        if r.status.active() && Some(r.id) != active_id {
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

    pub fn begin(&self, goal: &str) -> Result<u64, String> {
        let _guard = self
            .gate
            .lock()
            .map_err(|_| "Agent history state unavailable.")?;
        let mut history = load(&self.path)?;
        reconcile(&mut history, None);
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
        });
        save(&self.path, &history)?;
        Ok(id)
    }

    pub fn list(&self, active_id: Option<u64>) -> Result<Vec<TaskRecord>, String> {
        let _guard = self
            .gate
            .lock()
            .map_err(|_| "Agent history state unavailable.")?;
        let mut history = load(&self.path)?;
        if reconcile(&mut history, active_id) {
            save(&self.path, &history)?;
        }
        history.records.reverse();
        Ok(history.records)
    }

    /// Only the live lease may call this with a process-local task identifier.
    /// A historic record cannot be reopened, resumed or used to dispatch.
    pub fn update(&self, id: u64, status: TaskStatus, steps: &[StepSummary]) -> Result<(), String> {
        let _guard = self
            .gate
            .lock()
            .map_err(|_| "Agent history state unavailable.")?;
        let mut history = load(&self.path)?;
        let record = history
            .records
            .iter_mut()
            .find(|r| r.id == id)
            .ok_or("Live Agent history record is unavailable.")?;
        if !record.status.active() {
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
        let id = store
            .begin("افتح WhatsApp and search alice@example.com secret=R4ND0M")
            .unwrap();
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
        store.update(id, status, &steps).unwrap();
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
        let records = restored.list(None).unwrap();
        assert_eq!(records[0].status, TaskStatus::Interrupted);
        assert_eq!(records[0].goal, vec![GoalKind::Open, GoalKind::Search]);
        assert_eq!(records[0].steps[0].label, StepLabel::Other);
        assert!(restored.update(id, TaskStatus::Running, &[]).is_err());
        let next = restored.begin("read file").unwrap();
        assert!(next > id);
        assert_eq!(fs::read(separate_chat).unwrap(), b"untouched chat fixture");
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn live_record_is_not_interrupted_and_cancellation_cannot_be_replayed() {
        let dir = fixture("live");
        let store = AgentHistoryStore::new(dir.join("agent-task-summaries.json"));
        let id = store.begin("search").unwrap();
        assert_eq!(store.list(Some(id)).unwrap()[0].status, TaskStatus::Running);
        store.update(id, TaskStatus::CancelRequested, &[]).unwrap();
        store.update(id, TaskStatus::Cancelled, &[]).unwrap();
        assert!(store.update(id, TaskStatus::Running, &[]).is_err());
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
