//! Real Agent Engine for SilentExec PC & Desktop:
//! 1. Goose compatibility metadata; installation/execution is unavailable pending qualification
//! 2. Standard OpenAI/Gemini/Ollama/llama-server Tool-Calling Loop (`tools` / `tool_calls`)
//!    with controlled execution delegated to PcAgentLoop; legacy execution is unavailable.

use crate::config::McpServerConfig;
use crate::executor::PcExecutor;
use crate::inference::extract_action_json;
use crate::mcp_bridge::McpTool;
use crate::process_helper::hidden_command;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use silent_exec_core::ActionCommand;
use std::io::Write;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GooseStatus {
    pub installed: bool,
    pub binary_path: Option<String>,
    pub version: Option<String>,
}

pub struct GooseAcpRunner;

impl GooseAcpRunner {
    pub fn bin_dir() -> PathBuf {
        if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
            if !local_app.trim().is_empty() {
                return PathBuf::from(local_app).join("silent-exec").join("bin");
            }
        }
        if let Ok(home) = std::env::var("HOME") {
            if !home.trim().is_empty() {
                return PathBuf::from(home)
                    .join(".local")
                    .join("share")
                    .join("silent-exec")
                    .join("bin");
            }
        }
        std::env::temp_dir().join("silent-exec-bin")
    }

    pub fn find_goose_binary() -> Option<PathBuf> {
        let dir = Self::bin_dir();
        let candidates = if cfg!(target_os = "windows") {
            vec!["goose.exe", "goose-acp.exe"]
        } else {
            vec!["goose", "goose-acp"]
        };

        for name in &candidates {
            let p = dir.join(name);
            if p.is_file() {
                return Some(p);
            }
        }

        // Do not execute PATH discovery or an unverified binary.
        None
    }

    pub fn status() -> GooseStatus {
        match Self::find_goose_binary() {
            Some(path) => GooseStatus {
                installed: true,
                binary_path: Some(path.to_string_lossy().to_string()),
                version: None,
            },
            None => GooseStatus {
                installed: false,
                binary_path: None,
                version: None,
            },
        }
    }

    pub fn install_from_github() -> Result<PathBuf, String> {
        Err("Goose installation is unavailable until pinned artifact verification and safe extraction are qualified.".to_string())
    }

    pub fn run_task(
        _bin_path: &Path,
        _prompt: &str,
        _provider: Option<&str>,
        _model: Option<&str>,
    ) -> Result<String, String> {
        Err("Goose execution is unavailable until task-scoped approvals and cancellation are qualified.".to_string())
    }
}

#[derive(Debug, Clone)]
pub enum AgentTurnDecision {
    Action(ActionCommand),
    McpCall {
        server_name: String,
        tool_name: String,
        arguments: Value,
        thought: Option<String>,
    },
    FinalReply(String),
}

#[derive(Debug, Clone)]
pub struct ToolLoopStep {
    pub step_index: usize,
    pub thought: Option<String>,
    pub action_label: String,
    pub details: String,
    pub stage: String,
}

pub struct ToolCallingAgent;

impl ToolCallingAgent {
    pub fn build_tools_schema(mcp_tools: &[(&str, &McpTool)]) -> Value {
        let mut tools = vec![json!({
            "type": "function",
            "function": {
                "name": "execute_pc_action",
                "description": "Execute a single Windows PC action or return final answer with action='done' or 'reply'.",
                "parameters": {
                    "type": "object",
                    "properties": {
                        "thought": {
                            "type": "string",
                            "description": "Brief 1-sentence reasoning about the current goal and next step."
                        },
                        "action": {
                            "type": "string",
                            "enum": [
                                "open_folder", "open_file", "launch_app", "search_files",
                                "set_volume", "set_brightness", "create_note", "copy_to_clipboard",
                                "delete_file", "move_file", "system_power", "open_url",
                                "ui_click", "ui_type", "ui_scroll", "read_file",
                                "write_file", "memory_save", "reply", "done"
                            ]
                        },
                        "target": { "type": "string" },
                        "folder": { "type": "string" },
                        "args": { "type": "object" },
                        "platform": { "type": "string", "enum": ["pc", "any"] },
                        "confidence": { "type": "number" }
                    },
                    "required": ["thought", "action", "platform", "confidence"]
                }
            }
        })];

        for (server_name, tool) in mcp_tools {
            let fn_name = format!(
                "mcp__{}__{}",
                sanitize_ident(server_name),
                sanitize_ident(&tool.name)
            );
            let params = tool
                .input_schema
                .clone()
                .unwrap_or_else(|| json!({ "type": "object", "properties": {} }));
            tools.push(json!({
                "type": "function",
                "function": {
                    "name": fn_name,
                    "description": tool.description.clone().unwrap_or_else(|| format!("MCP tool {} on {}", tool.name, server_name)),
                    "parameters": params
                }
            }));
        }

        Value::Array(tools)
    }

