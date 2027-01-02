// Prevents additional console window on Windows in release, DO NOT REMOVE!!
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod local_chat;
mod local_chat_attachment;
mod history_writer;
#[cfg(windows)]
mod native_webview2_gate;
#[cfg(windows)]
mod native_webview2_host;

use serde::{Deserialize, Serialize};
use silent_exec_pc::{
    AppConfig, GooseStatus, McpHubServerEntry, McpHubTool,
    McpTool, MemoryItem, ModelDownloadInfo, ModelReleaseInfo, SelfUpdater, SetupResult,
};
use std::sync::{Arc, Mutex};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Manager, State};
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

struct AppState {
    agent_task: Arc<Mutex<AgentTaskState>>,
}

#[derive(Default)]
struct AgentTaskState {
    // Chat-only split: no production Agent lease, command or approval can
    // populate these reservations. Keep the verified auxiliary fence shape.
    busy: bool,
    auxiliary_probe_active: bool,
    auxiliary_probe_blocked: bool,
    pending: Option<()>,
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

// ---------------------------------------------------------
// Commands (100% Non-Blocking async fn)
// ---------------------------------------------------------

#[tauri::command]
async fn get_app_config(state: State<'_, AppState>) -> Result<AppConfigDto, String> {
    let _ = state;
    let cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())
        .map_err(|_| "Settings unavailable; no settings were changed.")?;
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
        bridge_running: false,
        bridge_url: None,
        bridge_token: None,
    })
}

// Serialize native settings read-modify-save transactions within this desktop process.
static CONFIG_EDIT_LOCK: Mutex<()> = Mutex::new(());

// The legacy AppConfig loader deduplicates MCP entries and typed reserialization
// can discard unknown fields. Hold ordinary settings edits if any embedded MCP
// entry exists rather than rewriting those entries as a side effect.
fn load_chat_settings_for_edit(path: &std::path::Path) -> Result<AppConfig, String> {
    const HOLD: &str = "Settings edits are held because existing MCP configuration must be preserved. No settings were changed.";
    match path.try_exists() {
        Ok(false) => return Ok(AppConfig::default()),
        Ok(true) => {}
        Err(_) => return Err("Settings unavailable; no settings were changed.".into()),
    }
    let text = std::fs::read_to_string(path)
        .map_err(|_| "Settings unavailable; no settings were changed.")?;
    let cfg: AppConfig = serde_json::from_str(&text)
        .map_err(|_| "Invalid settings; no settings were changed.")?;
    let raw: serde_json::Value = serde_json::from_str(&text)
        .map_err(|_| "Invalid settings; no settings were changed.")?;
    match raw.get("mcp_servers") {
        None => {}
        Some(serde_json::Value::Array(entries)) if entries.is_empty() => {}
        Some(_) => return Err(HOLD.into()),
    }
    if !cfg.mcp_servers.is_empty() {
        return Err(HOLD.into());
    }
    Ok(cfg)
}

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
        let mut cfg = load_chat_settings_for_edit(&AppConfig::default_config_path())?;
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

