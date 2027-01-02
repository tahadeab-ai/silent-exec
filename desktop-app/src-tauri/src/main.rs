// Prevents additional console window on Windows in release, DO NOT REMOVE!!
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod agent_history;
mod local_chat;
mod local_chat_attachment;

use serde::{Deserialize, Serialize};
use silent_exec_core::{ActionCommand, ExecutionMode, SafetyDecision, SafetyGate};
use silent_exec_pc::executor::{
    agent_command_record_cost, agent_preflight, approval_text, BatchStep,
    MAX_AGENT_TASK_RECORDS,
};
use silent_exec_pc::{
    action_type_to_str, AppConfig, ExecutionResult, FastRuleRouter,
    FileIndexer, GooseAcpRunner, GooseStatus, McpHub, McpHubServerEntry, McpHubTool,
    McpServerConfig, McpTool, MemoryItem, ModelDownloadInfo, ModelManager, ModelReleaseInfo,
    PcAgentLoop, PcExecutor, RuntimeManager, SelfUpdater, SetupResult,
};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, State};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StepInfo {
    pub step_index: usize,
    pub total_steps: usize,
    pub stage: String,
    pub description: String,
    pub action: Option<String>,
    pub details: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thought: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExecutionReport {
    pub success: bool,
    pub query: String,
    pub steps: Vec<StepInfo>,
    pub message: String,
    pub requires_confirm: bool,
    pub pending_step_index: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BridgeStatusResponse {
    pub is_running: bool,
    pub address: Option<String>,
    pub token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfigDto {
    pub language: String,
    pub mode: String,
    pub active_model_tag: Option<String>,
    pub fast_router_enabled: bool,
    pub disable_thinking: bool,
    pub omniparser_url: String,
    pub disabled_tools: Vec<String>,
    pub backend: String,
    pub ollama_url: String,
    pub ollama_model: String,
    pub openai_api_key_saved: bool,
    pub bridge_running: bool,
    pub bridge_url: Option<String>,
    pub bridge_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackendTestResult {
    pub model: String,
    pub request_id: u64,
    pub success: bool,
    pub latency_ms: u64,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct McpServerDto {
    pub name: String,
    pub command: String,
    pub args: Vec<String>,
    pub enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateInfoDto {
    pub current_version: String,
    pub latest_version: String,
    pub tag_name: String,
    pub download_url: String,
    pub sha256_url: String,
    pub update_available: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RuntimeStatusDto {
    pub is_running: bool,
    pub endpoint: String,
    pub server_path: Option<String>,
}

type BridgeInstance = (SocketAddr, Arc<AtomicBool>, JoinHandle<()>);

struct AppState {
    bridge_handle: Mutex<Option<BridgeInstance>>,
    agent_task: Arc<Mutex<AgentTaskState>>,
    agent_history: Arc<agent_history::AgentHistoryStore>,
    download_cancellations: Mutex<HashMap<String, Arc<AtomicBool>>>,
    mcp_hub: Arc<McpHub>,
}

#[derive(Default)]
struct AgentTaskState {
    busy: bool,
    auxiliary_probe_active: bool,
    auxiliary_probe_blocked: bool,
    cancelled: bool,
    pending: Option<(usize, usize, ActionCommand, ExecutionMode)>,
    next_approval: usize,
    // An approval is not claimable until its inert history is durably published.
    pending_published: bool,
    // Memory-only association; never persisted as an actionable checkpoint.
    history_owner: Option<agent_history::HistoryOwner>,
}

// Models discovery/test owns no Agent task or approval. Reserve only this
// independent admission fence while the ChatStore lock serializes Chat.
// Agent admission checks the same state atomically; the mutex is not held
// across model IO. An uncertain auxiliary cleanup leaves the fence blocked.
struct AuxiliaryAgentFence(Arc<Mutex<AgentTaskState>>);
impl AuxiliaryAgentFence {
    fn begin(state: Arc<Mutex<AgentTaskState>>) -> Result<Self, String> {
        {
            let mut task = state.lock().map_err(|_| "Agent state unavailable")?;
            if task.busy || task.pending.is_some() || task.auxiliary_probe_active {
                return Err("Finish the existing Agent or model request first.".into());
            }
            task.auxiliary_probe_active = true;
            task.auxiliary_probe_blocked = true;
        }
        Ok(Self(state))
    }
    fn finish_verified_idle(&self) -> Result<(), String> {
        let mut task = self.0.lock().map_err(|_| "Agent state unavailable")?;
        if !task.auxiliary_probe_active || task.busy || task.pending.is_some() {
            return Err("Auxiliary model admission no longer valid.".into());
        }
        task.auxiliary_probe_blocked = false;
        Ok(())
    }
    fn require_clear(state: &Mutex<AgentTaskState>) -> Result<(), String> {
        let task = state.lock().map_err(|_| "Agent state unavailable")?;
        if task.auxiliary_probe_active || task.auxiliary_probe_blocked {
            return Err("Previous model probe cleanup is unverified. Choose Refresh or Test in Models.".into());
        }
        Ok(())
    }
}
impl Drop for AuxiliaryAgentFence {
    fn drop(&mut self) {
        if let Ok(mut task) = self.0.lock() {
            task.auxiliary_probe_active = false;
            // blocked remains until exact auxiliary idle was observed.
        }
    }
}

struct AgentLease(Arc<Mutex<AgentTaskState>>);

impl AgentLease {
    fn begin(state: Arc<Mutex<AgentTaskState>>) -> Result<Self, String> {
        {
            let mut task = state.lock().map_err(|_| "Agent state unavailable")?;
            if task.busy || task.pending.is_some() || task.auxiliary_probe_active || task.auxiliary_probe_blocked {
                return Err("Finish, cancel or dismiss the existing Agent or model task first.".to_string());
            }
            task.busy = true;
            task.cancelled = false;
            task.history_owner = None;
            task.pending_published = false;
        }
        Ok(Self(state))
    }

    fn record_start(
        &self,
        store: &agent_history::AgentHistoryStore,
        goal: &str,
    ) -> Result<(), String> {
        let mut task = self.0.lock().map_err(|_| "Agent state unavailable")?;
        if task.cancelled || !task.busy || task.history_owner.is_some() {
            return Err("Agent task no longer admits execution.".to_string());
        }
        task.history_owner = Some(store.begin(goal)?);
        Ok(())
    }

    fn record_resume(&self, store: &agent_history::AgentHistoryStore) -> Result<(), String> {
        let task = self.0.lock().map_err(|_| "Agent state unavailable")?;
        if task.cancelled || !task.busy {
            return Err("Agent approval was cancelled.".to_string());
        }
        let owner = task.history_owner.as_ref().ok_or("No live Agent history record.")?;
        store.update(owner, agent_history::TaskStatus::Running, &[])
    }

    fn record_finish(
        &self,
        store: &agent_history::AgentHistoryStore,
        result: Result<ExecutionReport, String>,
        declined: bool,
    ) -> Result<ExecutionReport, String> {
        self.record_finish_with_partial(store, result, declined, false)
    }

    fn record_finish_with_partial(
        &self,
        store: &agent_history::AgentHistoryStore,
        result: Result<ExecutionReport, String>,
        declined: bool,
        partial_stopped: bool,
    ) -> Result<ExecutionReport, String> {
        use agent_history::TaskStatus;
        let mut task = self.0.lock().map_err(|_| "Agent state unavailable")?;
        let owner = match task.history_owner.as_ref() {
            Some(owner) => owner,
            None if task.cancelled => {
                return Err("Agent cancelled; previous actions may have taken effect.".to_string())
            }
            None => return Err(
                "Live Agent history record is unavailable; previous actions may have taken effect."
                    .to_string(),
            ),
        };
        let (mut status, steps) = match &result {
            Ok(report) => agent_history::summary(report),
            Err(_) => (TaskStatus::Failed, vec![]),
        };
        if task.cancelled {
            status = TaskStatus::Cancelled;
        } else if declined {
            status = TaskStatus::Declined;
        } else if partial_stopped {
            // Earlier preview steps are real, but an interrupted loop is not a
            // successfully completed preview. Do not fabricate an action step.
            status = TaskStatus::Failed;
        }
        let saved = store.update(owner, status, &steps);
        if saved.is_ok() && status == TaskStatus::AwaitingApproval && task.pending.is_some() {
            task.pending_published = true;
        } else {
            task.history_owner = None;
            task.pending = None;
            task.pending_published = false;
        }
        if saved.is_err() {
            return Err("Agent history could not be updated. No further action was dispatched; previously started actions may have taken effect.".to_string());
        }
        if task.cancelled {
            return Err("Agent cancelled; previous actions may have taken effect.".to_string());
        }
        result
    }

    fn cancelled(&self) -> bool {
        self.0.lock().map(|task| task.cancelled).unwrap_or(true)
    }

    fn check(&self) -> Result<(), String> {
        if self.cancelled() {
            Err("Agent cancelled; no further action dispatched. Previously started actions may have taken effect.".to_string())
        } else {
            Ok(())
        }
    }

    fn park(&self, step: usize, cmd: ActionCommand, mode: ExecutionMode) -> Result<usize, String> {
        let mut task = self.0.lock().map_err(|_| "Agent state unavailable")?;
        if task.cancelled {
            return Err("Agent cancelled; approval discarded.".to_string());
        }
        if !task.busy || task.pending.is_some() || task.history_owner.is_none() {
            return Err("No exclusive active agent task for approval.".to_string());
        }
        task.next_approval = task
            .next_approval
            .checked_add(1)
            .ok_or("Approval identifier exhausted")?;
        let token = task.next_approval;
        task.pending = Some((token, step, cmd, mode));
        task.pending_published = false;
        Ok(token)
    }

    fn claim(
        state: Arc<Mutex<AgentTaskState>>,
        token: usize,
    ) -> Result<(Self, usize, ActionCommand, ExecutionMode), String> {
        let (step, cmd, mode) = {
            let mut task = state.lock().map_err(|_| "Agent state unavailable")?;
            if task.busy
                || task.auxiliary_probe_active || task.auxiliary_probe_blocked
                || task.cancelled
                || !task.pending_published
                || task.history_owner.is_none()
                || task.pending.as_ref().map(|entry| entry.0) != Some(token)
            {
                return Err("No matching pending approval; refresh the agent task.".to_string());
            }
            let (_, step, cmd, mode) = task.pending.take().ok_or("No pending approval")?;
            task.pending_published = false;
            task.busy = true;
            (step, cmd, mode)
        };
        Ok((Self(state), step, cmd, mode))
    }
}

impl Drop for AgentLease {
    fn drop(&mut self) {
        if let Ok(mut task) = self.0.lock() {
            task.busy = false;
            if !task.pending_published {
                // An unwound worker's unpublished approval must not become actionable.
                task.pending = None;
                task.history_owner = None;
            }
        }
    }
}

fn create_default_executor(dry_run: bool) -> PcExecutor {
    let indexer = FileIndexer::new(FileIndexer::default_user_roots());
    PcExecutor::new(indexer, dry_run)
}

fn format_execution_result(res: ExecutionResult) -> (String, String) {
    match res {
        ExecutionResult::Success { details, .. } => ("dispatched".to_string(), details),
        ExecutionResult::DryRun { message, .. } => {
            ("preview".to_string(), format!("Simulation: {}", message))
        }
        ExecutionResult::Error { message, .. } => ("failed".to_string(), message),
        ExecutionResult::Blocked { reason, .. } => ("blocked".to_string(), reason),
        ExecutionResult::ConfirmationRequired { prompt, .. } => {
            ("awaiting_confirm".to_string(), prompt)
        }
    }
}

// ---------------------------------------------------------
// Commands (100% Non-Blocking async fn)
// ---------------------------------------------------------

#[tauri::command]
async fn get_app_config(state: State<'_, AppState>) -> Result<AppConfigDto, String> {
    let bridge_guard = state.bridge_handle.lock().unwrap();
    let (running, url, token) = match &*bridge_guard {
        Some((addr, _, _)) => (
            true,
            Some(format!("http://{}", addr)),
            Some("silent-exec-secret".to_string()),
        ),
        None => (false, None, None),
    };

    let cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())?;
    let openai_api_key_saved = cfg.has_legacy_openai_key();
    Ok(AppConfigDto {
        language: cfg.language,
        mode: cfg.mode,
        active_model_tag: cfg.active_model_tag,
        fast_router_enabled: cfg.fast_router_enabled,
        disable_thinking: cfg.disable_thinking,
        omniparser_url: cfg.omniparser_url,
        disabled_tools: cfg.disabled_tools,
        backend: cfg.backend,
        ollama_url: cfg.ollama_url,
        ollama_model: cfg.ollama_model,
        openai_api_key_saved,
        bridge_running: running,
        bridge_url: url,
        bridge_token: token,
    })
}

// Serialize native settings read-modify-save transactions within this desktop process.
static CONFIG_EDIT_LOCK: Mutex<()> = Mutex::new(());

#[tauri::command]
async fn save_app_config(
    language: Option<String>,
    mode: Option<String>,
    active_model_tag: Option<String>,
    fast_router_enabled: Option<bool>,
    disable_thinking: Option<bool>,
    omniparser_url: Option<String>,
    disabled_tools: Option<Vec<String>>,
    backend: Option<String>,
    ollama_url: Option<String>,
    ollama_model: Option<String>,
) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || {
        let _edit = CONFIG_EDIT_LOCK.lock().map_err(|_| "Settings lock unavailable; no settings were changed.")?;
        let mut cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())?;
        if let Some(l) = language {
            cfg.language = l;
        }
        if let Some(m) = mode {
            cfg.mode = m;
        }
        if let Some(t) = active_model_tag {
            cfg.active_model_tag = Some(t);
        }
        if let Some(f) = fast_router_enabled {
            cfg.fast_router_enabled = f;
        }
        if let Some(dt) = disable_thinking {
            cfg.disable_thinking = dt;
        }
        if let Some(op) = omniparser_url {
            cfg.omniparser_url = op;
        }
        if let Some(tools) = disabled_tools {
            cfg.disabled_tools = tools;
        }
        if let Some(b) = backend {
            if b == "openai_compat" && cfg.backend != b {
                return Err("OpenAI-compatible provider is unavailable pending secure credential qualification.".into());
            }
            cfg.backend = b;
        }
        if let Some(ou) = ollama_url {
            cfg.ollama_url = ou;
        }
        if let Some(om) = ollama_model {
            cfg.ollama_model = om;
        }
        // No ordinary settings mutation updates or clears the legacy credential.
        cfg.save()
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

fn approval_boundary(message: &str) -> String {
    format!("{message} Only this approved command will be attempted; any remaining goal will not resume automatically.")
}

fn approved_command_summary(stage: &str, details: &str) -> String {
    let outcome = if stage == "dispatched" {
        format!("Approved command dispatched. {details}")
    } else {
        details.to_string()
    };
    format!("{outcome} The Agent stopped at the approved command. Any remaining goal did not run. Goal completion was not independently verified.")
}

// The current desktop Agent model loop is not qualified (including its
// local URL and PATH-based transport). The old fast-router default is not
// an explicit rule-only action selection. Hold all task dispatch before
// either route, while leaving stored preferences/history intact.
fn agent_dispatch_admission() -> Result<(), String> {
    Err("Agent execution is held pending provider and action qualification. No provider request or action was dispatched.".into())
}

// Seed only an explicitly present field from a successfully parsed existing
// config, never AppConfig::load() fallback defaults or a missing field.
fn initial_chat_model_hint(path: &std::path::Path) -> Option<String> {
    let text = std::fs::read_to_string(path).ok()?;
    let config: AppConfig = serde_json::from_str(&text).ok()?;
    let raw: serde_json::Value = serde_json::from_str(&text).ok()?;
    (raw.get("ollama_model")?.as_str()? == config.ollama_model.as_str())
        .then_some(config.ollama_model)
}

fn load_agent_config(path: &std::path::Path) -> Result<AppConfig, String> {
    AppConfig::load_for_edit(path)
        .map_err(|_| "Agent settings unavailable; no action was dispatched.".to_string())
}

fn append_batch_steps(steps: &mut Vec<StepInfo>, index: usize, children: Vec<BatchStep>) {
    for child in children {
        steps.push(StepInfo {
            thought: None,
            step_index: index,
            total_steps: index,
            stage: child.stage.to_string(),
            description: format!("Batch child: {}", child.action),
            action: Some(child.action),
            details: Some("Batch child result; goal completion not verified.".to_string()),
        });
    }
}

#[tauri::command]
async fn execute_query(
    query: String,
    mode: Option<String>,
    state: State<'_, AppState>,
) -> Result<ExecutionReport, String> {
    let lease = AgentLease::begin(state.agent_task.clone())?;
    let history = state.agent_history.clone();
    tauri::async_runtime::spawn_blocking(move || {
        lease.check()?;
        let trimmed = query.trim();
        if trimmed.is_empty() {
            return Err("Query cannot be empty".to_string());
        }
        lease.record_start(&history, trimmed)?;
        let mut partial_stopped = false;
        let result = (|| {
            lease.check()?;
            agent_dispatch_admission()?;
            let cfg = load_agent_config(&AppConfig::default_config_path())?;
            let exec_mode = match mode.as_deref().unwrap_or(&cfg.mode) {
                "interactive" => ExecutionMode::Interactive,
                "dry_run" => ExecutionMode::DryRun,
                "silent" => ExecutionMode::Silent,
                _ => return Err("Unsupported agent execution mode.".to_string()),
            };

            let mut steps_out = Vec::new();
            let executor = create_default_executor(exec_mode == ExecutionMode::DryRun);

            // 1. Fast Rule Router check (if single command and enabled)
            if cfg.fast_router_enabled {
                if let Some(cmd) = FastRuleRouter::route(trimmed) {
                    let target_str = cmd.target.as_deref().unwrap_or("").to_string();
                    steps_out.push(StepInfo {
                        thought: cmd.thought.clone(),
                        step_index: 1,
                        total_steps: 1,
                        stage: "understanding".to_string(),
                        description: "Fast Rule Router matched (<15ms)".to_string(),
                        action: Some(action_type_to_str(cmd.action).to_string()),
                        details: Some(format!("Target: {}", target_str)),
                    });

                    if let Some(reason) = agent_preflight(&cmd, exec_mode == ExecutionMode::DryRun) {
                        steps_out.push(StepInfo {
                            thought: None,
                            step_index: 1,
                            total_steps: 1,
                            stage: "blocked".to_string(),
                            description: "Blocked before action admission".to_string(),
                            action: Some(action_type_to_str(cmd.action).to_string()),
                            details: Some(reason.clone()),
                        });
                        return Ok(ExecutionReport {
                            success: false,
                            query: query.clone(),
                            steps: steps_out,
                            message: reason,
                            requires_confirm: false,
                            pending_step_index: None,
                        });
                    }
                    let decision = SafetyGate::evaluate(&cmd);
                    match decision {
                        SafetyDecision::Block { reason } => {
                            steps_out.push(StepInfo {
                                step_index: 1,
                                total_steps: 1,
                                stage: "blocked".to_string(),
                                description: "Blocked by Safety Gate".to_string(),
                                action: Some(action_type_to_str(cmd.action).to_string()),
                                details: Some(reason.clone()),

                                thought: cmd.thought.clone(),
                            });
                            return Ok(ExecutionReport {
                                success: false,
                                query: query.clone(),
                                steps: steps_out,
                                message: format!("Blocked: {}", reason),
                                requires_confirm: false,
                                pending_step_index: None,
                            });
                        }
                        SafetyDecision::RequireConfirm { reason } => {
                            if exec_mode != ExecutionMode::DryRun {
                                let approval = format!("{}: {}", approval_text(&cmd), reason);
                                let token = lease.park(1, cmd.clone(), exec_mode)?;
                                steps_out.push(StepInfo {
                                    step_index: 1,
                                    total_steps: 1,
                                    stage: "awaiting_confirm".to_string(),
                                    description: "User confirmation required".to_string(),
                                    action: Some(action_type_to_str(cmd.action).to_string()),
                                    details: Some(approval.clone()),

                                    thought: cmd.thought.clone(),
                                });
                                return Ok(ExecutionReport {
                                    success: false,
                                    query: query.clone(),
                                    steps: steps_out,
                                    message: approval_boundary(&approval),
                                    requires_confirm: true,
                                    pending_step_index: Some(token),
                                });
                            }
                        }
                        SafetyDecision::AllowSilent => {}
                    }

                    if exec_mode == ExecutionMode::Interactive {
                        let approval = approval_text(&cmd);
                        let token = lease.park(1, cmd.clone(), exec_mode)?;
                        steps_out.push(StepInfo {
                            thought: cmd.thought.clone(),
                            step_index: 1,
                            total_steps: 1,
                            stage: "awaiting_confirm".to_string(),
                            description: "Interactive mode: Confirm step".to_string(),
                            action: Some(action_type_to_str(cmd.action).to_string()),
                            details: Some(approval.clone()),
                        });
                        return Ok(ExecutionReport {
                            success: false,
                            query: query.clone(),
                            steps: steps_out,
                            message: approval_boundary(&approval),
                            requires_confirm: true,
                            pending_step_index: Some(token),
                        });
                    }

                    let dry_run = exec_mode == ExecutionMode::DryRun;
                    lease.check()?;
                    let (result, children) =
                        executor.execute_controlled(&cmd, dry_run, &|| lease.cancelled());
                    append_batch_steps(&mut steps_out, 1, children);
                    // record_finish records the inert dispatch result even if cancellation
                    // arrived while the executor was returning.
                    let (stage, details) = format_execution_result(result);
                    // Executor success means dispatch returned successfully, not that
                    // the OS reached the user's requested final state.
                    let summary = if stage == "dispatched" {
                        format!(
                            "Action dispatched; goal completion not independently verified. {}",
                            details
                        )
                    } else {
                        details.clone()
                    };

                    steps_out.push(StepInfo {
                        thought: cmd.thought.clone(),
                        step_index: 1,
                        total_steps: 1,
                        stage,
                        description: format!("Execute action '{}'", action_type_to_str(cmd.action)),
                        action: Some(action_type_to_str(cmd.action).to_string()),
                        details: Some(details),
                    });

                    return Ok(ExecutionReport {
                        success: false,
                        query: query.clone(),
                        steps: steps_out,
                        message: summary,
                        requires_confirm: false,
                        pending_step_index: None,
                    });
                }
            }

            // 2. Real Problem-Solving Agent Loop (PcAgentLoop: Local GGUF / Ollama / OpenAI / Goose + Pro Tools + MCP)
            let (loop_steps, summary, pending_cmd, stopped) =
                match PcAgentLoop::run_controlled_report(trimmed, &cfg, &executor, exec_mode, 8, &|| {
                    lease.cancelled()
                }) {
                    Ok((steps, summary, pending)) => (steps, summary, pending, false),
                    Err(failure) if failure.steps.is_empty() => return Err(failure.message),
                    Err(failure) => (failure.steps, failure.message, None, true),
                };
            partial_stopped = stopped;
            let cancelled = lease.cancelled();
            let total = loop_steps.len().max(1);
            for s in loop_steps {
                steps_out.push(StepInfo {
                    thought: if cancelled { None } else { s.thought },
                    step_index: s.step_index,
                    total_steps: total,
                    stage: s.stage,
                    description: format!("Step {}: {}", s.step_index, s.action_label),
                    action: Some(s.action_label),
                    details: Some(if cancelled {
                        "Partial step record; completion not verified.".to_string()
                    } else {
                        s.details
                    }),
                });
            }

            // Preserve inert action records before record_finish applies the
            // actual Cancelled/Blocked/Failed/Unverified history status.
            if stopped || cancelled {
                return Ok(ExecutionReport {
                    success: false,
                    query: query.clone(),
                    steps: steps_out,
                    message: "Agent stopped before independently verified completion; previous actions may have taken effect.".to_string(),
                    requires_confirm: false,
                    pending_step_index: None,
                });
            }

            if let Some(cmd) = pending_cmd {
                let token = match lease.park(total, cmd, exec_mode) {
                    Ok(token) => token,
                    Err(_) => {
                        for step in &mut steps_out {
                            step.thought = None;
                            step.details = Some("Partial step record; completion not verified.".to_string());
                        }
                        return Ok(ExecutionReport {
                            success: false,
                            query: query.clone(),
                            steps: steps_out,
                            message: "Agent approval could not be retained; previous actions may have taken effect.".to_string(),
                            requires_confirm: false,
                            pending_step_index: None,
                        });
                    }
                };
                return Ok(ExecutionReport {
                    success: false,
                    query: query.clone(),
                    steps: steps_out,
                    message: approval_boundary(&summary),
                    requires_confirm: true,
                    pending_step_index: Some(token),
                });
            }

            // The model's reply is not evidence that an OS task succeeded.
            // A model reply may be displayed, but action completion remains unverified.
            Ok(ExecutionReport {
                success: false,
                query: query.clone(),
                steps: steps_out,
                message: format!("Goal completion not independently verified. {}", summary),
                requires_confirm: false,
                pending_step_index: None,
            })
        })();
        lease.record_finish_with_partial(&history, result, false, partial_stopped)
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn run_agent_plan(
    query: String,
    mode: Option<String>,
    state: State<'_, AppState>,
) -> Result<ExecutionReport, String> {
    execute_query(query, mode, state).await
}

#[tauri::command]
async fn confirm_step(
    step_index: usize,
    proceed: bool,
    state: State<'_, AppState>,
) -> Result<ExecutionReport, String> {
    let (lease, step_index, cmd, mode) = AgentLease::claim(state.agent_task.clone(), step_index)?;
    let history = state.agent_history.clone();

    tauri::async_runtime::spawn_blocking(move || {
        if let Err(error) = lease.record_resume(&history) {
            return lease.record_finish(&history, Err(error), false);
        }
        let result = (|| {
            lease.check()?;
            let mut steps_out = Vec::new();
            if !proceed {
                steps_out.push(StepInfo {
                    thought: cmd.thought.clone(),
                    step_index,
                    total_steps: step_index,
                    stage: "failed".to_string(),
                    description: format!("Step {} skipped or cancelled by user", step_index),
                    action: Some(action_type_to_str(cmd.action).to_string()),
                    details: Some("User chose not to proceed".to_string()),
                });
                return Ok(ExecutionReport {
                    success: false,
                    query: "User skipped".to_string(),
                    steps: steps_out,
                    message: "Approval declined. The parked command and any remaining goal did not run.".to_string(),
                    requires_confirm: false,
                    pending_step_index: None,
                });
            }

            agent_dispatch_admission()?;
            if step_index.saturating_add(agent_command_record_cost(&cmd)?) > MAX_AGENT_TASK_RECORDS {
                return Err("Agent task record budget exhausted; no further action dispatched.".to_string());
            }
            let executor = create_default_executor(mode == ExecutionMode::DryRun);
            lease.check()?;
            // The consumed, matching approval permits this exact command. The
            // executor still evaluates SafetyGate again before acting.
            let (res, children) = executor.execute_controlled(&cmd, true, &|| lease.cancelled());
            append_batch_steps(&mut steps_out, step_index, children);
            // Do not lose the dispatch record if cancellation arrived during execution.
            let (stage, details) = format_execution_result(res);
            let summary_msg = approved_command_summary(&stage, &details);

            steps_out.push(StepInfo {
                thought: cmd.thought.clone(),
                step_index,
                total_steps: step_index,
                stage,
                description: format!(
                    "Approved command result: '{}'",
                    action_type_to_str(cmd.action)
                ),
                action: Some(action_type_to_str(cmd.action).to_string()),
                details: Some(details),
            });

            Ok(ExecutionReport {
                success: false,
                query: "Confirmed step".to_string(),
                steps: steps_out,
                message: summary_msg,
                requires_confirm: false,
                pending_step_index: None,
            })
        })();
        lease.record_finish(&history, result, !proceed)
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn list_models() -> Result<Vec<ModelReleaseInfo>, String> {
    tauri::async_runtime::spawn_blocking(|| {
        let cfg = AppConfig::load();
        let mgr = ModelManager::new(None)?;
        mgr.list_available_models(cfg.active_model_tag.as_deref())
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn check_runtime_status() -> Result<RuntimeStatusDto, String> {
    tauri::async_runtime::spawn_blocking(|| {
        let mgr = RuntimeManager::new(None)?;
        let server_path = mgr
            .find_llama_server_binary()
            .map(|p| p.to_string_lossy().to_string());
        let health_url = "http://127.0.0.1:8080/health";
        let is_running =
            silent_exec_pc::check_health_http(health_url, std::time::Duration::from_millis(500));
        Ok(RuntimeStatusDto {
            is_running,
            endpoint: "http://127.0.0.1:8080".to_string(),
            server_path,
        })
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn run_setup(model_tag: Option<String>) -> Result<SetupResult, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let tag = model_tag.unwrap_or_else(|| "v0.3.0-model".to_string());
        silent_exec_pc::run_setup(Some(&tag), None, None).map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn setup_runtime(model_tag: Option<String>) -> Result<SetupResult, String> {
    run_setup(model_tag).await
}

#[tauri::command]
async fn start_model_download(
    tag: String,
    window: tauri::Window,
    state: State<'_, AppState>,
) -> Result<ModelDownloadInfo, String> {
    // Preserve the public command signature but deny admission before catalog,
    // checksum, progress, cancellation-map, or filesystem operations.
    let _ = (tag, window, state);
    Err("Managed model download unavailable: a trusted pinned artifact manifest is required. Existing model files and partial downloads are unchanged.".into())
}

#[tauri::command]
async fn pause_model_download(tag: String, state: State<'_, AppState>) -> Result<(), String> {
    let mut cancellations = state.download_cancellations.lock().unwrap();
    if let Some(flag) = cancellations.remove(&tag) {
        flag.store(true, Ordering::SeqCst);
    }
    Ok(())
}

#[tauri::command]
async fn resume_model_download(
    tag: String,
    window: tauri::Window,
    state: State<'_, AppState>,
) -> Result<ModelDownloadInfo, String> {
    start_model_download(tag, window, state).await
}

#[tauri::command]
async fn cancel_model_download(tag: String, state: State<'_, AppState>) -> Result<(), String> {
    // Signal only an actual owned download. Never re-discover mutable
    // catalog entries or remove partial files in the disabled-admission lane.
    let flag = state
        .download_cancellations
        .lock()
        .map_err(|_| "Download state unavailable".to_string())?
        .remove(&tag)
        .ok_or_else(|| {
            "No active owned download. Existing partial files are unchanged.".to_string()
        })?;
    flag.store(true, Ordering::SeqCst);
    Ok(())
}

#[tauri::command]
async fn list_mcp_servers() -> Result<Vec<McpServerDto>, String> {
    tauri::async_runtime::spawn_blocking(|| {
        let cfg = AppConfig::load();
        Ok(cfg
            .mcp_servers
            .into_iter()
            .map(|s| McpServerDto {
                name: s.name,
                command: s.command,
                args: s.args,
                enabled: s.enabled,
            })
            .collect())
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn save_mcp_server(
    name: String,
    command: String,
    args: Vec<String>,
    enabled: bool,
) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || {
        let _edit = CONFIG_EDIT_LOCK
            .lock()
            .map_err(|_| "Settings lock unavailable; no settings were changed.")?;
        let mut cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())?;
        cfg.upsert_mcp_server(McpServerConfig {
            name,
            command,
            args,
            enabled,
        });

        // No ordinary settings mutation updates or clears the legacy credential.
        cfg.save()
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn delete_mcp_server(name: String) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || {
        let _edit = CONFIG_EDIT_LOCK
            .lock()
            .map_err(|_| "Settings lock unavailable; no settings were changed.")?;
        let mut cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())?;
        cfg.mcp_servers.retain(|s| s.name != name);
        // No ordinary settings mutation updates or clears the legacy credential.
        cfg.save()
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn test_mcp_server(name: String) -> Result<Vec<McpTool>, String> {
    let _ = name;
    Err("MCP process testing is unavailable until safe executable admission and cancellation are qualified.".to_string())
}

#[tauri::command]
async fn check_app_update() -> Result<UpdateInfoDto, String> {
    tauri::async_runtime::spawn_blocking(|| {
        let updater = SelfUpdater::default();
        let info = updater.check_for_desktop_update()?;
        Ok(UpdateInfoDto {
            current_version: info.current_version,
            latest_version: info.latest_version,
            tag_name: info.tag_name,
            download_url: info.download_url,
            sha256_url: info.sha256_url,
            update_available: info.update_available,
        })
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn check_updates() -> Result<UpdateInfoDto, String> {
    check_app_update().await
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateProgressEvent {
    pub tag: String,
    pub percent: f64,
    pub speed_mbps: f64,
    pub eta_seconds: u64,
    pub status: String,
}

#[tauri::command]
async fn install_desktop_update(tag: String, app: tauri::AppHandle) -> Result<(), String> {
    let _ = (tag, app);
    Err(SelfUpdater::APPLY_UNAVAILABLE.to_string())
}

#[tauri::command]
async fn activate_model(tag: String) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || {
        let _edit = CONFIG_EDIT_LOCK
            .lock()
            .map_err(|_| "Settings lock unavailable; no settings were changed.")?;
        let mut cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())?;
        cfg.active_model_tag = Some(tag);
        // No ordinary settings mutation updates or clears the legacy credential.
        cfg.save()
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn delete_model(tag: String) -> Result<(), String> {
    tauri::async_runtime::spawn_blocking(move || {
        let mgr = ModelManager::new(None)?;
        let models = mgr.list_available_models(None)?;
        for m in models {
            if m.tag == tag {
                let file_path = mgr.cache_dir().join(&m.filename);
                if file_path.exists() {
                    std::fs::remove_file(&file_path).map_err(|e| e.to_string())?;
                }
                return Ok(());
            }
        }
        Err(format!("Model with tag {} not found", tag))
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn toggle_lan_bridge(
    enable: bool,
    state: State<'_, AppState>,
) -> Result<BridgeStatusResponse, String> {
    let mut guard = state.bridge_handle.lock().unwrap();

    if enable {
        if guard.is_some() {
            let (addr, _, _) = guard.as_ref().unwrap();
            return Ok(BridgeStatusResponse {
                is_running: true,
                address: Some(format!("http://{}", addr)),
                token: Some("silent-exec-secret".to_string()),
            });
        }

        Err("LAN bridge is unavailable until authentication, explicit binding and owned model endpoint are qualified.".to_string())
    } else {
        if let Some((_, shutdown, handle)) = guard.take() {
            shutdown.store(true, Ordering::SeqCst);
            let _ = handle.join();
        }
        Ok(BridgeStatusResponse {
            is_running: false,
            address: None,
            token: None,
        })
    }
}

#[tauri::command]
async fn list_memories() -> Result<Vec<MemoryItem>, String> {
    tauri::async_runtime::spawn_blocking(|| silent_exec_pc::list_memories())
        .await
        .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn save_memory(
    key: String,
    content: String,
    category: Option<String>,
) -> Result<MemoryItem, String> {
    tauri::async_runtime::spawn_blocking(move || {
        silent_exec_pc::save_memory(&key, &content, category.as_deref())
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn delete_memory(id_or_key: String) -> Result<bool, String> {
    tauri::async_runtime::spawn_blocking(move || silent_exec_pc::delete_memory(&id_or_key))
        .await
        .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn get_goose_status() -> Result<GooseStatus, String> {
    tauri::async_runtime::spawn_blocking(GooseAcpRunner::status)
        .await
        .map_err(|e| format!("Task execution failed: {}", e))
}

#[tauri::command]
async fn install_goose_cli() -> Result<GooseStatus, String> {
    tauri::async_runtime::spawn_blocking(|| {
        GooseAcpRunner::install_from_github()?;
        Ok(GooseAcpRunner::status())
    })
    .await
    .map_err(|e| format!("Task execution failed: {}", e))?
}

#[tauri::command]
async fn list_mcp_tools(server_name: String) -> Result<Vec<String>, String> {
    let _ = server_name;
    Err("MCP process discovery is unavailable until safe executable admission and cancellation are qualified.".to_string())
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SystemHealthDto {
    pub windows_mcp_cmd: String,
    pub safe_mode: bool,
    // No automatic provider network probe; null means not checked.
    pub ollama_reachable: Option<bool>,
    pub mcp_servers: Vec<McpHubServerEntry>,
}

#[tauri::command]
async fn toggle_mcp_server(
    state: State<'_, AppState>,
    name: String,
    enabled: bool,
) -> Result<Vec<McpHubServerEntry>, String> {
    if enabled {
        return Err("MCP process startup is unavailable until safe executable admission and cancellation are qualified.".to_string());
    }
    state.mcp_hub.toggle_server(&name, false).await
}

#[tauri::command]
async fn restart_mcp_server(state: State<'_, AppState>, name: String) -> Result<(), String> {
    let _ = (state, name);
    Err("MCP restart is unavailable until safe executable admission and cancellation are qualified.".to_string())
}

#[tauri::command]
async fn list_available_tools(state: State<'_, AppState>) -> Result<Vec<McpHubTool>, String> {
    // Listing tools must not launch configured subprocesses.
    Ok(state.mcp_hub.list_tools().await)
}

#[tauri::command]
async fn run_agent_task(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    query: String,
) -> Result<ExecutionReport, String> {
    let res = execute_query(query.clone(), None, state.clone()).await;
    if let Err(ref err) = res {
        if err.contains("USER_CONTROL") || err.contains("CONTROL_DENIED") {
            let _ = app.emit("agent://human-takeover", err.clone());
        }
    }
    res
}

fn cancel_agent(
    state: &Mutex<AgentTaskState>,
    history: &agent_history::AgentHistoryStore,
) -> Result<(), String> {
    use agent_history::TaskStatus;
    let mut task = state.lock().map_err(|_| "Agent state unavailable")?;
    let was_cancelled = task.cancelled;
    // record_finish publishes the approval and history under this same lock.
    // A worker that has only parked a token still owns the history and steps.
    let published = task.pending_published;
    task.cancelled = true;
    task.pending = None;
    task.pending_published = false;
    if !was_cancelled {
        if let Some(owner) = task.history_owner.as_ref() {
            let stopping = if task.busy && !published {
                TaskStatus::CancelRequested
            } else {
                TaskStatus::Cancelled
            };
            // Keep the OS owner through the terminal write. During active
            // worker cancellation, retain it until actual worker cleanup.
            let saved = history.update(owner, stopping, &[]);
            if stopping == TaskStatus::Cancelled {
                task.history_owner = None;
            }
            saved.map_err(|_| {
                "Cancellation applied, but private Agent history could not be updated.".to_string()
            })?;
        }
    }
    Ok(())
}

#[tauri::command]
async fn cancel_agent_task(state: State<'_, AppState>) -> Result<(), String> {
    cancel_agent(&state.agent_task, &state.agent_history)
}

#[tauri::command]
async fn list_agent_history(
    state: State<'_, AppState>,
) -> Result<Vec<agent_history::TaskRecord>, String> {
    let task_state = state.agent_task.clone();
    let history = state.agent_history.clone();
    tauri::async_runtime::spawn_blocking(move || {
        // The lock prevents startup/reconciliation from racing task admission.
        let task = task_state.lock().map_err(|_| "Agent state unavailable")?;
        history.list(task.history_owner.as_ref())
    })
    .await
    .map_err(|_| "Could not load private Agent history.")?
}

#[tauri::command]
async fn approve_tool_call(
    state: State<'_, AppState>,
    approved: bool,
    approval_token: usize,
) -> Result<ExecutionReport, String> {
    confirm_step(approval_token, approved, state).await
}

#[tauri::command]
async fn check_system_health(state: State<'_, AppState>) -> Result<SystemHealthDto, String> {
    let cfg = AppConfig::load();
    let (win_cmd, _) = McpHub::detect_windows_mcp_command();
    let entries = state.mcp_hub.list_entries().await;
    Ok(SystemHealthDto {
        windows_mcp_cmd: win_cmd,
        safe_mode: cfg.safe_mode,
        ollama_reachable: None,
        mcp_servers: entries,
    })
}

// ---------------------------------------------------------
// Main Entrypoint
// ---------------------------------------------------------

fn main() {
    let cfg = AppConfig::load();
    let initial_chat_model = initial_chat_model_hint(&AppConfig::default_config_path());
    let mcp_hub = Arc::new(McpHub::new_default(cfg.safe_mode));
    let app_state = AppState {
        bridge_handle: Mutex::new(None),
        agent_task: Arc::new(Mutex::new(AgentTaskState::default())),
        agent_history: Arc::new(agent_history::AgentHistoryStore::default()),
        download_cancellations: Mutex::new(HashMap::new()),
        mcp_hub: mcp_hub.clone(),
    };

    tauri::Builder::default()
        .manage(app_state)
        .manage(local_chat::ChatStore::with_initial_model(initial_chat_model))
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .setup(|app| {
            // Setup Tray Icon & Context Menu
            let show_i = MenuItem::with_id(app, "show", "Show SilentExec", true, None::<&str>)?;
            let hide_i = MenuItem::with_id(app, "hide", "Hide to Tray", true, None::<&str>)?;
            let quit_i = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show_i, &hide_i, &quit_i])?;

            let _tray = TrayIconBuilder::new()
                .icon(app.default_window_icon().unwrap().clone())
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id.as_ref() {
                    "show" => {
                        if let Some(window) = app.get_webview_window("main") {
                            let _ = window.show();
                            let _ = window.unminimize();
                            let _ = window.set_focus();
                        }
                    }
                    "hide" => {
                        if let Some(window) = app.get_webview_window("main") {
                            let _ = window.hide();
                        }
                    }
                    "quit" => {
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        let app = tray.app_handle();
                        if let Some(window) = app.get_webview_window("main") {
                            if window.is_visible().unwrap_or(false) {
                                let _ = window.hide();
                            } else {
                                let _ = window.show();
                                let _ = window.unminimize();
                                let _ = window.set_focus();
                            }
                        }
                    }
                })
                .build(app)?;

            // Register global shortcut: Alt+Space
            let shortcut = "Alt+Space".parse::<Shortcut>().unwrap();
            let app_handle = app.handle().clone();
            let _ = app
                .global_shortcut()
                .on_shortcut(shortcut, move |_app, _sc, _ev| {
                    if let Some(window) = app_handle.get_webview_window("main") {
                        if window.is_visible().unwrap_or(false) {
                            let _ = window.hide();
                        } else {
                            let _ = window.show();
                            let _ = window.unminimize();
                            let _ = window.set_focus();
                        }
                    }
                });

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            local_chat::live::local_chat_stream_reserve,
            local_chat::live::local_chat_stream_start,
            local_chat::live::local_chat_stream_cancel,
            local_chat::live::local_chat_stream_receipt,
            local_chat::live::local_chat_stream_reconcile,
            local_chat::local_chat_list,
            local_chat::local_chat_new,
            local_chat::local_chat_archive,
            local_chat::local_chat_send,
            local_chat::local_chat_temporary_new,
            local_chat::local_chat_attachment_add,
            local_chat::local_chat_attachment_remove,
            local_chat::local_chat_temporary_close,
            get_app_config,
            save_app_config,
            execute_query,
            confirm_step,
            list_models,
            start_model_download,
            pause_model_download,
            resume_model_download,
            cancel_model_download,
            activate_model,
            delete_model,
            setup_runtime,
            run_setup,
            check_runtime_status,
            toggle_lan_bridge,
            check_updates,
            check_app_update,
            install_desktop_update,
            local_chat::live::local_chat_model_selected,
            local_chat::live::local_chat_model_discover,
            local_chat::live::local_chat_model_select,
            local_chat::live::local_chat_model_test,
            list_mcp_servers,
            save_mcp_server,
            delete_mcp_server,
            test_mcp_server,
            run_agent_plan,
            list_memories,
            save_memory,
            delete_memory,
            get_goose_status,
            install_goose_cli,
            list_mcp_tools,
            toggle_mcp_server,
            restart_mcp_server,
            list_available_tools,
            run_agent_task,
            cancel_agent_task,
            list_agent_history,
            approve_tool_call,
            check_system_health
        ])
        .build(tauri::generate_context!())
        .expect("error while building SilentExec Desktop application")
        .run(move |_app_handle, event| {
            if let tauri::RunEvent::Exit = event {
                let hub = mcp_hub.clone();
                tauri::async_runtime::block_on(async move {
                    hub.shutdown_all().await;
                });
            }
        });
}

#[cfg(test)]
mod agent_task_tests {
    use super::*;

    #[test]
    fn auxiliary_model_fence_serializes_agent_admission_and_retains_uncertain_cleanup() {
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let agent = AgentLease::begin(state.clone()).unwrap();
        assert!(AuxiliaryAgentFence::begin(state.clone()).is_err());
        drop(agent);
        let auxiliary = AuxiliaryAgentFence::begin(state.clone()).unwrap();
        assert!(AgentLease::begin(state.clone()).is_err());
        assert!(AuxiliaryAgentFence::require_clear(&state).is_err());
        assert!(AuxiliaryAgentFence::begin(state.clone()).is_err());
        // No verified idle acknowledgement: even after worker release, Agent
        // and ordinary Chat remain blocked. Explicit probe can reconcile.
        drop(auxiliary);
        assert!(AgentLease::begin(state.clone()).is_err());
        assert!(AuxiliaryAgentFence::require_clear(&state).is_err());
        let reconcile = AuxiliaryAgentFence::begin(state.clone()).unwrap();
        reconcile.finish_verified_idle().unwrap();
        assert!(AgentLease::begin(state.clone()).is_err());
        drop(reconcile);
        assert!(AuxiliaryAgentFence::require_clear(&state).is_ok());
        assert!(AgentLease::begin(state).is_ok());
    }

    #[test]
    fn unqualified_agent_dispatch_is_held_before_rules_or_provider() {
        assert!(agent_dispatch_admission().unwrap_err().contains("No provider request or action was dispatched"));
    }

    #[test]
    fn chat_hint_requires_existing_config_and_explicit_model_field() {
        let fixture = HistoryFixture::new();
        let path = fixture.0.join("config.json");
        assert_eq!(initial_chat_model_hint(&path), None);
        for raw in [r#"{}"#, r#"{"ollama_model":null}"#, r#"{"ollama_model":"one","ollama_model":"two"}"#, r#"{"ollama_model":"valid","mode":7}"#, "{"] {
            std::fs::write(&path, raw).unwrap();
            assert_eq!(initial_chat_model_hint(&path), None);
            assert_eq!(std::fs::read_to_string(&path).unwrap(), raw);
        }
        let raw = r#"{"ollama_model":"explicit:tag","ollama_url":"https://example.invalid"}"#;
        std::fs::write(&path, raw).unwrap();
        assert_eq!(initial_chat_model_hint(&path).as_deref(), Some("explicit:tag"));
        assert_eq!(std::fs::read_to_string(&path).unwrap(), raw);
    }

    #[test]
    fn cancelled_lease_blocks_overlap_until_worker_returns() {
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let first = AgentLease::begin(state.clone()).unwrap();
        assert!(AgentLease::begin(state.clone()).is_err());
        state.lock().unwrap().cancelled = true;
        assert!(first.check().is_err());
        assert!(AgentLease::begin(state.clone()).is_err());
        drop(first);
        let second = AgentLease::begin(state.clone()).unwrap();
        assert!(second.check().is_ok());
    }

    // Owned, isolated history; no actual model, command, user data or network.
    struct HistoryFixture(std::path::PathBuf);
    impl HistoryFixture {
        fn new() -> Self {
            static NONCE: std::sync::atomic::AtomicU64 =
                std::sync::atomic::AtomicU64::new(0);
            for _ in 0..128 {
                let nonce = NONCE.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                let dir = std::env::temp_dir().join(format!(
                    "silentexec-agent-lease-{}-{}",
                    std::process::id(),
                    nonce
                ));
                match std::fs::create_dir(&dir) {
                    Ok(()) => return Self(dir),
                    Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                    Err(error) => panic!("Could not create test history: {error}"),
                }
            }
            panic!("Could not allocate unique test history");
        }
        fn store(&self) -> agent_history::AgentHistoryStore {
            agent_history::AgentHistoryStore::new(self.0.join("history.json"))
        }
    }
    impl Drop for HistoryFixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn agent_config_read_fails_closed_without_rewriting_saved_settings() {
        let fixture = HistoryFixture::new();
        let path = fixture.0.join("config.json");
        let missing = load_agent_config(&path).unwrap();
        assert_eq!(missing.mode, AppConfig::default().mode);
        let cfg = AppConfig {
            mode: "dry_run".into(),
            ..AppConfig::default()
        };
        cfg.save_to(&path).unwrap();
        assert_eq!(load_agent_config(&path).unwrap().mode, "dry_run");
        let malformed = br#"{"mode":"interactive","broken":"#;
        std::fs::write(&path, malformed).unwrap();
        assert!(load_agent_config(&path).is_err());
        assert_eq!(std::fs::read(&path).unwrap(), malformed);
        std::fs::remove_file(&path).unwrap();
        std::fs::create_dir(&path).unwrap();
        assert!(load_agent_config(&path).is_err());
    }

    #[test]
    fn cancelled_confirmed_batch_keeps_inert_child_dispatch_in_history() {
        use agent_history::{StepLabel, StepStatus, TaskStatus};
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state.clone()).unwrap();
        lease.record_start(&history, "Fixture batch").unwrap();
        let mut steps = Vec::new();
        append_batch_steps(
            &mut steps,
            1,
            vec![BatchStep {
                action: "create_note".into(),
                stage: "dispatched",
            }],
        );
        cancel_agent(&state, &history).unwrap();
        let report = ExecutionReport {
            success: false,
            query: "PRIVATE_BATCH_QUERY".into(),
            steps,
            message: "PRIVATE_BATCH_OUTPUT".into(),
            requires_confirm: false,
            pending_step_index: None,
        };
        assert!(lease.record_finish(&history, Ok(report), false).is_err());
        drop(lease);
        let saved = history.list(None).unwrap();
        assert_eq!(saved[0].status, TaskStatus::Cancelled);
        assert_eq!(saved[0].steps.len(), 1);
        assert_eq!(saved[0].steps[0].label, StepLabel::CreateNote);
        assert_eq!(saved[0].steps[0].status, StepStatus::Dispatched);
        assert!(!std::fs::read_to_string(fixture.0.join("history.json"))
            .unwrap()
            .contains("PRIVATE_BATCH"));
    }

    #[test]
    fn approval_report_states_remaining_goal_does_not_resume() {
        let pending = approval_boundary("Confirm create_note");
        assert!(pending.contains("Only this approved command will be attempted"));
        assert!(pending.contains("will not resume automatically"));
        let message = approved_command_summary("dispatched", "Fixture dispatch");
        assert!(message.contains("Approved command dispatched"));
        assert!(message.contains("Any remaining goal did not run"));
        assert!(message.contains("not independently verified"));
        let failed = approved_command_summary("failed", "Fixture denied");
        assert!(!failed.contains("Approved command dispatched"));
        assert!(failed.contains("Any remaining goal did not run"));
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let other = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state.clone()).unwrap();
        lease.record_start(&history, "Open fixture then remaining").unwrap();
        let command = FastRuleRouter::route("open Downloads").expect("existing fast route");
        let token = lease.park(2, command, ExecutionMode::Interactive).unwrap();
        lease.record_finish(&history, Ok(approval_report(token)), false).unwrap();
        drop(lease);
        assert_eq!(other.list(None).unwrap()[0].status, agent_history::TaskStatus::AwaitingApproval);
        assert!(other.begin("unrelated").is_err());
        let (claimed, _, _, _) = AgentLease::claim(state, token).unwrap();
        claimed.record_resume(&history).unwrap();
        let mut report = approval_report(0);
        report.requires_confirm = false;
        report.message = message;
        report.pending_step_index = None;
        let report = claimed.record_finish(&history, Ok(report), false).unwrap();
        assert!(!report.success);
        assert!(!report.requires_confirm);
        assert!(report.message.contains("Any remaining goal did not run"));
        drop(claimed);
        let saved = other.list(None).unwrap();
        assert_eq!(saved[0].status, agent_history::TaskStatus::Unverified);
        assert_eq!(saved[0].steps.len(), 2);
        assert!(saved[0].steps.iter().all(|step| step.status == agent_history::StepStatus::Dispatched));
    }

    fn approval_report(token: usize) -> ExecutionReport {
        ExecutionReport {
            success: false,
            query: "PRIVATE_QUERY_FIXTURE".into(),
            message: "PRIVATE_OUTPUT_FIXTURE".into(),
            requires_confirm: true,
            pending_step_index: Some(token),
            steps: vec![StepInfo {
                thought: Some("PRIVATE_THOUGHT_FIXTURE".into()),
                step_index: 1,
                total_steps: 2,
                stage: "dispatched".into(),
                description: "PRIVATE_DESCRIPTION_FIXTURE".into(),
                action: Some("open_folder".into()),
                details: Some("PRIVATE_DETAILS_FIXTURE".into()),
            }],
        }
    }

    #[test]
    fn cancelled_pending_approval_cannot_authorize_a_new_task() {
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let first = AgentLease::begin(state.clone()).unwrap();
        first.record_start(&history, "Open fixture").unwrap();
        let cmd = FastRuleRouter::route("open Downloads").expect("existing fast route");
        let old_token = first
            .park(1, cmd.clone(), ExecutionMode::Interactive)
            .unwrap();
        cancel_agent(&state, &history).unwrap();
        assert!(first
            .park(1, cmd.clone(), ExecutionMode::Interactive)
            .is_err());
        assert!(first.record_finish(&history, Ok(approval_report(old_token)), false).is_err());
        drop(first);
        let second = AgentLease::begin(state.clone()).unwrap();
        second.record_start(&history, "Open second fixture").unwrap();
        let new_token = second.park(1, cmd, ExecutionMode::Interactive).unwrap();
        second.record_finish(&history, Ok(approval_report(new_token)), false).unwrap();
        drop(second);
        assert_ne!(old_token, new_token);
        assert!(AgentLease::claim(state.clone(), old_token).is_err());
        assert!(AgentLease::claim(state.clone(), new_token).is_ok());
    }

    #[test]
    fn pending_approval_is_bound_to_exact_token() {
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state.clone()).unwrap();
        lease.record_start(&history, "Open fixture").unwrap();
        let cmd = FastRuleRouter::route("open Downloads").expect("existing fast route");
        let token = lease.park(1, cmd, ExecutionMode::Interactive).unwrap();
        lease.record_finish(&history, Ok(approval_report(token)), false).unwrap();
        drop(lease);
        assert!(AgentLease::claim(state.clone(), token + 1).is_err());
        assert!(AgentLease::begin(state.clone()).is_err());
        let (claimed, step, _, _) = AgentLease::claim(state.clone(), token).unwrap();
        assert_eq!(step, 1);
        assert!(AgentLease::claim(state.clone(), token).is_err());
        drop(claimed);
        assert!(AgentLease::claim(state.clone(), token).is_err());
    }

    #[test]
    fn cancel_before_approval_publication_preserves_worker_step_record() {
        use agent_history::{StepLabel, StepStatus, StepSummary, TaskStatus};
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state.clone()).unwrap();
        lease.record_start(&history, "Open fixture").unwrap();
        let id = state.lock().unwrap().history_owner.as_ref().unwrap().id();
        let cmd = FastRuleRouter::route("open Downloads").expect("existing fast route");
        let token = lease.park(1, cmd, ExecutionMode::Interactive).unwrap();
        // Deterministically interleave cancel between park and record_finish.
        cancel_agent(&state, &history).unwrap();
        let requested = {
            let task = state.lock().unwrap();
            assert_eq!(task.history_owner.as_ref().map(|owner| owner.id()), Some(id));
            history.list(task.history_owner.as_ref()).unwrap()
        };
        assert_eq!(requested[0].status, TaskStatus::CancelRequested);
        assert!(AgentLease::begin(state.clone()).is_err());
        assert!(lease.record_finish(&history, Ok(approval_report(token)), false).is_err());
        drop(lease);
        assert!(AgentLease::claim(state, token).is_err());
        let terminal = history.list(None).unwrap();
        assert_eq!(terminal[0].status, TaskStatus::Cancelled);
        assert_eq!(terminal[0].steps, vec![StepSummary {
            label: StepLabel::OpenFolder,
            status: StepStatus::Dispatched,
        }]);
        let bytes = std::fs::read_to_string(fixture.0.join("history.json")).unwrap();
        assert!(!bytes.contains("PRIVATE_"));
    }

    #[test]
    fn cancel_after_approval_publication_before_drop_is_terminal() {
        use agent_history::TaskStatus;
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state.clone()).unwrap();
        lease.record_start(&history, "Open fixture").unwrap();
        let cmd = FastRuleRouter::route("open Downloads").expect("existing fast route");
        let token = lease.park(1, cmd, ExecutionMode::Interactive).unwrap();
        lease.record_finish(&history, Ok(approval_report(token)), false).unwrap();
        // Still busy: cancellation must terminate the published approval now.
        cancel_agent(&state, &history).unwrap();
        assert!(state.lock().unwrap().history_owner.is_none());
        assert!(AgentLease::claim(state.clone(), token).is_err());
        drop(lease);
        let terminal = history.list(None).unwrap();
        assert_eq!(terminal[0].status, TaskStatus::Cancelled);
        assert_eq!(terminal[0].steps.len(), 1);
        assert!(AgentLease::begin(state).is_ok());
    }

    #[test]
    fn unpublished_approval_on_worker_drop_cannot_be_claimed() {
        use agent_history::TaskStatus;
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state.clone()).unwrap();
        lease.record_start(&history, "Open fixture").unwrap();
        let cmd = FastRuleRouter::route("open Downloads").expect("existing fast route");
        let token = lease.park(1, cmd, ExecutionMode::Interactive).unwrap();
        drop(lease);
        assert!(AgentLease::claim(state, token).is_err());
        assert_eq!(history.list(None).unwrap()[0].status, TaskStatus::Interrupted);
    }

    #[test]
    fn stopped_partial_preview_retains_preview_step_but_marks_task_failed() {
        use agent_history::{StepLabel, StepStatus, StepSummary, TaskStatus};
        let fixture = HistoryFixture::new();
        let history = fixture.store();
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        let lease = AgentLease::begin(state).unwrap();
        lease.record_start(&history, "Open fixture").unwrap();
        let mut report = approval_report(0);
        report.requires_confirm = false;
        report.pending_step_index = None;
        report.steps[0].stage = "preview".into();
        let report = lease.record_finish_with_partial(&history, Ok(report), false, true).unwrap();
        assert!(!report.success);
        drop(lease);
        let terminal = history.list(None).unwrap();
        assert_eq!(terminal[0].status, TaskStatus::Failed);
        assert_eq!(terminal[0].steps, vec![StepSummary {
            label: StepLabel::OpenFolder,
            status: StepStatus::Preview,
        }]);
    }
}