    pub fn build_chat_request(model: &str, messages: &[Value], tools: &Value) -> Value {
        json!({
            "model": model,
            "messages": messages,
            "tools": tools,
            "tool_choice": "auto",
            "temperature": 0.0
        })
    }

    pub fn parse_response(
        response_json: &str,
        mcp_lookup: &[(&str, &McpTool)],
    ) -> Result<AgentTurnDecision, String> {
        let root: Value =
            serde_json::from_str(response_json).map_err(|e| format!("Invalid API JSON: {}", e))?;

        let msg = root
            .get("choices")
            .and_then(|c| c.as_array())
            .and_then(|arr| arr.first())
            .and_then(|c| c.get("message"))
            .ok_or_else(|| "Missing choices[0].message in API response".to_string())?;

        if let Some(tool_calls) = msg.get("tool_calls").and_then(|t| t.as_array()) {
            if let Some(first_call) = tool_calls.first() {
                let fn_obj = first_call
                    .get("function")
                    .ok_or_else(|| "Missing function in tool_call".to_string())?;
                let name = fn_obj
                    .get("name")
                    .and_then(|n| n.as_str())
                    .unwrap_or("execute_pc_action");
                let args_val = match fn_obj.get("arguments") {
                    Some(Value::String(s)) => s.clone(),
                    Some(obj @ Value::Object(_)) => obj.to_string(),
                    _ => "{}".to_string(),
                };

                if name == "execute_pc_action" {
                    let cmd = ActionCommand::from_llm_json(&args_val)?;
                    return Ok(AgentTurnDecision::Action(cmd));
                }

                if name == "builtin_web_fetch" {
                    return Err("Agent web fetch is unavailable pending URL and network scope qualification.".to_string());
                }

                if name.starts_with("mcp__") {
                    for (srv, tool) in mcp_lookup {
                        let expected = format!(
                            "mcp__{}__{}",
                            sanitize_ident(srv),
                            sanitize_ident(&tool.name)
                        );
                        if expected == name {
                            let parsed_args: Value =
                                serde_json::from_str(&args_val).unwrap_or_else(|_| json!({}));
                            let thought = msg
                                .get("content")
                                .and_then(|c| c.as_str())
                                .map(|s| s.to_string());
                            return Ok(AgentTurnDecision::McpCall {
                                server_name: (*srv).to_string(),
                                tool_name: tool.name.clone(),
                                arguments: parsed_args,
                                thought,
                            });
                        }
                    }
                }
            }
            if !tool_calls.is_empty() {
                return Err("Model requested an unavailable or unknown tool.".to_string());
            }
        }

        let content = msg
            .get("content")
            .and_then(|c| c.as_str())
            .unwrap_or("")
            .trim();
        if content.is_empty() {
            return Err("Empty model response".to_string());
        }

        if let Ok(json_str) = extract_action_json(content) {
            if let Ok(cmd) = ActionCommand::from_llm_json(&json_str) {
                return Ok(AgentTurnDecision::Action(cmd));
            }
        }

        Ok(AgentTurnDecision::FinalReply(content.to_string()))
    }

    pub fn run_chat_completion(
        endpoint_base: &str,
        api_key: &str,
        model: &str,
        messages: &[Value],
        tools: &Value,
    ) -> Result<String, String> {
        if !api_key.trim().is_empty() {
            return Err("Credential-bearing agent requests are unavailable pending secure transport qualification.".to_string());
        }
        let base = endpoint_base.trim().trim_end_matches('/');
        let url = if base.ends_with("/chat/completions") {
            base.to_string()
        } else if base.ends_with("/v1") {
            format!("{}/chat/completions", base)
        } else {
            format!("{}/v1/chat/completions", base)
        };

        let payload = Self::build_chat_request(model, messages, tools);
        let payload_str =
            serde_json::to_string(&payload).map_err(|e| format!("Serialize error: {}", e))?;

        // No bearer credentials or prompt text in the child command line.
        let mut child = hidden_command("curl")
            .args([
                "-q",
                "--noproxy",
                "*",
                "-sSf",
                "--max-time",
                "120",
                "-X",
                "POST",
                "-H",
                "Content-Type: application/json",
                "--data-binary",
                "@-",
            ])
            .arg(&url)
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|_| "Could not start the model request.")?;
        let written = child
            .stdin
            .take()
            .ok_or("Could not open model request.")?
            .write_all(payload_str.as_bytes());
        if written.is_err() {
            let _ = child.kill();
            let _ = child.wait();
            return Err("Could not write the model request.".into());
        }
        let output = child
            .wait_with_output()
            .map_err(|_| "Could not read model response.")?;
        if !output.status.success() {
            return Err("Model request failed. Check the model and endpoint.".into());
        }

