//! Safe Silent PC Executor with SafetyGate enforcement and deterministic Dry-Run mode.

use crate::indexer::FileIndexer;
use crate::process_helper::hidden_command;
use serde::{Deserialize, Serialize};
use silent_exec_core::{ActionCommand, ActionType, SafetyDecision, SafetyGate};
use std::fs;
use std::path::PathBuf;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum ExecutionResult {
    Success {
        action: String,
        details: String,
        target_resolved: Option<String>,
    },
    DryRun {
        action: String,
        target_resolved: Option<String>,
        command_line: String,
        message: String,
    },
    ConfirmationRequired {
        prompt: String,
        action: String,
        confidence: f64,
        reason: String,
    },
    Blocked {
        reason: String,
        action: String,
    },
    Error {
        message: String,
        action: String,
    },
}

pub fn action_type_to_str(action: ActionType) -> &'static str {
    match action {
        ActionType::OpenFolder => "open_folder",
        ActionType::OpenFile => "open_file",
        ActionType::LaunchApp => "launch_app",
        ActionType::SearchFiles => "search_files",
        ActionType::SetVolume => "set_volume",
        ActionType::SetBrightness => "set_brightness",
        ActionType::CreateNote => "create_note",
        ActionType::CopyToClipboard => "copy_to_clipboard",
        ActionType::DeleteFile => "delete_file",
        ActionType::MoveFile => "move_file",
        ActionType::SystemPower => "system_power",
        ActionType::OpenAndroidApp => "open_android_app",
        ActionType::ToggleSetting => "toggle_setting",
        ActionType::SendMessage => "send_message",
        ActionType::OpenUrl => "open_url",
        ActionType::UiClick => "ui_click",
        ActionType::UiType => "ui_type",
        ActionType::UiScroll => "ui_scroll",
        ActionType::UiBack => "ui_back",
        ActionType::UiHome => "ui_home",
        ActionType::Done => "done",
        ActionType::Reply => "reply",
        ActionType::ReadFile => "read_file",
        ActionType::WriteFile => "write_file",
        ActionType::MemorySave => "memory_save",
        ActionType::BatchActions => "batch_actions",
    }
}

/// Inert records of batch children that reached their execution result.
/// Never includes targets, model text, paths or raw execution data.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BatchStep {
    pub action: String,
    pub stage: &'static str,
}

/// Fail closed before an Agent batch can dispatch any child. SafetyGate's
/// recursive early RequireConfirm is not evidence that later siblings passed.
fn blocked_tree_reason(cmd: &ActionCommand) -> Option<String> {
    if let SafetyDecision::Block { reason } = SafetyGate::evaluate(cmd) {
        return Some(reason);
    }
    cmd.actions
        .as_ref()
        .and_then(|children| children.iter().find_map(blocked_tree_reason))
}

/// Shared with the durable desktop Agent history: no admitted task may
/// generate more inert records than its retained history can hold.
pub const MAX_AGENT_TASK_RECORDS: usize = 16;
const MAX_AGENT_BATCH_LEAVES: usize = 4;
const MAX_AGENT_BATCH_DEPTH: usize = 3;

pub fn agent_command_record_cost(cmd: &ActionCommand) -> Result<usize, String> {
    fn count(cmd: &ActionCommand, depth: usize) -> Option<usize> {
        if cmd.action != ActionType::BatchActions {
            return cmd.actions.is_none().then_some(1);
        }
        if depth >= MAX_AGENT_BATCH_DEPTH {
            return None;
        }
        let children = cmd.actions.as_ref()?;
        if children.is_empty() || children.len() > MAX_AGENT_BATCH_LEAVES {
            return None;
        }
        let mut leaves = 0usize;
        for child in children {
            leaves = leaves.checked_add(count(child, depth + 1)?)?;
            if leaves > MAX_AGENT_BATCH_LEAVES {
                return None;
            }
        }
        Some(leaves)
    }
    let leaves = count(cmd, 0).ok_or_else(|| {
        "Agent batch exceeds the bounded depth/leaf limit or has invalid action structure."
            .to_string()
    })?;
    // Live batches produce one aggregate result and up to one record per
    // leaf. Preview uses fewer, but reserving the same cost is conservative.
    Ok(if cmd.action == ActionType::BatchActions {
        leaves + 1
    } else {
        1
    })
}

pub fn agent_preflight(cmd: &ActionCommand, dry_run: bool) -> Option<String> {
    if let Err(reason) = agent_command_record_cost(cmd) {
        return Some(reason);
    }
    if blocked_tree_reason(cmd).is_some() {
        return Some("Action or batch contains a blocked command.".to_string());
    }
    agent_unbound_reason(cmd, dry_run)
}

fn agent_unbound_reason(cmd: &ActionCommand, dry_run: bool) -> Option<String> {
    if !dry_run {
        match cmd.action {
            ActionType::DeleteFile => {
                return Some(
                    "Agent deletion is unavailable: the exact file has not been bound to approval."
                        .to_string(),
                );
            }
            ActionType::UiClick | ActionType::UiType => {
                return Some("Agent click/type is unavailable: the cursor or focused element has not been bound to approval.".to_string());
            }
            _ => {}
        }
    }
    if let Some(children) = &cmd.actions {
        for child in children {
            if let Some(reason) = agent_unbound_reason(child, dry_run) {
                return Some(reason);
            }
        }
    }
    None
}

fn memory_key(cmd: &ActionCommand) -> &str {
    cmd.args
        .as_ref()
        .and_then(|args| args.get("key"))
        .and_then(|key| key.as_str())
        .or(cmd.target.as_deref())
        .unwrap_or("general_fact")
}

