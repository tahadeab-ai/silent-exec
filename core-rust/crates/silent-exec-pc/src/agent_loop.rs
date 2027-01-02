//! Multi-Step Problem-Solving ReAct Loop for SilentExec Desktop (`v3.2.0`).
//!
//! Implements Observe -> Think -> Act -> Verify (up to 8 turns) with:
//! - Sub-Goal Progress Checklist (`[DONE]` / `[CURRENT]`)
//! - Repeat-Action Ban (blocks identical repeated calls and halts cleanly after 2 recovery turns)
//! - Built-in actions (`read_file`, `write_file`, `search_files`,
//!   `launch_app`, `open_folder`, `open_url`, `set_volume`, `copy_to_clipboard`, `memory_save`, `reply`)
//! - External web, Goose and MCP execution are unavailable pending qualification

use crate::agent_engine::{AgentTurnDecision, ToolCallingAgent, ToolLoopStep};
use crate::config::AppConfig;
use crate::executor::{
    action_type_to_str, agent_command_record_cost, agent_preflight, approval_text, ExecutionResult,
    PcExecutor, MAX_AGENT_TASK_RECORDS,
};
use serde_json::json;
use silent_exec_core::{
    ActionCommand, ActionType, ExecutionMode, Platform, SafetyDecision, SafetyGate,
};
use std::collections::HashSet;

#[derive(Debug, Clone)]
struct StepRecord {
    action: String,
    target: String,
    succeeded: bool,
}

/// Failure carries only inert step-index/action/stage evidence, never model thoughts,
/// output, targets, file paths, or raw execution details.
#[derive(Debug)]
pub struct AgentLoopFailure {
    pub steps: Vec<ToolLoopStep>,
    pub message: String,
}

fn partial_failure(mut steps: Vec<ToolLoopStep>, error: String) -> AgentLoopFailure {
    let message = if steps.is_empty() {
        error
    } else {
        "Agent stopped before independently verified completion; previous actions may have taken effect.".to_string()
    };
    for step in &mut steps {
        step.thought = None;
        step.details = "Partial step record; completion not verified.".to_string();
    }
    AgentLoopFailure { steps, message }
}

pub struct PcAgentLoop;

impl PcAgentLoop {
    /// Splits a compound user goal into a lightweight sub-goal checklist (up to 6 items).
    pub fn parse_sub_goals(goal: &str) -> Vec<String> {
        let mut parts: Vec<String> = Vec::new();
        let mut current = String::new();
        let lower = goal.to_lowercase();
        let chars: Vec<char> = goal.chars().collect();
        let lower_chars: Vec<char> = lower.chars().collect();
        let mut i = 0;

        while i < chars.len() {
            let rest_lower: String = lower_chars[i..].iter().collect();
            let sep_len = if rest_lower.starts_with(" then ") {
                Some(6)
            } else if rest_lower.starts_with(" and ") {
                Some(5)
            } else if rest_lower.starts_with(" ثم ") {
                Some(4)
            } else if rest_lower.starts_with(" و ") {
                Some(3)
            } else if chars[i] == ',' || chars[i] == '،' {
                Some(1)
            } else {
                None
            };

            if let Some(len) = sep_len {
                let trimmed = current.trim().to_string();
                if !trimmed.is_empty() {
                    parts.push(trimmed);
                }
                current.clear();
                i += len;
                continue;
            }
            current.push(chars[i]);
            i += 1;
        }

        let tail = current.trim().to_string();
        if !tail.is_empty() {
            parts.push(tail);
        }

        if parts.is_empty() {
            vec![goal.trim().to_string()]
        } else {
            parts.into_iter().take(6).collect()
        }
    }

    pub fn normalize_target(target: Option<&str>) -> String {
        target
            .unwrap_or("")
            .trim()
            .to_lowercase()
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    }

    /// Compatibility entrypoint. No network request is made until URL scopes,
    /// redirect/SSRF protections and cancellation have been qualified.
    pub fn execute_web_fetch(_query_or_url: &str) -> Result<String, String> {
        Err(
            "Agent web fetch is unavailable pending URL and network scope qualification."
                .to_string(),
        )
    }