        Ok(String::from_utf8_lossy(&output.stdout).into_owned())
    }

    pub fn execute_mcp_tool(
        _server: &McpServerConfig,
        _tool_name: &str,
        _arguments: Value,
        _dry_run: bool,
    ) -> Result<String, String> {
        Err("Legacy MCP execution is unavailable pending task-scoped approval and cancellation qualification.".to_string())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn run_tool_loop(
        _goal: &str,
        _endpoint_base: &str,
        _api_key: &str,
        _model: &str,
        _mcp_servers: &[McpServerConfig],
        _executor: &PcExecutor,
        _dry_run: bool,
        _max_steps: usize,
    ) -> Result<(Vec<ToolLoopStep>, String, Option<ActionCommand>), String> {
        Err("Legacy agent loop is unavailable; use the controlled task execution path.".to_string())
    }
}

fn sanitize_ident(s: &str) -> String {
    s.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect()
}

/// Agent-S3 Code/Shell-First Policy:
/// Routes file, system, clipboard, web-fetch, and data tasks to direct MCP / CLI / PowerShell / Python tools
/// BEFORE falling back to GUI clicks.
#[must_use]
pub fn classify_code_first_route(goal: &str) -> Option<&'static str> {
    let lower = goal.to_lowercase();
    if lower.contains("read_file")
        || lower.contains("write_file")
        || lower.contains("csv")
        || lower.contains("json")
        || lower.contains("ملف")
        || lower.contains("مجلد")
        || lower.contains("file")
        || lower.contains("folder")
    {
        return Some("mcp_filesystem_or_cli");
    }
    if lower.contains("http://")
        || lower.contains("https://")
        || lower.contains("fetch")
        || lower.contains("web")
        || lower.contains("ابحث في الويب")
    {
        return Some("builtin_web_fetch");
    }
    if lower.contains("clipboard") || lower.contains("الحافظة") || lower.contains("انسخ")
    {
        return Some("native_clipboard");
    }
    if lower.contains("powershell") || lower.contains("python") || lower.contains("script") {
        return Some("direct_shell_or_python");
    }
    None
}

/// DPI-aware coordinate normalization (`1000x1000` relative coordinates -> physical display DPI).
pub struct DpiScaler;

impl DpiScaler {
    #[must_use]
    pub fn normalize_1000_to_physical(
        rel_x: f64,
        rel_y: f64,
        screen_w: u32,
        screen_h: u32,
        dpi_scale: f64,
    ) -> (i32, i32) {
        let rx = rel_x.clamp(0.0, 1000.0) / 1000.0;
        let ry = rel_y.clamp(0.0, 1000.0) / 1000.0;
        let scale = if dpi_scale > 0.0 { dpi_scale } else { 1.0 };
        let px = (rx * f64::from(screen_w.max(1)) * scale).round() as i32;
        let py = (ry * f64::from(screen_h.max(1)) * scale).round() as i32;
        (px, py)
    }
}

/// Caps screenshot payloads at `max_bytes` (e.g. `1_048_576` = 1 MB) before sending to VLMs.
pub fn cap_screenshot_bytes(raw_bytes: &[u8], max_bytes: usize) -> Result<Vec<u8>, String> {
    if raw_bytes.is_empty() {
        return Err("Screenshot buffer is empty".to_string());
    }
    if raw_bytes.len() <= max_bytes {
        return Ok(raw_bytes.to_vec());
    }
    Err(format!(
        "Screenshot size {} bytes exceeds maximum {} byte VLM cap; recompress JPEG/PNG before upload",
        raw_bytes.len(),
        max_bytes
    ))
}

#[cfg(test)]
mod credential_hold_tests {
    use super::*;

    #[test]
    fn keyed_tool_request_is_rejected_before_transport() {
        let secret = "synthetic-not-a-real-key";
        let error = ToolCallingAgent::run_chat_completion(
            "https://example.invalid/v1",
            secret,
            "fixture",
            &[],
            &json!([]),
        )
        .unwrap_err();
        assert!(error.contains("unavailable"));
        assert!(!error.contains(secret));
        assert!(!error.contains("example.invalid"));
    }
}