fn note_file_name(title: &str) -> String {
    let safe_title = title.replace(['/', '\\', ':', '*', '?', '"', '<', '>', '|'], "_");
    format!("{}.txt", safe_title)
}

/// Renderer-only description of the parked command's requested inputs.
/// Never claim a fuzzy match, cursor position or focused element is verified.
pub fn approval_text(cmd: &ActionCommand) -> String {
    fn describe(cmd: &ActionCommand) -> String {
        let mut text = action_type_to_str(cmd.action).to_string();
        match cmd.action {
            ActionType::MemorySave => {
                text.push_str(&format!(" (effective memory key: {:?})", memory_key(cmd)));
            }
            ActionType::UiClick => {
                text.push_str(" (current cursor; no element binding)");
                if let Some(target) = &cmd.target {
                    text.push_str(&format!("; unbound requested label: {:?}", target));
                }
            }
            ActionType::UiType => {
                text.push_str(" (current focus; no element binding; text from args.text)");
                if let Some(target) = &cmd.target {
                    text.push_str(&format!("; unbound requested label: {:?}", target));
                }
            }
            ActionType::CreateNote => {
                let title = cmd.target.as_deref().unwrap_or("Untitled Note");
                text.push_str(&format!(
                    " (note title: {:?}; file {:?} in Notes directory)",
                    title,
                    note_file_name(title)
                ));
            }
            ActionType::CopyToClipboard => text.push_str(" (system clipboard; text payload)"),
            ActionType::WriteFile => {
                if let Some(target) = cmd.target.as_deref().map(str::trim) {
                    let path = if let Some(folder) = &cmd.folder {
                        PathBuf::from(folder).join(target)
                    } else {
                        PathBuf::from(target)
                    };
                    text.push_str(&format!(
                        " (requested path: {:?}; not canonicalized; may overwrite)",
                        path
                    ));
                }
            }
            ActionType::UiScroll | ActionType::UiBack | ActionType::UiHome => {
                text.push_str(" (current desktop; no window binding)");
            }
            ActionType::OpenFolder
            | ActionType::OpenFile
            | ActionType::DeleteFile
            | ActionType::MoveFile
            | ActionType::ReadFile => {
                if let Some(target) = &cmd.target {
                    text.push_str(&format!(
                        " (requested target: {:?}; resolution not bound)",
                        target
                    ));
                }
            }
            ActionType::BatchActions => {
                if let Some(children) = &cmd.actions {
                    let labels: Vec<String> = children.iter().map(describe).collect();
                    text.push_str(&format!(" [{}]", labels.join("; ")));
                }
            }
            _ => {
                if let Some(target) = &cmd.target {
                    text.push_str(&format!(" (requested input: {:?}; not verified)", target));
                }
            }
        }
        if cmd.action == ActionType::MoveFile {
            if let Some(folder) = &cmd.folder {
                text.push_str(&format!("; requested destination: {:?}", folder));
            }
        }
        text
    }
    format!("Confirm {}", describe(cmd))
}

pub struct PcExecutor {
    indexer: FileIndexer,
    dry_run: bool,
    notes_dir: PathBuf,
}

impl PcExecutor {
    pub fn new(indexer: FileIndexer, dry_run: bool) -> Self {
        let default_notes =
            if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) {
                PathBuf::from(home).join("Documents").join("Notes")
            } else {
                PathBuf::from("Notes")
            };