    /// Runs the full ReAct loop for the configured backend (Local GGUF / Ollama / OpenAI / Goose).
    pub fn run(
        goal: &str,
        cfg: &AppConfig,
        executor: &PcExecutor,
        dry_run: bool,
        max_steps: usize,
    ) -> Result<(Vec<ToolLoopStep>, String, Option<ActionCommand>), String> {
        Self::run_controlled(
            goal,
            cfg,
            executor,
            if dry_run {
                ExecutionMode::DryRun
            } else {
                ExecutionMode::Interactive
            },
            max_steps,
            &|| false,
        )
    }

    pub fn run_controlled(
        goal: &str,
        cfg: &AppConfig,
        executor: &PcExecutor,
        mode: ExecutionMode,
        max_steps: usize,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<(Vec<ToolLoopStep>, String, Option<ActionCommand>), String> {
        Self::run_controlled_report(goal, cfg, executor, mode, max_steps, cancelled)
            .map_err(|failure| failure.message)
    }

    pub fn run_controlled_report(
        goal: &str,
        cfg: &AppConfig,
        executor: &PcExecutor,
        mode: ExecutionMode,
        max_steps: usize,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<(Vec<ToolLoopStep>, String, Option<ActionCommand>), AgentLoopFailure> {
        let mut steps = Vec::new();
        match Self::run_controlled_inner(
            goal, cfg, executor, mode, max_steps, cancelled, &mut steps,
        ) {
            Ok((summary, pending)) => Ok((steps, summary, pending)),
            Err(error) => Err(partial_failure(steps, error)),
        }
    }

    fn run_controlled_inner(
        goal: &str,
        cfg: &AppConfig,
        executor: &PcExecutor,
        mode: ExecutionMode,
        max_steps: usize,
        cancelled: &dyn Fn() -> bool,
        steps: &mut Vec<ToolLoopStep>,
    ) -> Result<(String, Option<ActionCommand>), String> {
        ensure_not_cancelled(cancelled)?;
        let dry_run = mode == ExecutionMode::DryRun;
        ensure_agent_backend(&cfg.backend, mode)?;
        if executor.is_dry_run() != dry_run {
            return Err("Executor mode does not match the agent execution mode.".to_string());
        }

        let (endpoint_base, api_key, model_name) = match cfg.backend.as_str() {
            "ollama" => (
                cfg.ollama_url.clone(),
                String::new(),
                cfg.ollama_model.clone(),
            ),
            _ => return Err("No qualified desktop agent model endpoint is selected.".to_string()),
        };

        // MCP subprocesses and arbitrary tools require a separately qualified,
        // task-scoped approval and cancellation lifecycle. Do not start them here.
        let discovered: Vec<(
            crate::config::McpServerConfig,
            Vec<crate::mcp_bridge::McpTool>,
        )> = Vec::new();

        let mut tool_refs: Vec<(&str, &crate::mcp_bridge::McpTool)> = Vec::new();
        for (srv, tools) in &discovered {
            for t in tools {
                tool_refs.push((srv.name.as_str(), t));
            }
        }

        let tools_schema = ToolCallingAgent::build_tools_schema(&tool_refs);
        let sub_goals = Self::parse_sub_goals(goal);
        let mut completed_sub_goals = 0usize;
        // Do not automatically attach private saved memories to model-provider requests.
        let system_prompt = build_pro_system_prompt("");

        let mut messages = vec![
            json!({ "role": "system", "content": system_prompt }),
            json!({
                "role": "user",
                "content": format_user_turn_prompt(goal, &sub_goals, completed_sub_goals, None)
            }),
        ];

        let mut history: Vec<StepRecord> = Vec::new();
        let mut seen_nav: HashSet<(String, String)> = HashSet::new();
        let mut consecutive_recovery_turns = 0usize;
        let limit = max_steps.clamp(1, 8);

        for step_idx in 1..=limit {
            ensure_not_cancelled(cancelled)?;
            if steps.len() >= MAX_AGENT_TASK_RECORDS {
                return Err(
                    "Agent task record budget exhausted; no further action dispatched.".to_string(),
                );
            }
            let raw = ToolCallingAgent::run_chat_completion(
                &endpoint_base,
                &api_key,
                &model_name,
                &messages,
                &tools_schema,
            )?;
            ensure_not_cancelled(cancelled)?;
            let decision = ToolCallingAgent::parse_response(&raw, &tool_refs)?;

            match decision {
                AgentTurnDecision::FinalReply(reply) => {
                    steps.push(ToolLoopStep {
                        step_index: step_idx,
                        thought: None,
                        action_label: "reply".to_string(),
                        details: reply.clone(),
                        stage: "reply".to_string(),
                    });
                    return Ok((reply, None));
                }
                AgentTurnDecision::McpCall {
                    server_name,
                    tool_name,
                    arguments: _,
                    thought: _,
                } => {
                    if server_name == "builtin" && tool_name == "web_fetch" {
                        return Err("Agent web fetch is unavailable pending URL and network scope qualification.".to_string());
                    }

                    return Err(format!("MCP tool {}/{} is unavailable in the agent until task-scoped approval is supported.", server_name, tool_name));
                }
                AgentTurnDecision::Action(mut cmd) => {
                    if cmd.platform == Platform::Any {
                        cmd.platform = Platform::Pc;
                    }
                    let action_name = action_type_to_str(cmd.action).to_string();

                    if cmd.action == ActionType::Done || cmd.action == ActionType::Reply {
                        let summary = cmd
                            .target
                            .clone()
                            .or_else(|| cmd.thought.clone())
                            .ok_or_else(|| "Agent supplied no completion summary".to_string())?;
                        steps.push(ToolLoopStep {
                            step_index: step_idx,
                            thought: cmd.thought.clone(),
                            action_label: action_name,
                            details: summary.clone(),
                            stage: "unverified".to_string(),
                        });
                        return Ok((summary, None));
                    }

                    // Repeat-Action Ban
                    let norm_target = Self::normalize_target(cmd.target.as_deref());
                    let is_nav = matches!(
                        cmd.action,
                        ActionType::LaunchApp | ActionType::OpenFolder | ActionType::OpenUrl
                    );
                    let repeated_nav =
                        is_nav && seen_nav.contains(&(action_name.clone(), norm_target.clone()));
                    let repeated_failed = history.last().is_some_and(|prev| {
                        !prev.succeeded && prev.action == action_name && prev.target == norm_target
                    });

                    if repeated_nav || repeated_failed {
                        consecutive_recovery_turns += 1;
                        if consecutive_recovery_turns >= 2 {
                            let msg = format!(
                                "Stopped cleanly: repeated '{}' action blocked after 2 recovery turns.",
                                action_name
                            );
                            steps.push(ToolLoopStep {
                                step_index: step_idx,
                                thought: cmd.thought.clone(),
                                action_label: action_name,
                                details: msg.clone(),
                                stage: "blocked".to_string(),
                            });
                            return Err(msg);
                        }

                        let directive = format!(
                            "BLOCKED REPEAT: Do NOT call {}({}) again. Choose a different tool/action or finish with reply/done.",
                            action_name,
                            cmd.target.as_deref().unwrap_or("")
                        );
                        steps.push(ToolLoopStep {
                            step_index: step_idx,
                            thought: cmd.thought.clone(),
                            action_label: action_name,
                            details: directive.clone(),
                            stage: "blocked".to_string(),
                        });
                        messages.push(json!({
                            "role": "user",
                            "content": format_user_turn_prompt(goal, &sub_goals, completed_sub_goals, Some(&directive))
                        }));
                        continue;
                    }

                    if let Some(reason) = agent_preflight(&cmd, dry_run) {
                        steps.push(ToolLoopStep {
                            step_index: step_idx,
                            thought: None,
                            action_label: action_name,
                            details: reason.clone(),
                            stage: "blocked".to_string(),
                        });
                        return Err(reason);
                    }
                    ensure_record_budget(steps.len(), &cmd)?;
                    match SafetyGate::evaluate(&cmd) {
                        SafetyDecision::Block { reason } => {
                            steps.push(ToolLoopStep {
                                step_index: step_idx,
                                thought: cmd.thought.clone(),
                                action_label: action_name,
                                details: reason.clone(),
                                stage: "blocked".to_string(),
                            });
                            return Err(format!("Blocked by SafetyGate: {}", reason));
                        }
                        SafetyDecision::RequireConfirm { reason } if !dry_run => {
                            let approval = format!("{}: {}", approval_text(&cmd), reason);
                            steps.push(ToolLoopStep {
                                step_index: step_idx,
                                thought: cmd.thought.clone(),
                                action_label: action_name,
                                details: approval.clone(),
                                stage: "awaiting_confirm".to_string(),
                            });
                            return Ok((approval, Some(cmd)));
                        }
                        _ => {}
                    }

                    ensure_not_cancelled(cancelled)?;
                    if mode == ExecutionMode::Interactive {
                        let approval = approval_text(&cmd);
                        steps.push(ToolLoopStep {
                            step_index: step_idx,
                            thought: cmd.thought.clone(),
                            action_label: action_name,
                            details: approval.clone(),
                            stage: "awaiting_confirm".to_string(),
                        });
                        return Ok((approval, Some(cmd)));
                    }
                    let (exec_res, children) =
                        executor.execute_controlled(&cmd, dry_run, cancelled);
                    let batch_has_child_records = !children.is_empty();
                    for child in children {
                        steps.push(ToolLoopStep {
                            step_index: step_idx,
                            thought: None,
                            action_label: child.action,
                            details: "Batch child result; goal completion not verified."
                                .to_string(),
                            stage: child.stage.to_string(),
                        });
                    }
                    let (ok, msg, stage) = match exec_res {
                        ExecutionResult::Success { details, .. } => (true, details, "dispatched"),
                        ExecutionResult::DryRun { message, .. } => (true, message, "preview"),
                        ExecutionResult::Error { message, .. } => (false, message, "failed"),
                        ExecutionResult::Blocked { reason, .. } => (false, reason, "blocked"),
                        ExecutionResult::ConfirmationRequired { reason, .. } => {
                            (false, reason, "failed")
                        }
                    };

                    if is_nav && ok {
                        seen_nav.insert((action_name.clone(), norm_target.clone()));
                    }
                    history.push(StepRecord {
                        action: action_name.clone(),
                        target: norm_target,
                        succeeded: ok,
                    });

                    if ok {
                        consecutive_recovery_turns = 0;
                        if completed_sub_goals < sub_goals.len() {
                            completed_sub_goals += 1;
                        }
                    }

                    steps.push(ToolLoopStep {
                        step_index: step_idx,
                        thought: cmd.thought.clone(),
                        action_label: action_name.clone(),
                        details: msg.clone(),
                        stage: stage.to_string(),
                    });

                    // A partially attempted batch is not safe to retry or
                    // replan automatically: earlier children may have acted.
                    ensure_not_cancelled(cancelled)?;
                    if !ok && batch_has_child_records {
                        return Err("Batch stopped after a child result; previous actions may have taken effect.".to_string());
                    }

                    messages.push(json!({
                        "role": "assistant",
                        "content": serde_json::to_string(&cmd).unwrap_or_default()
                    }));
                    messages.push(json!({
                        "role": "user",
                        "content": format!(
                            "Action {} result (ok={}): {}\n\n{}",
                            action_name,
                            ok,
                            msg,
                            format_user_turn_prompt(goal, &sub_goals, completed_sub_goals, None)
                        )
                    }));
                }
            }
        }

        Err(format!(
            "Step limit reached ({}); goal completion is not verified",
            limit
        ))
    }
}

fn ensure_record_budget(used: usize, cmd: &ActionCommand) -> Result<(), String> {
    let required = agent_command_record_cost(cmd)?;
    // Reserve the parked approval record as well as the eventual result; a
    // conservative reservation for non-interactive actions avoids truncation.
    if used.saturating_add(required).saturating_add(1) > MAX_AGENT_TASK_RECORDS {
        return Err(
            "Agent task record budget exhausted; no further action dispatched.".to_string(),
        );
    }
    Ok(())
}

fn ensure_not_cancelled(cancelled: &dyn Fn() -> bool) -> Result<(), String> {
    if cancelled() {
        Err("Agent cancelled; no further action dispatched. Previously started actions may have taken effect.".to_string())
    } else {
        Ok(())
    }
}

fn ensure_agent_backend(backend: &str, mode: ExecutionMode) -> Result<(), String> {
    if backend == "goose_acp" {
        if mode == ExecutionMode::DryRun {
            Err("Goose cannot run in preview mode.".to_string())
        } else {
            Err("Goose agent execution is disabled until task-scoped approval and process cancellation are supported.".to_string())
        }
    } else if backend == "openai_compat" {
        Err("Cloud Agent inference is unavailable until provider transport and credential handling are qualified.".to_string())
    } else if backend != "ollama" {
        Err("No qualified desktop agent model endpoint is selected.".to_string())
    } else {
        Ok(())
    }
}

fn build_pro_system_prompt(memory_ctx: &str) -> String {
    let base = "You are SilentExec Desktop, a problem-solving Windows AI assistant and ReAct OS agent. \
        You can answer questions, write code, draft documents, and explain errors using action='reply' with rich Markdown in 'target'. \
        You also have built-in tools via execute_pc_action (read_file, write_file, search_files, launch_app, open_folder, open_url, set_volume, copy_to_clipboard, memory_save). Web fetch, Goose and MCP tools are unavailable. \
        Reason briefly in 'thought', never repeat an already-executed launch/open action, and emit 'reply' or 'done' when the goal is complete.";
    if memory_ctx.trim().is_empty() {
        base.to_string()
    } else {
        format!("{}\n\n{}", base, memory_ctx.trim())
    }
}

fn format_user_turn_prompt(
    goal: &str,
    sub_goals: &[String],
    completed: usize,
    recovery_directive: Option<&str>,
) -> String {
    let mut out = format!("Goal: {}", goal.trim());
    if sub_goals.len() > 1 {
        let mut lines = Vec::new();
        for (idx, item) in sub_goals.iter().enumerate() {
            let tag = if idx < completed {
                " [DONE]"
            } else if idx == completed {
                " [CURRENT]"
            } else {
                ""
            };
            lines.push(format!("{}. {}{}", idx + 1, item, tag));
        }
        out.push_str(&format!("\n\nProgress Checklist:\n{}", lines.join("\n")));
    }
    if let Some(dir) = recovery_directive {
        out.push_str(&format!("\n\n{}", dir));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn partial_failure_keeps_inert_dispatch_and_blocked_records_only() {
        let steps = vec![
            ToolLoopStep {
                step_index: 1,
                thought: Some("secret thought".to_string()),
                action_label: "create_note".to_string(),
                details: "secret target".to_string(),
                stage: "dispatched".to_string(),
            },
            ToolLoopStep {
                step_index: 2,
                thought: Some("secret thought".to_string()),
                action_label: "launch_app".to_string(),
                details: "secret target".to_string(),
                stage: "blocked".to_string(),
            },
        ];
        let failure = partial_failure(steps, "secret error".to_string());
        assert_eq!(failure.steps.len(), 2);
        assert_eq!(failure.steps[0].stage, "dispatched");
        assert_eq!(failure.steps[1].stage, "blocked");
        assert_eq!(failure.steps[0].action_label, "create_note");
        assert!(failure.steps.iter().all(|step| step.thought.is_none()));
        assert!(!format!("{failure:?}").contains("secret"));
        assert!(failure
            .message
            .contains("previous actions may have taken effect"));
    }

    #[test]
    fn batch_record_budget_reserves_for_approval_and_every_leaf_result() {
        let batch: ActionCommand = serde_json::from_value(json!({
            "action":"batch_actions","actions":[
                {"action":"create_note","target":"one"},
                {"action":"create_note","target":"two"},
                {"action":"create_note","target":"three"}
            ]
        }))
        .unwrap();
        assert_eq!(agent_command_record_cost(&batch).unwrap(), 4);
        assert!(ensure_record_budget(MAX_AGENT_TASK_RECORDS - 5, &batch).is_ok());
        assert!(ensure_record_budget(MAX_AGENT_TASK_RECORDS - 4, &batch).is_err());
    }

    #[test]
    fn cancelled_agent_admission_fails_before_dispatch() {
        assert!(ensure_not_cancelled(&|| true).is_err());
        assert!(ensure_not_cancelled(&|| false).is_ok());
    }

    #[test]
    fn unqualified_goose_is_blocked_in_all_modes_including_preview() {
        let mut cfg = AppConfig::default();
        cfg.backend = "goose_acp".to_string();
        let executor = PcExecutor::new(crate::indexer::FileIndexer::new(vec![]), true);
        for mode in [
            ExecutionMode::DryRun,
            ExecutionMode::Interactive,
            ExecutionMode::Silent,
        ] {
            assert!(ensure_agent_backend("goose_acp", mode).is_err());
            assert!(ensure_agent_backend("ollama", mode).is_ok());
            assert!(ensure_agent_backend("local", mode).is_err());
            assert!(ensure_agent_backend("openai_compat", mode).is_err());
        }
        let result =
            PcAgentLoop::run_controlled("test", &cfg, &executor, ExecutionMode::DryRun, 1, &|| {
                false
            });
        assert!(result.unwrap_err().contains("Goose cannot run in preview"));
        assert!(PcAgentLoop::execute_web_fetch("http://127.0.0.1").is_err());
        cfg.backend = "local".to_string();
        assert!(PcAgentLoop::run_controlled(
            "test",
            &cfg,
            &executor,
            ExecutionMode::Silent,
            1,
            &|| false
        )
        .is_err());
    }

    #[test]
    fn unqualified_cloud_agent_refuses_before_credential_or_inference_use() {
        let mut cfg = AppConfig::default();
        cfg.backend = "openai_compat".to_string();
        cfg.openai_api_key = "SYNTHETIC_NON_SECRET_TEST_VALUE".to_string();
        let executor = PcExecutor::new(crate::indexer::FileIndexer::new(vec![]), false);
        let result =
            PcAgentLoop::run_controlled("test", &cfg, &executor, ExecutionMode::Silent, 1, &|| {
                false
            });
        let message = result.unwrap_err();
        assert!(message.contains("Cloud Agent inference is unavailable"));
        assert!(!message.contains("SYNTHETIC_NON_SECRET_TEST_VALUE"));
    }

    #[test]
    fn preview_rejects_live_executor_before_model_request() {
        let mut cfg = AppConfig::default();
        cfg.backend = "ollama".to_string();
        let executor = PcExecutor::new(crate::indexer::FileIndexer::new(vec![]), false);
        let result =
            PcAgentLoop::run_controlled("test", &cfg, &executor, ExecutionMode::DryRun, 1, &|| {
                false
            });
        assert!(result.unwrap_err().contains("Executor mode does not match"));
    }

    #[test]
    fn test_sub_goal_parsing_arabic_and_english() {
        let goals = PcAgentLoop::parse_sub_goals("Open Chrome and search Rust then summarize");
        assert_eq!(goals.len(), 3);
        assert_eq!(goals[0], "Open Chrome");
        assert_eq!(goals[1], "search Rust");
        assert_eq!(goals[2], "summarize");

        let ar_goals = PcAgentLoop::parse_sub_goals("افتح المجلد ثم اقرأ الملف");
        assert_eq!(ar_goals.len(), 2);
    }

    #[test]
    fn test_checklist_prompt_formatting() {
        let sub = vec!["Step A".to_string(), "Step B".to_string()];
        let prompt = format_user_turn_prompt("Do A and B", &sub, 1, Some("BLOCKED REPEAT"));
        assert!(prompt.contains("1. Step A [DONE]"));
        assert!(prompt.contains("2. Step B [CURRENT]"));
        assert!(prompt.contains("BLOCKED REPEAT"));
    }
}