// The current desktop Agent model loop is not qualified (including its
// local URL and PATH-based transport). The old fast-router default is not
// an explicit rule-only action selection. Hold all task dispatch before
// either route, while leaving stored preferences/history intact.
fn agent_dispatch_admission<T>() -> Result<T, String> {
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

#[tauri::command]
async fn execute_query(
    query: String,
    mode: Option<String>,
    state: State<'_, AppState>,
) -> Result<ExecutionReport, String> {
    let _ = (query, mode, state);
    agent_dispatch_admission()
}

#[tauri::command]
async fn run_agent_plan(
    query: String,
    mode: Option<String>,
    state: State<'_, AppState>,
) -> Result<ExecutionReport, String> {
    let _ = (query, mode, state);
    agent_dispatch_admission()
}

#[tauri::command]
async fn confirm_step(
    step_index: usize,
    proceed: bool,
    state: State<'_, AppState>,
) -> Result<ExecutionReport, String> {
    let _ = (step_index, proceed, state);
    agent_dispatch_admission()
}

#[tauri::command]
async fn list_models() -> Result<Vec<ModelReleaseInfo>, String> {
    Err("Managed runtime and model operations are held pending artifact and owned execution qualification. Existing files are unchanged.".into())
}

#[tauri::command]
async fn check_runtime_status() -> Result<RuntimeStatusDto, String> {
    Err("Managed runtime and model operations are held pending artifact and owned execution qualification. Existing files are unchanged.".into())
}

#[tauri::command]
async fn run_setup(model_tag: Option<String>) -> Result<SetupResult, String> {
    let _ = model_tag;
    Err("Managed runtime and model operations are held pending artifact and owned execution qualification. Existing files are unchanged.".into())
}

#[tauri::command]
async fn setup_runtime(model_tag: Option<String>) -> Result<SetupResult, String> {
    let _ = model_tag;
    Err("Managed runtime and model operations are held pending artifact and owned execution qualification. Existing files are unchanged.".into())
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
    let _ = (tag, state);
    Err("No managed download is admitted. Existing partial files are unchanged.".into())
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
    let _ = (tag, state);
    Err("No managed download is admitted. Existing partial files are unchanged.".into())
}

#[tauri::command]
async fn list_mcp_servers() -> Result<Vec<McpServerDto>, String> {
    mcp_dispatch_admission()
}

#[tauri::command]
async fn save_mcp_server(
    name: String,
    command: String,
    args: Vec<String>,
    enabled: bool,
) -> Result<(), String> {
    let _ = (name, command, args, enabled);
    mcp_dispatch_admission()
}

#[tauri::command]
async fn delete_mcp_server(name: String) -> Result<(), String> {
    let _ = name;
    mcp_dispatch_admission()
}

#[tauri::command]
async fn test_mcp_server(name: String) -> Result<Vec<McpTool>, String> {
    let _ = name;
    mcp_dispatch_admission()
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
    Err("Desktop update installation is held pending artifact and update qualification.".into())
}

#[tauri::command]
async fn activate_model(tag: String) -> Result<(), String> {
    let _ = tag;
    Err("Managed runtime and model operations are held pending artifact and owned execution qualification. Existing files are unchanged.".into())
}

#[tauri::command]
async fn delete_model(tag: String) -> Result<(), String> {
    let _ = tag;
    Err("Managed runtime and model operations are held pending artifact and owned execution qualification. Existing files are unchanged.".into())
}

#[tauri::command]
async fn toggle_lan_bridge(
    enable: bool,
    state: State<'_, AppState>,
) -> Result<BridgeStatusResponse, String> {
    let _ = state;
    if enable {
        Err("LAN bridge startup is held pending authentication and owned endpoint qualification.".into())
    } else {
        Ok(BridgeStatusResponse { is_running: false, address: None, token: None })
    }
}

#[tauri::command]
async fn list_memories() -> Result<Vec<MemoryItem>, String> {
    Err("Agent memory is not enabled in this Chat-only build. Existing files are unchanged.".into())
}

#[tauri::command]
async fn save_memory(
    key: String,
    content: String,
    category: Option<String>,
) -> Result<MemoryItem, String> {
    let _ = (key, content, category);
    Err("Agent memory is not enabled in this Chat-only build. Existing files are unchanged.".into())
}

#[tauri::command]
async fn delete_memory(id_or_key: String) -> Result<bool, String> {
    let _ = id_or_key;
    Err("Agent memory is not enabled in this Chat-only build. Existing files are unchanged.".into())
}

#[tauri::command]
async fn get_goose_status() -> Result<GooseStatus, String> {
    Err("Goose runtime status is held in this Chat-only build.".into())
}

#[tauri::command]
async fn install_goose_cli() -> Result<GooseStatus, String> {
    Err("Goose installation and Agent execution are held in this Chat-only build.".into())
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
    let _ = (state, name, enabled);
    mcp_dispatch_admission()
}

#[tauri::command]
async fn restart_mcp_server(state: State<'_, AppState>, name: String) -> Result<(), String> {
    let _ = (state, name);
    mcp_dispatch_admission()
}

#[tauri::command]
async fn list_available_tools(state: State<'_, AppState>) -> Result<Vec<McpHubTool>, String> {
    let _ = state;
    mcp_dispatch_admission()
}

#[tauri::command]
async fn run_agent_task(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    query: String,
) -> Result<ExecutionReport, String> {
    let _ = (app, state, query);
    agent_dispatch_admission()
}

#[tauri::command]
async fn cancel_agent_task(state: State<'_, AppState>) -> Result<(), String> {
    let _ = state;
    Err("No Agent task is admitted in this Chat-only build.".into())
}

#[tauri::command]
async fn list_agent_history(
    state: State<'_, AppState>,
) -> Result<Vec<serde_json::Value>, String> {
    let _ = state;
    Err("Agent history is not enabled in this Chat-only build. Existing files are unchanged.".into())
}

#[tauri::command]
async fn approve_tool_call(
    state: State<'_, AppState>,
    approved: bool,
    approval_token: usize,
) -> Result<ExecutionReport, String> {
    let _ = (state, approved, approval_token);
    agent_dispatch_admission()
}

#[tauri::command]
async fn check_system_health(state: State<'_, AppState>) -> Result<SystemHealthDto, String> {
    let _ = state;
    let cfg = AppConfig::load_for_edit(&AppConfig::default_config_path())
        .map_err(|_| "Settings unavailable; no settings were changed.")?;
    Ok(held_system_health(cfg.safe_mode))
}

fn mcp_dispatch_admission<T>() -> Result<T, String> {
    Err("MCP configuration and execution are held in this Chat-only build. Existing files are unchanged.".into())
}

fn held_system_health(safe_mode: bool) -> SystemHealthDto {
    SystemHealthDto {
        windows_mcp_cmd: String::new(),
        safe_mode,
        ollama_reachable: None,
        mcp_servers: Vec::new(),
    }
}

// ---------------------------------------------------------
// Main Entrypoint
// ---------------------------------------------------------

fn main() {
    let mut context = tauri::generate_context!();
    #[cfg(windows)]
    let native_setup = match native_webview2_host::prepare(&mut context) {
        Ok(value) => value,
        Err(_) => std::process::exit(23),
    };
    let _history_writer = match history_writer::HistoryWriter::acquire_default(&AppConfig::default_config_dir()) {
        Ok(writer) => writer,
        Err(_) => {
            history_writer::show_startup_refusal();
            std::process::exit(1);
        }
    };
    let initial_chat_model = initial_chat_model_hint(&AppConfig::default_config_path());
    let app_state = AppState {
        agent_task: Arc::new(Mutex::new(AgentTaskState::default())),
    };

    tauri::Builder::default()
        .manage(app_state)
        .manage(local_chat::ChatStore::with_initial_model(initial_chat_model))
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .setup(move |app| {
            #[cfg(windows)]
            let native_setup_complete = native_webview2_host::start(app, native_setup)?;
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

            #[cfg(windows)]
            native_setup_complete.store(true, std::sync::atomic::Ordering::SeqCst);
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
        .build(context)
        .expect("error while building SilentExec Desktop application")
        .run(|_app_handle, _event| {});
}

#[cfg(test)]
mod chat_only_tests {
    use super::*;
    #[test]
    fn auxiliary_model_fence_serializes_agent_admission_and_retains_uncertain_cleanup() {
        let state = Arc::new(Mutex::new(AgentTaskState::default()));
        state.lock().unwrap().busy = true;
        assert!(AuxiliaryAgentFence::begin(state.clone()).is_err());
        state.lock().unwrap().busy = false;
        let auxiliary = AuxiliaryAgentFence::begin(state.clone()).unwrap();
        assert!(AuxiliaryAgentFence::require_clear(&state).is_err());
        assert!(AuxiliaryAgentFence::begin(state.clone()).is_err());
        drop(auxiliary);
        assert!(AuxiliaryAgentFence::require_clear(&state).is_err());
        let reconcile = AuxiliaryAgentFence::begin(state.clone()).unwrap();
        reconcile.finish_verified_idle().unwrap();
        assert!(AuxiliaryAgentFence::require_clear(&state).is_err());
        drop(reconcile);
        assert!(AuxiliaryAgentFence::require_clear(&state).is_ok());
    }
    #[test]
    fn unqualified_agent_dispatch_is_held_before_rules_or_provider() {
        assert!(agent_dispatch_admission::<()>().unwrap_err().contains("No provider request or action was dispatched"));
    }
    #[test]
    fn mcp_status_and_all_admissions_are_fixed_without_legacy_metadata() {
        assert!(mcp_dispatch_admission::<()>().unwrap_err().contains("Existing files are unchanged"));
        for safe_mode in [true, false] {
            let status = serde_json::to_value(held_system_health(safe_mode)).unwrap();
            assert_eq!(status, serde_json::json!({
                "windows_mcp_cmd": "", "safe_mode": safe_mode,
                "ollama_reachable": null, "mcp_servers": []
            }));
        }
    }
    #[test]
    fn chat_hint_requires_existing_config_and_explicit_model_field() {
        static NONCE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let dir=(0..128).find_map(|_| {
            let n=NONCE.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
            let dir=std::env::temp_dir().join(format!("silentexec-chat-hint-{}-{n}",std::process::id()));
            match std::fs::create_dir(&dir) {
                Ok(())=>Some(dir),
                Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>None,
                Err(_)=>panic!("Could not create exact fixture"),
            }
        }).expect("Could not allocate exact fixture");
        let path=dir.join("config.json");
        assert_eq!(initial_chat_model_hint(&path),None);
        assert!(load_chat_settings_for_edit(&path).is_ok());
        for raw in [r#"{}"#,r#"{"ollama_model":null}"#,r#"{"ollama_model":"one","ollama_model":"two"}"#,r#"{"ollama_model":"valid","mode":7}"#,"{"] {
            std::fs::write(&path,raw).unwrap();
            assert_eq!(initial_chat_model_hint(&path),None);
            assert_eq!(std::fs::read_to_string(&path).unwrap(),raw);
        }
        for raw in [
            r#"{"mcp_servers":[{"name":"fixture","command":"private","args":["private-arg"],"enabled":true}]}"#,
            r#"{"mcp_servers":[{"name":"fixture","command":"private","args":[],"enabled":true},{"name":"fixture","command":"private","args":[],"enabled":false}]}"#,
            r#"{"mcp_servers":[{"name":"fixture","command":"private","args":[],"enabled":true,"unknown":"preserve"}]}"#,
            r#"{"mcp_servers":null}"#,
            r#"{"mcp_servers":[],"mcp_servers":[]}"#,
        ] {
            std::fs::write(&path,raw).unwrap();
            assert!(load_chat_settings_for_edit(&path).is_err());
            assert_eq!(std::fs::read_to_string(&path).unwrap(),raw);
        }
        for raw in [r#"{}"#, r#"{"mcp_servers":[]}"#] {
            std::fs::write(&path,raw).unwrap();
            assert!(load_chat_settings_for_edit(&path).is_ok());
            assert_eq!(std::fs::read_to_string(&path).unwrap(),raw);
        }
        let raw=r#"{"ollama_model":"explicit:tag","ollama_url":"https://example.invalid"}"#;
        std::fs::write(&path,raw).unwrap();
        assert_eq!(initial_chat_model_hint(&path).as_deref(),Some("explicit:tag"));
        assert_eq!(std::fs::read_to_string(&path).unwrap(),raw);
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(dir).unwrap();
    }
}