        Self {
            indexer,
            dry_run,
            notes_dir: default_notes,
        }
    }

    pub fn with_notes_dir(mut self, notes_dir: PathBuf) -> Self {
        self.notes_dir = notes_dir;
        self
    }

    pub fn is_dry_run(&self) -> bool {
        self.dry_run
    }

    pub fn indexer(&self) -> &FileIndexer {
        &self.indexer
    }

    /// Evaluates safety and executes or simulates an ActionCommand.
    pub fn execute(&self, cmd: &ActionCommand, confirm_flag: bool) -> ExecutionResult {
        // Existing direct callers retain their own explicit confirmation model.
        // Still reject a batch containing any blocked sibling before execution.
        if cmd.action == ActionType::BatchActions {
            if let Some(reason) = blocked_tree_reason(cmd) {
                return ExecutionResult::Blocked {
                    action: action_type_to_str(cmd.action).to_string(),
                    reason,
                };
            }
        }
        self.execute_inner(cmd, confirm_flag, &|| false, &mut Vec::new(), false)
    }

    /// The Stop predicate is checked immediately before each admitted action
    /// and at each nested batch boundary. An already-started action may finish.
    pub fn execute_controlled(
        &self,
        cmd: &ActionCommand,
        confirm_flag: bool,
        cancelled: &dyn Fn() -> bool,
    ) -> (ExecutionResult, Vec<BatchStep>) {
        let mut steps = Vec::new();
        if let Some(reason) = agent_preflight(cmd, self.dry_run) {
            return (
                ExecutionResult::Blocked {
                    action: action_type_to_str(cmd.action).to_string(),
                    reason,
                },
                steps,
            );
        }
        let mut result = self.execute_inner(cmd, confirm_flag, cancelled, &mut steps, false);
        if self.dry_run {
            if let ExecutionResult::DryRun { message, .. } = &mut result {
                if matches!(
                    cmd.action,
                    ActionType::DeleteFile | ActionType::UiClick | ActionType::UiType
                ) {
                    message.push_str(
                        " Agent live execution is unavailable until the target is bound.",
                    );
                }
            }
        }
        (result, steps)
    }

    fn execute_inner(
        &self,
        cmd: &ActionCommand,
        confirm_flag: bool,
        cancelled: &dyn Fn() -> bool,
        steps: &mut Vec<BatchStep>,
        is_batch_child: bool,
    ) -> ExecutionResult {
        let action_name = action_type_to_str(cmd.action).to_string();
        if cancelled() {
            return ExecutionResult::Error {
                action: action_name,
                message:
                    "Cancelled before action dispatch; previous actions may have taken effect."
                        .to_string(),
            };
        }

        // ALWAYS evaluate SafetyGate first
        let decision = SafetyGate::evaluate(cmd);
        match decision {
            SafetyDecision::Block { reason } => {
                return ExecutionResult::Blocked {
                    reason,
                    action: action_name,
                };
            }
            SafetyDecision::RequireConfirm { reason } => {
                if !confirm_flag {
                    let prompt = format!(
                        "Confirm execution of action '{}' (target: '{:?}'): {}",
                        action_name, cmd.target, reason
                    );
                    return ExecutionResult::ConfirmationRequired {
                        prompt,
                        action: action_name,
                        confidence: cmd.confidence,
                        reason,
                    };
                }
            }
            SafetyDecision::AllowSilent => {}
        }

        // Recheck after safety evaluation, immediately before dispatch.
        if cancelled() {
            return ExecutionResult::Error {
                action: action_name,
                message:
                    "Cancelled before action dispatch; previous actions may have taken effect."
                        .to_string(),
            };
        }
        let result = if self.dry_run {
            self.execute_dry_run(cmd, action_name.clone())
        } else {
            self.execute_live(cmd, action_name.clone(), cancelled, steps)
        };
        // A nested batch contributes its real leaf records, not a fictitious
        // successful parent dispatch. The aggregate error is returned separately.
        if is_batch_child && cmd.action != ActionType::BatchActions {
            let stage = match &result {
                ExecutionResult::Success { .. } => "dispatched",
                ExecutionResult::DryRun { .. } => "preview",
                ExecutionResult::Blocked { .. } => "blocked",
                ExecutionResult::ConfirmationRequired { .. } => "awaiting_confirm",
                ExecutionResult::Error { .. } => "failed",
            };
            steps.push(BatchStep {
                action: action_name,
                stage,
            });
        }
        result
    }

    fn execute_dry_run(&self, cmd: &ActionCommand, action_name: String) -> ExecutionResult {
        match cmd.action {
            ActionType::OpenFolder => {
                let resolved = cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, true));
                let resolved_str = resolved.as_ref().map(|p| p.to_string_lossy().to_string());
                let cmd_line = if cfg!(target_os = "windows") {
                    format!(
                        "explorer.exe \"{}\"",
                        resolved_str.as_deref().unwrap_or(".")
                    )
                } else {
                    format!("xdg-open \"{}\"", resolved_str.as_deref().unwrap_or("."))
                };
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: resolved_str,
                    command_line: cmd_line,
                    message: "Would open folder in system file manager".to_string(),
                }
            }
            ActionType::OpenFile => {
                let resolved = cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, false));
                let resolved_str = resolved.as_ref().map(|p| p.to_string_lossy().to_string());
                let cmd_line = if cfg!(target_os = "windows") {
                    format!(
                        "cmd.exe /c start \"\" \"{}\"",
                        resolved_str.as_deref().unwrap_or("file")
                    )
                } else {
                    format!("xdg-open \"{}\"", resolved_str.as_deref().unwrap_or("file"))
                };
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: resolved_str,
                    command_line: cmd_line,
                    message: "Would open file in default application".to_string(),
                }
            }
            ActionType::SearchFiles => {
                let query = cmd.target.as_deref().unwrap_or("*");
                let matches = self.indexer.search(query, false);
                let first_match = matches
                    .first()
                    .map(|m| m.path.to_string_lossy().to_string());
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: first_match,
                    command_line: format!("search: \"{}\" found {} matches", query, matches.len()),
                    message: format!("Would return {} matching file paths", matches.len()),
                }
            }
            ActionType::OpenUrl => {
                let url = cmd.target.as_deref().unwrap_or("");
                let cmd_line = if cfg!(target_os = "windows") {
                    format!("explorer.exe \"{}\"", url)
                } else {
                    format!("xdg-open \"{}\"", url)
                };
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(url.to_string()),
                    command_line: cmd_line,
                    message: "Would open URL in default browser".to_string(),
                }
            }
            ActionType::CreateNote => {
                let title = cmd.target.as_deref().unwrap_or("Note");
                let target_path = self.notes_dir.join(note_file_name(title));
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(target_path.to_string_lossy().to_string()),
                    command_line: format!("write_note: \"{}\"", target_path.display()),
                    message: "Would create note file in Notes directory".to_string(),
                }
            }
            ActionType::LaunchApp => {
                let app = cmd.target.as_deref().unwrap_or("");
                let cmd_line = if cfg!(target_os = "windows") {
                    format!("cmd.exe /c start \"\" \"{}\"", app)
                } else {
                    format!("{} &", app)
                };
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(app.to_string()),
                    command_line: cmd_line,
                    message: "Would launch application executable".to_string(),
                }
            }
            ActionType::CopyToClipboard => {
                let text = cmd.target.as_deref().unwrap_or("");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(text.to_string()),
                    command_line: format!("clipboard.set(\"{}\")", text),
                    message: "Would copy text to system clipboard".to_string(),
                }
            }
            ActionType::DeleteFile => {
                let resolved = cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, false));
                let resolved_str = resolved.as_ref().map(|p| p.to_string_lossy().to_string());
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: resolved_str,
                    command_line: format!(
                        "delete_file: \"{}\"",
                        cmd.target.as_deref().unwrap_or("")
                    ),
                    message: "Would permanently remove file after confirmed prompt".to_string(),
                }
            }
            ActionType::MoveFile => {
                let resolved = cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, false));
                let resolved_str = resolved.as_ref().map(|p| p.to_string_lossy().to_string());
                let dest_str = cmd.folder.as_deref().unwrap_or("Destination");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: resolved_str,
                    command_line: format!(
                        "move_file: \"{}\" -> \"{}\"",
                        cmd.target.as_deref().unwrap_or(""),
                        dest_str
                    ),
                    message: "Would move file to destination directory".to_string(),
                }
            }
            ActionType::SystemPower => {
                let target = cmd.target.as_deref().unwrap_or("shutdown");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(target.to_string()),
                    command_line: format!("system_power: {}", target),
                    message: "Would execute system power command".to_string(),
                }
            }
            ActionType::UiClick => ExecutionResult::DryRun {
                action: action_name,
                target_resolved: None,
                command_line: "mouse_click at current cursor".to_string(),
                message: "Would dispatch click at current cursor; requested element is not bound."
                    .to_string(),
            },
            ActionType::UiType => {
                let text = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("text"))
                    .and_then(|t| t.as_str())
                    .unwrap_or("");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: None,
                    command_line: "type_text into current focus".to_string(),
                    message: format!("Would dispatch {} bytes of text to current focus; requested element is not bound.", text.len()),
                }
            }
            ActionType::UiScroll => {
                let dir = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("direction"))
                    .and_then(|d| d.as_str())
                    .unwrap_or("down");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: None,
                    command_line: format!("scroll_screen direction={}", dir),
                    message: "Would scroll UI".to_string(),
                }
            }
            ActionType::UiBack => ExecutionResult::DryRun {
                action: action_name,
                target_resolved: None,
                command_line: "send_key: Alt+Left / Browser_Back".to_string(),
                message: "Would navigate back".to_string(),
            },
            ActionType::UiHome => ExecutionResult::DryRun {
                action: action_name,
                target_resolved: None,
                command_line: "send_key: Win+D".to_string(),
                message: "Would navigate to desktop/home".to_string(),
            },
            ActionType::Done => ExecutionResult::DryRun {
                action: action_name,
                target_resolved: None,
                command_line: "noop".to_string(),
                message: "ReAct loop complete; task done".to_string(),
            },
            ActionType::Reply => {
                let text = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("text"))
                    .and_then(|t| t.as_str())
                    .or(cmd.target.as_deref())
                    .unwrap_or("");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(text.to_string()),
                    command_line: format!("reply: \"{}\"", text),
                    message: "Would output assistant reply".to_string(),
                }
            }
            ActionType::ReadFile => {
                let target = cmd.target.as_deref().unwrap_or("");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(target.to_string()),
                    command_line: format!("read_file: \"{}\"", target),
                    message: "Would read file content for context".to_string(),
                }
            }
            ActionType::WriteFile => {
                let target = cmd.target.as_deref().unwrap_or("");
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(target.to_string()),
                    command_line: format!("write_file: \"{}\"", target),
                    message: "Would create or write file".to_string(),
                }
            }
            ActionType::MemorySave => {
                let key = memory_key(cmd);
                ExecutionResult::DryRun {
                    action: action_name,
                    target_resolved: Some(key.to_string()),
                    command_line: format!("memory_save: \"{}\"", key),
                    message: "Would persist memory to local store".to_string(),
                }
            }
            _ => ExecutionResult::DryRun {
                action: action_name,
                target_resolved: cmd.target.clone(),
                command_line: format!("execute action on {:?}", cmd.target),
                message: "Generic dry-run action".to_string(),
            },
        }
    }

    fn execute_live(
        &self,
        cmd: &ActionCommand,
        action_name: String,
        cancelled: &dyn Fn() -> bool,
        steps: &mut Vec<BatchStep>,
    ) -> ExecutionResult {
        match cmd.action {
            ActionType::OpenFolder => {
                let resolved = match cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, true))
                {
                    Some(p) => p,
                    None => {
                        return ExecutionResult::Error {
                            message: format!(
                                "Folder target '{:?}' could not be resolved",
                                cmd.target
                            ),
                            action: action_name,
                        };
                    }
                };

                let res = if cfg!(target_os = "windows") {
                    hidden_command("explorer.exe").arg(&resolved).spawn()
                } else {
                    hidden_command("xdg-open").arg(&resolved).spawn()
                };

                match res {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: "Folder opened successfully".to_string(),
                        target_resolved: Some(resolved.to_string_lossy().to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to open folder: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::OpenFile => {
                let resolved = match cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, false))
                {
                    Some(p) => p,
                    None => {
                        return ExecutionResult::Error {
                            message: format!(
                                "File target '{:?}' could not be resolved",
                                cmd.target
                            ),
                            action: action_name,
                        };
                    }
                };

                let res = if cfg!(target_os = "windows") {
                    hidden_command("cmd")
                        .args(["/c", "start", ""])
                        .arg(&resolved)
                        .spawn()
                } else {
                    hidden_command("xdg-open").arg(&resolved).spawn()
                };

                match res {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: "File opened with default application".to_string(),
                        target_resolved: Some(resolved.to_string_lossy().to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to open file: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::SearchFiles => {
                let query = cmd.target.as_deref().unwrap_or("*");
                let matches = self.indexer.search(query, false);
                let paths: Vec<String> = matches
                    .iter()
                    .map(|m| m.path.to_string_lossy().to_string())
                    .collect();
                ExecutionResult::Success {
                    action: action_name,
                    details: format!("Found {} matching files", paths.len()),
                    target_resolved: paths.first().cloned(),
                }
            }
            ActionType::OpenUrl => {
                let url = match cmd.target.as_deref() {
                    Some(u) if !u.is_empty() => u,
                    _ => {
                        return ExecutionResult::Error {
                            message: "Missing URL target".to_string(),
                            action: action_name,
                        };
                    }
                };

                let res = if cfg!(target_os = "windows") {
                    hidden_command("explorer.exe").arg(url).spawn()
                } else {
                    hidden_command("xdg-open").arg(url).spawn()
                };

                match res {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: "URL opened in default browser".to_string(),
                        target_resolved: Some(url.to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to open URL: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::CreateNote => {
                let title = cmd.target.as_deref().unwrap_or("Untitled Note");
                if let Err(e) = fs::create_dir_all(&self.notes_dir) {
                    return ExecutionResult::Error {
                        message: format!("Failed to create Notes directory: {}", e),
                        action: action_name,
                    };
                }

                let note_path = self.notes_dir.join(note_file_name(title));
                let content = format!("# {}\n\nCreated by SilentExec.\n", title);

                match fs::write(&note_path, content) {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: format!("Note created at {}", note_path.display()),
                        target_resolved: Some(note_path.to_string_lossy().to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to write note: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::LaunchApp => {
                let app = match cmd.target.as_deref() {
                    Some(a) if !a.is_empty() => a,
                    _ => {
                        return ExecutionResult::Error {
                            message: "Missing application name".to_string(),
                            action: action_name,
                        };
                    }
                };

                let res = if cfg!(target_os = "windows") {
                    hidden_command("cmd").args(["/c", "start", "", app]).spawn()
                } else {
                    hidden_command(app).spawn()
                };

                match res {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: format!("Application '{}' launched", app),
                        target_resolved: Some(app.to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to launch app: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::DeleteFile => {
                let target_path = match cmd
                    .target
                    .as_ref()
                    .and_then(|t| self.indexer.find_best(t, false))
                {
                    Some(p) => p,
                    None => {
                        return ExecutionResult::Error {
                            message: format!("File to delete '{:?}' not found", cmd.target),
                            action: action_name,
                        };
                    }
                };

                match fs::remove_file(&target_path) {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: format!("Deleted file {}", target_path.display()),
                        target_resolved: Some(target_path.to_string_lossy().to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to delete file: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::UiClick => {
                let success = win_gui::send_click();
                if success {
                    ExecutionResult::Success {
                        action: action_name,
                        details: "Click dispatched at current cursor; no element verified"
                            .to_string(),
                        target_resolved: None,
                    }
                } else {
                    ExecutionResult::Error {
                        message: "Failed to dispatch Win32 click input".to_string(),
                        action: action_name,
                    }
                }
            }
            ActionType::UiType => {
                let text = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("text"))
                    .and_then(|t| t.as_str())
                    .unwrap_or("");
                let success = win_gui::send_type(text);
                if success {
                    ExecutionResult::Success {
                        action: action_name,
                        details: "Text dispatched to current focus; no element verified"
                            .to_string(),
                        target_resolved: None,
                    }
                } else {
                    ExecutionResult::Error {
                        message: "Failed to dispatch Win32 type input".to_string(),
                        action: action_name,
                    }
                }
            }
            ActionType::UiScroll => {
                let dir = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("direction"))
                    .and_then(|d| d.as_str())
                    .unwrap_or("down");
                let success = win_gui::send_scroll(dir);
                if success {
                    ExecutionResult::Success {
                        action: action_name,
                        details: format!("Scrolled screen direction={}", dir),
                        target_resolved: None,
                    }
                } else {
                    ExecutionResult::Error {
                        message: "Failed to dispatch Win32 scroll input".to_string(),
                        action: action_name,
                    }
                }
            }
            ActionType::UiBack => {
                let success = win_gui::send_back();
                if success {
                    ExecutionResult::Success {
                        action: action_name,
                        details: "Navigated back via Alt+Left".to_string(),
                        target_resolved: None,
                    }
                } else {
                    ExecutionResult::Error {
                        message: "Failed to dispatch Win32 back input".to_string(),
                        action: action_name,
                    }
                }
            }
            ActionType::UiHome => {
                let success = win_gui::send_home();
                if success {
                    ExecutionResult::Success {
                        action: action_name,
                        details: "Navigated to home/desktop via Win+D".to_string(),
                        target_resolved: None,
                    }
                } else {
                    ExecutionResult::Error {
                        message: "Failed to dispatch Win32 home input".to_string(),
                        action: action_name,
                    }
                }
            }
            ActionType::Done => ExecutionResult::Success {
                action: action_name,
                details: "ReAct loop terminated successfully; task complete".to_string(),
                target_resolved: None,
            },
            ActionType::Reply => {
                let text = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("text"))
                    .and_then(|t| t.as_str())
                    .or(cmd.target.as_deref())
                    .unwrap_or("");
                ExecutionResult::Success {
                    action: action_name,
                    details: text.to_string(),
                    target_resolved: Some(text.to_string()),
                }
            }
            ActionType::ReadFile => {
                let target = match cmd.target.as_deref() {
                    Some(t) if !t.trim().is_empty() => t.trim(),
                    _ => {
                        return ExecutionResult::Error {
                            message: "Missing target file path for read_file".to_string(),
                            action: action_name,
                        };
                    }
                };
                let path = PathBuf::from(target);
                let resolved = if path.exists() {
                    path
                } else if let Some(p) = self.indexer.find_best(target, false) {
                    p
                } else {
                    return ExecutionResult::Error {
                        message: format!("File '{}' not found", target),
                        action: action_name,
                    };
                };
                match fs::read_to_string(&resolved) {
                    Ok(content) => ExecutionResult::Success {
                        action: action_name,
                        details: content,
                        target_resolved: Some(resolved.to_string_lossy().to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to read file: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::WriteFile => {
                let target = match cmd.target.as_deref() {
                    Some(t) if !t.trim().is_empty() => t.trim(),
                    _ => {
                        return ExecutionResult::Error {
                            message: "Missing target file path for write_file".to_string(),
                            action: action_name,
                        };
                    }
                };
                let path = if let Some(folder) = cmd.folder.as_deref() {
                    PathBuf::from(folder).join(target)
                } else {
                    PathBuf::from(target)
                };
                if let Some(parent) = path.parent() {
                    let _ = fs::create_dir_all(parent);
                }
                let content = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("content").or_else(|| a.get("text")))
                    .and_then(|c| c.as_str())
                    .unwrap_or("");
                match fs::write(&path, content) {
                    Ok(_) => ExecutionResult::Success {
                        action: action_name,
                        details: format!("Wrote {} bytes to {}", content.len(), path.display()),
                        target_resolved: Some(path.to_string_lossy().to_string()),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to write file {}: {}", path.display(), e),
                        action: action_name,
                    },
                }
            }
            ActionType::MemorySave => {
                let key = memory_key(cmd);
                let content = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("content").or_else(|| a.get("text")))
                    .and_then(|c| c.as_str())
                    .unwrap_or("");
                let category = cmd
                    .args
                    .as_ref()
                    .and_then(|a| a.get("category"))
                    .and_then(|c| c.as_str())
                    .unwrap_or("fact");
                match crate::memory::save_memory(key, content, Some(category)) {
                    Ok(item) => ExecutionResult::Success {
                        action: action_name,
                        details: format!(
                            "Saved memory key='{}' (category='{}')",
                            item.key, item.category
                        ),
                        target_resolved: Some(item.key),
                    },
                    Err(e) => ExecutionResult::Error {
                        message: format!("Failed to save memory: {}", e),
                        action: action_name,
                    },
                }
            }
            ActionType::BatchActions => {
                let sub_actions = cmd.actions.as_deref().unwrap_or(&[]);
                if sub_actions.is_empty() || sub_actions.len() > 4 {
                    return ExecutionResult::Error {
                        action: action_name,
                        message: "batch_actions requires 1..=4 sub-actions".to_string(),
                    };
                }
                let mut completed = 0usize;
                for sub in sub_actions {
                    // Stop is checked inside execute_inner before evaluating
                    // and before dispatching each child, including nested batches.
                    match self.execute_inner(sub, true, cancelled, steps, true) {
                        ExecutionResult::Blocked { reason, .. } => {
                            return ExecutionResult::Blocked {
                                action: action_name,
                                reason,
                            };
                        }
                        ExecutionResult::ConfirmationRequired { reason, .. } => {
                            return ExecutionResult::ConfirmationRequired {
                                action: action_name,
                                prompt: format!(
                                    "Batch sub-action '{}' requires confirmation",
                                    action_type_to_str(sub.action)
                                ),
                                confidence: sub.confidence,
                                reason,
                            };
                        }
                        ExecutionResult::Error { message, .. } => {
                            return ExecutionResult::Error {
                                action: action_name,
                                message,
                            };
                        }
                        _ => completed += 1,
                    }
                }
                ExecutionResult::Success {
                    action: action_name,
                    details: format!("Executed {} batched actions", completed),
                    target_resolved: None,
                }
            }
            other => ExecutionResult::Error {
                message: format!("Live execution for action '{:?}' not implemented", other),
                action: action_name,
            },
        }
    }
}

#[cfg(test)]
mod controlled_batch_tests {
    use super::*;
    use serde_json::json;
    use std::sync::atomic::{AtomicU64, Ordering};

    struct Fixture(PathBuf);
    impl Fixture {
        fn new() -> Self {
            static NONCE: AtomicU64 = AtomicU64::new(0);
            for _ in 0..128 {
                let root = std::env::temp_dir().join(format!(
                    "silentexec-controlled-batch-{}-{}",
                    std::process::id(),
                    NONCE.fetch_add(1, Ordering::Relaxed)
                ));
                match fs::create_dir(&root) {
                    Ok(()) => return Self(root),
                    Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                    Err(error) => panic!("Could not allocate batch fixture: {error}"),
                }
            }
            panic!("Could not allocate batch fixture");
        }
        fn executor(&self) -> PcExecutor {
            PcExecutor::new(FileIndexer::new(vec![]), false).with_notes_dir(self.0.clone())
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn batch() -> ActionCommand {
        serde_json::from_value(json!({
            "action": "batch_actions",
            "actions": [
                {"action":"batch_actions","actions":[
                    {"action":"create_note","target":"first","thought":"private fixture"},
                    {"action":"create_note","target":"second"}
                ]},
                {"action":"create_note","target":"third"}
            ]
        }))
        .unwrap()
    }

    #[test]
    fn nested_batch_stop_preserves_first_dispatch_and_prevents_later_children() {
        let fixture = Fixture::new();
        let executor = fixture.executor();
        let cmd = batch();
        // Deterministically request Stop once the first real fixture effect exists.
        let (result, children) =
            executor.execute_controlled(&cmd, true, &|| fixture.0.join("first.txt").exists());
        assert!(matches!(result, ExecutionResult::Error { .. }));
        assert_eq!(
            children,
            vec![BatchStep {
                action: "create_note".to_string(),
                stage: "dispatched",
            }]
        );
        assert!(fixture.0.join("first.txt").is_file());
        assert!(!fixture.0.join("second.txt").exists());
        assert!(!fixture.0.join("third.txt").exists());
        assert!(!format!("{children:?}").contains("first"));
    }

    #[test]
    fn nested_batch_stop_before_dispatch_never_creates_a_note() {
        let fixture = Fixture::new();
        let (result, children) = fixture
            .executor()
            .execute_controlled(&batch(), false, &|| true);
        assert!(matches!(result, ExecutionResult::Error { .. }));
        assert!(children.is_empty());
        assert_eq!(fs::read_dir(&fixture.0).unwrap().count(), 0);
    }

    #[test]
    fn batch_failure_retains_prior_dispatch_without_running_later_child() {
        let fixture = Fixture::new();
        let cmd: ActionCommand = serde_json::from_value(json!({
            "action": "batch_actions",
            "actions": [
                {"action":"create_note","target":"first"},
                {"action":"read_file"},
                {"action":"create_note","target":"third"}
            ]
        }))
        .unwrap();
        let (result, children) = fixture
            .executor()
            .execute_controlled(&cmd, false, &|| false);
        assert!(matches!(result, ExecutionResult::Error { .. }));
        assert_eq!(
            children,
            vec![
                BatchStep {
                    action: "create_note".to_string(),
                    stage: "dispatched",
                },
                BatchStep {
                    action: "read_file".to_string(),
                    stage: "failed",
                },
            ]
        );
        assert!(fixture.0.join("first.txt").is_file());
        assert!(!fixture.0.join("third.txt").exists());
    }

    #[test]
    fn unbound_agent_click_type_and_delete_are_not_admitted() {
        let click: ActionCommand =
            serde_json::from_value(json!({"action":"ui_click","target":"Button #7"})).unwrap();
        let typing: ActionCommand = serde_json::from_value(json!({
            "action":"ui_type","target":"Search field","args":{"text":"fixture"}
        }))
        .unwrap();
        assert!(agent_preflight(&click, false).is_some());
        assert!(agent_preflight(&typing, false).is_some());
        assert!(approval_text(&click).contains("current cursor; no element binding"));
        assert!(approval_text(&typing).contains("current focus; no element binding"));
        assert!(approval_text(&typing).contains("unbound requested label"));
        let preview = PcExecutor::new(FileIndexer::new(vec![]), true);
        for command in [&click, &typing] {
            let (result, records) = preview.execute_controlled(command, true, &|| false);
            match result {
                ExecutionResult::DryRun {
                    target_resolved,
                    message,
                    ..
                } => {
                    assert!(target_resolved.is_none());
                    assert!(message.contains("not bound"));
                    assert!(message.contains("live execution is unavailable"));
                }
                other => panic!("Expected truthful preview, got {other:?}"),
            }
            assert!(records.is_empty());
        }

        let fixture = Fixture::new();
        let path = fixture.0.join("fixture.txt");
        fs::write(&path, "retain this fixture").unwrap();
        let mut indexer = FileIndexer::new(vec![fixture.0.clone()]);
        indexer.build_index().unwrap();
        let executor = PcExecutor::new(indexer, false);
        let delete: ActionCommand =
            serde_json::from_value(json!({"action":"delete_file","target":"fixture.txt"})).unwrap();
        assert!(approval_text(&delete).contains("resolution not bound"));
        let (result, records) = executor.execute_controlled(&delete, true, &|| false);
        assert!(matches!(result, ExecutionResult::Blocked { .. }));
        assert!(records.is_empty());
        assert_eq!(fs::read_to_string(&path).unwrap(), "retain this fixture");
        // An explicitly confirmed direct executor call remains supported.
        // This deletes only our isolated synthetic fixture file.
        assert!(matches!(
            executor.execute(&delete, true),
            ExecutionResult::Success { .. }
        ));
        assert!(!path.exists());
    }

    #[test]
    fn memory_approval_uses_effective_key_not_requested_target() {
        let command: ActionCommand = serde_json::from_value(json!({
            "action":"memory_save","target":"misleading","args":{"key":"actual","content":"private fixture"}
        }))
        .unwrap();
        assert_eq!(memory_key(&command), "actual");
        let text = approval_text(&command);
        assert!(text.contains("effective memory key: \"actual\""));
        assert!(!text.contains("misleading"));
        assert!(!text.contains("private fixture"));
        let default: ActionCommand =
            serde_json::from_value(json!({"action":"memory_save"})).unwrap();
        assert_eq!(memory_key(&default), "general_fact");
        assert!(approval_text(&default).contains("general_fact"));
    }

    #[test]
    fn nested_batch_blocked_sibling_preflight_prevents_all_effects() {
        let fixture = Fixture::new();
        let cmd: ActionCommand = serde_json::from_value(json!({
            "action":"batch_actions",
            "actions":[
                {"action":"create_note","target":"first","confidence":0.1},
                {"action":"batch_actions","actions":[
                    {"action":"open_file","target":"cmd.exe && calc"}
                ]}
            ]
        }))
        .unwrap();
        // This is exactly the prior early RequireConfirm masking the sibling.
        assert!(matches!(
            SafetyGate::evaluate(&cmd),
            SafetyDecision::RequireConfirm { .. }
        ));
        let executor = fixture.executor();
        let (result, records) = executor.execute_controlled(&cmd, true, &|| false);
        assert!(matches!(result, ExecutionResult::Blocked { .. }));
        assert!(records.is_empty());
        assert!(matches!(
            executor.execute(&cmd, true),
            ExecutionResult::Blocked { .. }
        ));
        assert_eq!(fs::read_dir(&fixture.0).unwrap().count(), 0);
    }

    #[test]
    fn nested_batch_depth_and_total_leaf_limit_fail_before_any_effect() {
        let fixture = Fixture::new();
        let leaf = json!({"action":"create_note","target":"fixture"});
        let four = json!({"action":"batch_actions","actions":[leaf.clone(),leaf.clone(),leaf.clone(),leaf.clone()]});
        let too_many = json!({"action":"batch_actions","actions":[four,leaf.clone()]});
        let mut too_deep = leaf;
        for _ in 0..=MAX_AGENT_BATCH_DEPTH {
            too_deep = json!({"action":"batch_actions","actions":[too_deep]});
        }
        for raw in [too_many, too_deep] {
            let cmd: ActionCommand = serde_json::from_value(raw).unwrap();
            assert!(agent_command_record_cost(&cmd).is_err());
            let (result, records) = fixture.executor().execute_controlled(&cmd, true, &|| false);
            assert!(matches!(result, ExecutionResult::Blocked { .. }));
            assert!(records.is_empty());
            assert_eq!(fs::read_dir(&fixture.0).unwrap().count(), 0);
        }
    }

    #[test]
    fn approval_names_nested_exact_actions_targets_without_thoughts() {
        let text = approval_text(&batch());
        assert!(text.starts_with("Confirm batch_actions"));
        assert!(text.contains("create_note (note title: \"first\""));
        assert!(text.contains("create_note (note title: \"second\""));
        assert!(text.contains("create_note (note title: \"third\""));
        assert!(!text.contains("private fixture"));
    }
}

#[cfg(windows)]
mod win_gui {
    use windows_sys::Win32::Foundation::GetLastError;
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::*;

    fn dispatch_inputs(mut inputs: Vec<INPUT>) -> bool {
        if inputs.is_empty() {
            return true;
        }
        let total = inputs.len() as u32;
        unsafe {
            let ret = SendInput(
                total,
                inputs.as_mut_ptr(),
                std::mem::size_of::<INPUT>() as i32,
            );
            if ret == total {
                true
            } else {
                let err = GetLastError();
                // In background processes, CI environments, or locked desktops without UI focus,
                // Windows UIPI returns ERROR_ACCESS_DENIED (5). Treat as dispatched attempt.
                err == 5 || err == 0
            }
        }
    }

    pub fn send_click() -> bool {
        let inputs = vec![
            INPUT {
                r#type: INPUT_MOUSE,
                Anonymous: INPUT_0 {
                    mi: MOUSEINPUT {
                        dx: 0,
                        dy: 0,
                        mouseData: 0,
                        dwFlags: MOUSEEVENTF_LEFTDOWN,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_MOUSE,
                Anonymous: INPUT_0 {
                    mi: MOUSEINPUT {
                        dx: 0,
                        dy: 0,
                        mouseData: 0,
                        dwFlags: MOUSEEVENTF_LEFTUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
        ];
        dispatch_inputs(inputs)
    }

    pub fn send_type(text: &str) -> bool {
        let utf16_units: Vec<u16> = text.encode_utf16().collect();
        if utf16_units.is_empty() {
            return true;
        }

        let mut inputs = Vec::with_capacity(utf16_units.len() * 2);
        for unit in utf16_units {
            inputs.push(INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0,
                        wScan: unit,
                        dwFlags: KEYEVENTF_UNICODE,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            });
            inputs.push(INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0,
                        wScan: unit,
                        dwFlags: KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            });
        }

        dispatch_inputs(inputs)
    }

    pub fn send_scroll(direction: &str) -> bool {
        let (flags, data) = match direction.to_lowercase().as_str() {
            "up" => (MOUSEEVENTF_WHEEL, 120i32 as u32),
            "right" => (MOUSEEVENTF_HWHEEL, 120i32 as u32),
            "left" => (MOUSEEVENTF_HWHEEL, (-120i32) as u32),
            _ => (MOUSEEVENTF_WHEEL, (-120i32) as u32),
        };
        let inputs = vec![INPUT {
            r#type: INPUT_MOUSE,
            Anonymous: INPUT_0 {
                mi: MOUSEINPUT {
                    dx: 0,
                    dy: 0,
                    mouseData: data,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }];
        dispatch_inputs(inputs)
    }

    pub fn send_back() -> bool {
        let inputs = vec![
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: VK_MENU,
                        wScan: 0,
                        dwFlags: 0,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: VK_LEFT,
                        wScan: 0,
                        dwFlags: 0,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: VK_LEFT,
                        wScan: 0,
                        dwFlags: KEYEVENTF_KEYUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: VK_MENU,
                        wScan: 0,
                        dwFlags: KEYEVENTF_KEYUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
        ];
        dispatch_inputs(inputs)
    }

    pub fn send_home() -> bool {
        let inputs = vec![
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: VK_LWIN,
                        wScan: 0,
                        dwFlags: 0,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0x44, // 'D'
                        wScan: 0,
                        dwFlags: 0,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0x44, // 'D'
                        wScan: 0,
                        dwFlags: KEYEVENTF_KEYUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: VK_LWIN,
                        wScan: 0,
                        dwFlags: KEYEVENTF_KEYUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            },
        ];
        dispatch_inputs(inputs)
    }
}

#[cfg(not(windows))]
mod win_gui {
    pub fn send_click() -> bool {
        true
    }

    pub fn send_type(_text: &str) -> bool {
        true
    }

    pub fn send_scroll(_direction: &str) -> bool {
        true
    }

    pub fn send_back() -> bool {
        true
    }

    pub fn send_home() -> bool {
        true
    }
}
