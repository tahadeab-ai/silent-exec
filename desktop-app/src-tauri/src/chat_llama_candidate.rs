//! Test-only OpenAI SSE adapter candidate. Compiled only from the native
//! local Chat test module. No real runtime ownership proof, credentials,
//! renderer registration, provider activation, or downloads.
#[cfg(all(test, windows, target_arch = "x86_64"))]
#[path = "chat_llama_owned_win.rs"]
pub(in crate::local_chat::live) mod owned_win;

use super::*;
use std::{net::{Ipv4Addr, TcpListener}, sync::atomic::{AtomicBool, Ordering as AtomicOrdering}};

const MAX_BODY: usize = 1024 * 1024;
const MAX_LINE: usize = 64 * 1024;
const MAX_FRAMES: usize = 2048;
const MAX_TEXT: usize = 8192;
const INVALID: &str = "Invalid local llama.cpp stream.";
pub(super) const FIXTURE_LENGTH_LIMIT: &str = "Local llama.cpp response reached a limit; reply was not saved.";
const OWNER_INVALID: &str = "Synthetic listener capability is unavailable.";

// One SSE data line per event, terminated by a blank LF/CRLF line. This
// deliberately accepts only the reviewed llama.cpp text response subset.
// No generic SSE field/event replay, tool events, or unsolicited telemetry.
struct SseAccumulator {
    alias: String,
    stream_id: Option<String>,
    pending: Vec<u8>,
    event: Option<Vec<u8>>,
    answer: String,
    held_prefix: String,
    wire_bytes: usize,
    frames: usize,
    terminal: Option<bool>, // true means capped, false normal stop.
    done: bool,
    failed: bool,
}
impl SseAccumulator {
    fn new(alias: &str) -> Result<Self, &'static str> {
        if !valid_alias(alias) { return Err(INVALID); }
        Ok(Self { alias: alias.into(), stream_id: None, pending: vec![], event: None,
            answer: String::new(), held_prefix: String::new(), wire_bytes: 0,
            frames: 0, terminal: None, done: false, failed: false })
    }
    fn push(&mut self, bytes: &[u8]) -> Result<String, &'static str> {
        if self.failed { return Err(INVALID); }
        let result = self.push_inner(bytes);
        if result.is_err() { self.failed = true; }
        result
    }
    fn push_inner(&mut self, bytes: &[u8]) -> Result<String, &'static str> {
        self.wire_bytes = self.wire_bytes.checked_add(bytes.len()).ok_or(INVALID)?;
        if self.wire_bytes > MAX_BODY { return Err(INVALID); }
        let mut update = String::new();
        for &byte in bytes {
            if self.done { return Err(INVALID); }
            if byte != b'\n' {
                if self.pending.len() >= MAX_LINE { return Err(INVALID); }
                self.pending.push(byte);
                continue;
            }
            let mut line = std::mem::take(&mut self.pending);
            if line.last() == Some(&b'\r') { line.pop(); }
            if line.is_empty() {
                let event = self.event.take().ok_or(INVALID)?;
                self.frames += 1;
                if self.frames > MAX_FRAMES { return Err(INVALID); }
                update.push_str(&self.decode_event(&event)?);
            } else {
                if self.event.is_some() { return Err(INVALID); }
                let data = line.strip_prefix(b"data: ").ok_or(INVALID)?;
                if data.is_empty() { return Err(INVALID); }
                self.event = Some(data.to_vec());
            }
        }
        Ok(update)
    }
    fn decode_event(&mut self, event: &[u8]) -> Result<String, &'static str> {
        if event == b"[DONE]" {
            if self.terminal.is_none() || !self.held_prefix.is_empty() { return Err(INVALID); }
            self.done = true;
            return Ok(String::new());
        }
        if self.terminal.is_some() { return Err(INVALID); }
        // Reuse the production duplicate-key rejector at every JSON depth.
        let frame = unique_json_object(event).map_err(|_| INVALID)?;
        let fields = frame.as_object().ok_or(INVALID)?;
        // Exact b13368 chunk serializer fields. No debug/verbose payloads,
        // embedded messages, tool metadata, or arbitrary protocol extensions.
        if fields.keys().any(|key| !matches!(key.as_str(),
            "id" | "model" | "object" | "choices" | "created" | "system_fingerprint" | "timings")) ||
            fields.get("created").is_some_and(|v| v.as_u64().is_none()) ||
            fields.get("system_fingerprint").is_some_and(|v| !v.is_string()) ||
            fields.get("timings").is_some_and(|v| !v.is_object()) {
            return Err(INVALID);
        }
        if frame.get("object").and_then(Value::as_str) != Some("chat.completion.chunk") ||
            frame.get("model").and_then(Value::as_str) != Some(self.alias.as_str()) ||
            frame.get("error").is_some_and(|v| !v.is_null()) || remote_marker(&frame) {
            return Err(INVALID);
        }
        let id = frame.get("id").and_then(Value::as_str).filter(|s|
            !s.is_empty() && s.len() <= 128 && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'))
            .ok_or(INVALID)?;
        let choices = frame.get("choices").and_then(Value::as_array).filter(|xs| xs.len() == 1).ok_or(INVALID)?;
        let choice = choices[0].as_object().ok_or(INVALID)?;
        if choice.get("index").and_then(Value::as_u64) != Some(0) ||
            choice.keys().any(|key| !matches!(key.as_str(), "index" | "delta" | "finish_reason" | "logprobs")) ||
            choice.get("logprobs").is_some_and(|v| !v.is_null()) {
            return Err(INVALID);
        }
        let delta = choice.get("delta").and_then(Value::as_object).ok_or(INVALID)?;
        // Only these delta keys are admitted. Reasoning stays out of answer
        // even if it consumes all prediction tokens. Reject tool/function
        // calls (even empty malformed forms) and unsupported modalities.
        if delta.keys().any(|key| !matches!(key.as_str(),
            "role" | "content" | "reasoning_content" | "reasoning" | "tool_calls" | "function_call")) {
            return Err(INVALID);
        }
        for field in ["reasoning", "reasoning_content"] {
            if delta.get(field).is_some_and(|v| !v.is_null() && !v.is_string()) { return Err(INVALID); }
        }
        for field in ["tool_calls", "function_call"] {
            if delta.get(field).is_some_and(|v| !v.is_null()) { return Err(INVALID); }
        }
        // llama.cpp sends role=assistant in the initial event. Later role
        // may be absent; an explicitly wrong/null role is never accepted.
        let first = self.stream_id.is_none();
        if first && delta.get("role").and_then(Value::as_str) != Some("assistant") {
            return Err(INVALID);
        }
        if let Some(role) = delta.get("role") {
            if role.as_str() != Some("assistant") { return Err(INVALID); }
        }
        if let Some(previous) = &self.stream_id {
            if previous != id { return Err(INVALID); }
        } else { self.stream_id = Some(id.to_owned()); }
        let finish = match choice.get("finish_reason") {
            Some(Value::Null) => None,
            Some(Value::String(reason)) if reason == "stop" => Some(false),
            Some(Value::String(reason)) if reason == "length" => Some(true),
            _ => return Err(INVALID),
        };
        let text = match delta.get("content") {
            None | Some(Value::Null) => "",
            Some(Value::String(s)) => s.as_str(),
            _ => return Err(INVALID),
        };
        let visible = self.visible_content(text)?;
        if finish.is_some() {
            if !self.held_prefix.is_empty() { return Err(INVALID); }
            self.terminal = finish;
        }
        Ok(visible)
    }
    fn visible_content(&mut self, text: &str) -> Result<String, &'static str> {
        // A content field must never smuggle raw reasoning/tool markup.
        // Hold a possibly fragmented marker prefix across SSE events; do
        // not expose that prefix or its subsequent content if it completes.
        // This narrow fixture does NOT qualify arbitrary template formats.
        const MARKERS: &[&str] = &["<think", "</think", "<tool_call", "</tool_call", "<function", "</function", "<|"];
        let mut combined = std::mem::take(&mut self.held_prefix);
        combined.push_str(text);
        if self.answer.len().saturating_add(combined.len()) > MAX_TEXT { return Err(INVALID); }
        let lower = combined.to_ascii_lowercase();
        if MARKERS.iter().any(|marker| lower.contains(*marker)) { return Err(INVALID); }
        let mut hold = 0;
        for marker in MARKERS {
            for size in 1..marker.len() {
                if lower.ends_with(&marker[..size]) { hold = hold.max(size); }
            }
        }
        let cut = combined.len() - hold;
        // Marker prefixes are ASCII, so this cut is on a UTF-8 boundary.
        self.held_prefix = combined.split_off(cut);
        self.answer.push_str(&combined);
        Ok(combined)
    }
    fn finish(self) -> Result<String, &'static str> {
        if self.failed || !self.done || !self.pending.is_empty() || self.event.is_some() ||
            !self.held_prefix.is_empty() { return Err(INVALID); }
        match self.terminal {
            Some(true) => Err(FIXTURE_LENGTH_LIMIT),
            Some(false) if !self.answer.trim().is_empty() => Ok(self.answer),
            _ => Err(INVALID),
        }
    }
}
fn valid_alias(alias: &str) -> bool {
    let synthetic = alias.starts_with("fixture-llama-") && alias.len() <= 64 &&
        alias.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-');
    #[cfg(all(windows,target_arch="x86_64"))]
    let real = alias.strip_prefix("silentexec-ci-").is_some_and(|s|
        s.len()==32 && s.bytes().all(|b|b.is_ascii_digit() || (b'a'..=b'f').contains(&b)));
    #[cfg(not(all(windows,target_arch="x86_64")))]
    let real = false;
    synthetic || real
}

// This is explicitly a SAME-PROCESS synthetic socket capability, not an
// OwnedLlamaEndpoint or proof of OS process identity. No production
// constructor exists. A future actual Windows Job/child/PID capability must
// be reviewed separately before running a real model or activating backend.
struct FixtureEndpoint {
    listener: TcpListener,
    alias: String,
    header: transport::FixtureHeader,
    valid: AtomicBool,
}
impl FixtureEndpoint {
    fn new_fixture(listener: &TcpListener, alias: &str, root: &Path, marker: &str) -> Result<Self, String> {
        if !alias.starts_with("fixture-llama-") || !valid_alias(alias) { return Err(OWNER_INVALID.into()); }
        let addr = listener.local_addr().map_err(|_| OWNER_INVALID)?;
        if addr.ip() != std::net::IpAddr::V4(Ipv4Addr::LOCALHOST) || addr.port() == 0 {
            return Err(OWNER_INVALID.into());
        }
        Ok(Self { listener: listener.try_clone().map_err(|_| OWNER_INVALID)?, alias: alias.into(),
            header: transport::FixtureHeader::new_fixture(root, marker).map_err(|_| OWNER_INVALID)?,
            valid: AtomicBool::new(true) })
    }
    fn check(&self, alias: &str) -> Result<u16, String> {
        if !self.valid.load(AtomicOrdering::Acquire) || self.alias != alias {
            return Err(OWNER_INVALID.into());
        }
        let addr = self.listener.local_addr().map_err(|_| OWNER_INVALID)?;
        if addr.ip() != std::net::IpAddr::V4(Ipv4Addr::LOCALHOST) || addr.port() == 0 {
            return Err(OWNER_INVALID.into());
        }
        Ok(addr.port())
    }
    fn invalidate(&self) { self.valid.store(false, AtomicOrdering::Release); }
}

fn verified_report(report: transport::Report, deadline: Instant) -> Result<(), String> {
    if report.result.is_ok() && (!report.reaped || report.pid.is_none()) {
        return Err("Fixture transfer process exit was not verified.".into());
    }
    report.result.map_err(|e| format!("Fixture llama transfer failed: {e:?}."))?;
    check_deadline(deadline)
}
fn exact_models(bytes: &[u8], alias: &str) -> Result<(), String> {
    let data = unique_json_object(bytes)?;
    let entries = data.get("data").and_then(Value::as_array).ok_or("Invalid fixture model list.")?;
    if entries.len() != 1 || entries[0].get("id").and_then(Value::as_str) != Some(alias) ||
        data.get("error").is_some_and(|v| !v.is_null()) || remote_marker(&data) || remote_marker(&entries[0]) {
        return Err("Fixture model identity mismatch.".into());
    }
    Ok(())
}
#[cfg(all(windows,target_arch="x86_64"))]
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
enum ProbeState { Healthy, Warming, AuthRejected, ModelReady }

#[cfg(all(windows,target_arch="x86_64"))]
fn classify_probe(route: Route, report: &transport::Report, bytes: &[u8], alias: &str,
    deadline: Instant) -> Result<ProbeState,String> {
    // No provisional status or body alone proves warmup or auth denial.
    // The transport publishes http_status only after complete EOF, exact
    // independent successful curl exit, and the cancellation/deadline fence.
    if report.pid.is_none() || !report.reaped || report.result != Ok(bytes.len()) {
        return Err("Native probe transport incomplete.".into());
    }
    check_deadline(deadline)?;
    let state = match (route,report.http_status) {
        (Route::OwnedLlamaHealth | Route::FixtureLlamaHealthProbe,Some(200)) => {
            if unique_json_object(bytes)? != json!({"status":"ok"}) {
                return Err("Native health response invalid.".into());
            }
            ProbeState::Healthy
        }
        (Route::OwnedLlamaHealth | Route::FixtureLlamaHealthProbe,Some(503)) => {
            // Exact b13368 middleware_server_state response only.
            if unique_json_object(bytes)? != json!({"error":{"message":"Loading model","type":"unavailable_error","code":503}}) {
                return Err("Native health warmup response invalid.".into());
            }
            ProbeState::Warming
        }
        (Route::OwnedLlamaMissingAuth | Route::OwnedLlamaWrongAuth | Route::FixtureLlamaAuthProbe,Some(401)) => {
            // Exact b13368 API-key middleware response, not any proxy 401.
            if unique_json_object(bytes)? != json!({"error":{"message":"Invalid API Key","type":"authentication_error","code":401}}) {
                return Err("Native authentication rejection invalid.".into());
            }
            ProbeState::AuthRejected
        }
        (Route::FixtureLlamaModels,Some(200)) => {
            exact_models(bytes,alias)?;
            ProbeState::ModelReady
        }
        _ => return Err("Native probe route/status mismatch.".into()),
    };
    check_deadline(deadline)?;
    Ok(state)
}

fn llama_body(payload: Value, model: &str) -> Result<Vec<u8>,String> {
    // Existing shared request builder controls exact history/evidence. The
    // adapter maps only reviewed text fields; no tool/URL/header from payload.
    if payload.get("model").and_then(Value::as_str) != Some(model) ||
        payload.pointer("/options/num_ctx").and_then(Value::as_u64) != Some(4096) ||
        payload.pointer("/options/num_predict").and_then(Value::as_u64) != Some(512) {
        return Err("Unexpected shared Chat request.".into());
    }
    let messages = payload.get("messages").and_then(Value::as_array).ok_or("Invalid shared Chat messages.")?;
    serde_json::to_vec(&json!({"model":model,"messages":messages,"stream":true,
        "max_tokens":512,"cache_prompt":false,"temperature":0.0,"seed":141,
        "stream_options":{"include_usage":false}}))
        .map_err(|_| "Could not encode fixture request.".into())
}
async fn generate_fixture<F>(slot: &mut TransferSlot, endpoint: &FixtureEndpoint, payload: Value,
    model: &str, rx: &mut watch::Receiver<bool>, deadline: Instant, mut preview: F) -> Result<String, String>
where F: FnMut(String) -> Result<(), Failure> {
    check_deadline(deadline)?;
    let port = endpoint.check(model)?;
    let mut models = Vec::new();
    verified_report(transport::transfer_fixture_llama(slot, Route::FixtureLlamaModels, port, None, deadline, rx,
        |bytes| { models.extend_from_slice(bytes); Ok(()) }, &endpoint.header).await, deadline)?;
    exact_models(&models, model)?;
    if endpoint.check(model)? != port { return Err(OWNER_INVALID.into()); }
    check_deadline(deadline)?;
    let body = llama_body(payload,model)?;
    let mut parser = SseAccumulator::new(model)?;
    verified_report(transport::transfer_fixture_llama(slot, Route::FixtureLlamaChat, port, Some(&body), deadline, rx,
        |chunk| {
            let delta = parser.push(chunk).map_err(|_| Failure::Parser)?;
            if !delta.is_empty() { preview(delta)?; }
            Ok(())
        }, &endpoint.header).await, deadline)?;
    if endpoint.check(model)? != port { return Err(OWNER_INVALID.into()); }
    check_deadline(deadline)?;
    let answer = parser.finish()?;
    check_deadline(deadline)?;
    Ok(answer)
}
fn run_fixture<F>(temp: &mut TemporaryChats, path: &Path, ctl: &StreamControl, ticket: Ticket,
    endpoint: &FixtureEndpoint, deadline: Instant, preview: F) -> Result<StreamResult, String>
where F: FnMut(String) -> Result<(), Failure> {
    // Same prepare/snapshot/registry/commit_pair and settlement as production
    // Ollama. A final capability check is performed before commit; native
    // process identity verification must replace this test-only socket gate.
    run_with_generator(temp, path, ctl, ticket, || endpoint.check(&endpoint.alias).map(|_| ()), deadline,
        |slot, payload, model, rx, deadline| tauri::async_runtime::block_on(
            generate_fixture(slot, endpoint, payload, model, rx, deadline, preview)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::{Read, Write}, net::TcpStream, thread};
    const ALIAS: &str = "fixture-llama-model";
    const TOKEN: &str = "fixture-only-no-secret";
    const STREAM_ID: &str = "fixture-stream-1";

    fn sse(id: &str, model: &str, delta: Value, finish: Value) -> Vec<u8> {
        format!("data: {}\n\n", json!({"id":id,"model":model,"object":"chat.completion.chunk",
            "choices":[{"index":0,"delta":delta,"finish_reason":finish}]})).into_bytes()
    }
    fn normal(text: &str) -> Vec<u8> {
        let mut bytes = sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":text}), Value::Null);
        bytes.extend(sse(STREAM_ID, ALIAS, json!({}), json!("stop")));
        bytes.extend_from_slice(b"data: [DONE]\n\n");
        bytes
    }
    fn length(text: &str) -> Vec<u8> {
        let mut bytes = sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":text,
            "reasoning_content":"private synthetic reasoning"}), Value::Null);
        bytes.extend(sse(STREAM_ID, ALIAS, json!({}), json!("length")));
        bytes.extend_from_slice(b"data: [DONE]\n\n");
        bytes
    }
    #[test]
    fn fragmented_sse_unicode_and_reasoning_separation() {
        let mut bytes = sse(STREAM_ID, ALIAS, json!({"role":"assistant","reasoning_content":"not visible"}), Value::Null);
        bytes.extend(sse(STREAM_ID, ALIAS, json!({"content":"أهلاً"}), Value::Null));
        bytes.extend(sse(STREAM_ID, ALIAS, json!({"content":" world"}), json!("stop")));
        bytes.extend_from_slice(b"data: [DONE]\n\n");
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        let mut preview = String::new();
        for chunk in bytes.chunks(1) { preview.push_str(&parser.push(chunk).unwrap()); }
        assert_eq!(preview, "أهلاً world");
        assert_eq!(parser.finish().unwrap(), preview);
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        let crlf = String::from_utf8(bytes).unwrap().replace('\n', "\r\n");
        assert_eq!(parser.push(crlf.as_bytes()).unwrap(), preview);
        assert_eq!(parser.finish().unwrap(), preview);
    }

    #[test]
    fn finish_capped_empty_or_visible_but_blank_normal_and_truncation_denied() {
        for content in ["partial", "", " "] {
            let mut parser = SseAccumulator::new(ALIAS).unwrap();
            assert_eq!(parser.push(&length(content)).unwrap(), content);
            assert_eq!(parser.finish(), Err(FIXTURE_LENGTH_LIMIT));
        }
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&normal(" ")).unwrap();
        assert_eq!(parser.finish(), Err(INVALID));
        let mut truncated = normal("partial");
        truncated.truncate(truncated.len()-1);
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&truncated).unwrap();
        assert_eq!(parser.finish(), Err(INVALID));
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&normal("ok")).unwrap();
        assert!(parser.push(b"extra").is_err());
        assert_eq!(parser.finish(), Err(INVALID));
    }

    #[test]
    fn unknown_alias_shape_role_duplicate_tools_and_terminal_fail_closed() {
        let invalid = [
            sse(STREAM_ID, "fixture-llama-other", json!({"role":"assistant","content":"x"}), Value::Null),
            sse(STREAM_ID, ALIAS, json!({"content":"x"}), Value::Null),
            sse(STREAM_ID, ALIAS, json!({"role":"user","content":"x"}), Value::Null),
            sse(STREAM_ID, ALIAS, json!({"role":"assistant","tool_calls":[{}],"content":"x"}), Value::Null),
            sse(STREAM_ID, ALIAS, json!({"role":"assistant","function_call":{}}), Value::Null),
            sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":"x"}), json!("tool_calls")),
            sse(STREAM_ID, ALIAS, json!({"role":"assistant","reasoning_content":{}}), Value::Null),
            b"data: [DONE]\n\n".to_vec(),
            b"event: message\n\n".to_vec(),
            b"data: {}\ndata: {}\n\n".to_vec(),
            format!("data: {{\"id\":\"{STREAM_ID}\",\"model\":\"foreign\",\"model\":\"{ALIAS}\",\"object\":\"chat.completion.chunk\",\"choices\":[]}}\n\n").into_bytes(),
            format!("data: {{\"id\":\"{STREAM_ID}\",\"model\":\"{ALIAS}\",\"object\":\"chat.completion.chunk\",\"choices\":[{{\"index\":0,\"delta\":{{\"role\":\"assistant\",\"content\":\"x\",\"content\":\"y\"}},\"finish_reason\":null}}]}}\n\n").into_bytes(),
        ];
        for input in invalid {
            let mut parser = SseAccumulator::new(ALIAS).unwrap();
            assert!(parser.push(&input).is_err());
            assert_eq!(parser.finish(), Err(INVALID));
        }
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":"ok"}), Value::Null)).unwrap();
        assert!(parser.push(&sse("other-id", ALIAS, json!({"content":"foreign"}), json!("stop"))).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":"ok"}), json!("stop"))).unwrap();
        assert!(parser.push(&sse(STREAM_ID, ALIAS, json!({}), json!("stop"))).is_err());
    }

    #[test]
    fn split_raw_reasoning_marker_never_reaches_preview() {
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert_eq!(parser.push(&sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":"safe <th"}), Value::Null)).unwrap(), "safe ");
        assert!(parser.push(&sse(STREAM_ID, ALIAS, json!({"content":"ink>hidden"}), Value::Null)).is_err());
        assert_eq!(parser.finish(), Err(INVALID));
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert_eq!(parser.push(&sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":"2 <"}), Value::Null)).unwrap(), "2 ");
        assert_eq!(parser.push(&sse(STREAM_ID, ALIAS, json!({"content":" 3"}), json!("stop"))).unwrap(), "< 3");
        parser.push(b"data: [DONE]\n\n").unwrap();
        assert_eq!(parser.finish().unwrap(), "2 < 3");
    }

    #[test]
    fn bounds_and_metadata_duplicates_fail_closed() {
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert!(parser.push(&vec![b'x'; MAX_LINE+1]).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert!(parser.push(&vec![b'x'; MAX_BODY+1]).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert!(parser.push(&normal(&"x".repeat(MAX_TEXT+1))).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&sse(STREAM_ID, ALIAS, json!({"role":"assistant"}), Value::Null)).unwrap();
        let event = sse(STREAM_ID, ALIAS, json!({}), Value::Null);
        for _ in 1..MAX_FRAMES { parser.push(&event).unwrap(); }
        assert!(parser.push(&event).is_err());
        assert!(exact_models(br#"{"data":[{"id":"fixture-llama-model"}],"data":[{"id":"fixture-llama-model"}]}"#, ALIAS).is_err());
        assert!(exact_models(br#"{"data":[{"id":"fixture-llama-model"},{"id":"fixture-llama-model"}]}"#, ALIAS).is_err());
    }

    struct Root(PathBuf);
    impl Root {
        fn new() -> Self {
            static SEQ: AtomicU64 = AtomicU64::new(0);
            for _ in 0..128 {
                let dir = std::env::temp_dir().join(format!("silentexec-llama-synthetic-{}-{}",
                    std::process::id(), SEQ.fetch_add(1, Ordering::Relaxed)));
                match fs::create_dir(&dir) {
                    Ok(()) => return Self(dir),
                    Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                    Err(e) => panic!("Synthetic fixture directory unavailable: {e}"),
                }
            }
            panic!("No isolated synthetic fixture directory");
        }
        fn history(&self) -> PathBuf { self.0.join("history.json") }
    }
    impl Drop for Root {
        fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
    }
    fn listener() -> TcpListener {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        listener
    }
    // This fixture itself must be bounded and fail closed. A peer cannot
    // extend the absolute header/body deadline merely by dripping bytes.
    fn read_before(socket: &mut TcpStream, buffer: &mut [u8], deadline: WallInstant) -> Result<usize, &'static str> {
        if buffer.is_empty() { return Err("Synthetic request empty read"); }
        loop {
            let remaining = deadline.checked_duration_since(WallInstant::now())
                .filter(|remaining| !remaining.is_zero()).ok_or("Synthetic request deadline")?;
            socket.set_read_timeout(Some(remaining.min(Duration::from_millis(250)).max(Duration::from_millis(1))))
                .map_err(|_| "Synthetic request timeout configuration failed")?;
            match socket.read(buffer) {
                Ok(0) => return Err("Synthetic request ended before complete"),
                Ok(count) if WallInstant::now() < deadline => return Ok(count),
                Ok(_) => return Err("Synthetic request deadline"),
                Err(error) if matches!(error.kind(), std::io::ErrorKind::WouldBlock |
                    std::io::ErrorKind::TimedOut | std::io::ErrorKind::Interrupted) => continue,
                Err(_) => return Err("Synthetic request read failed"),
            }
        }
    }
    fn read_header_line(socket: &mut TcpStream, total: &mut usize, maximum: usize,
        deadline: WallInstant) -> Result<String, &'static str> {
        let mut line = Vec::new();
        loop {
            if *total >= maximum { return Err("Synthetic request header limit"); }
            // One bounded byte; never read a whole untrusted line first.
            let mut byte = [0u8; 1];
            read_before(socket, &mut byte, deadline)?;
            *total += 1;
            line.push(byte[0]);
            if byte[0] == b'\n' {
                if !line.ends_with(b"\r\n") ||
                    line[..line.len()-2].iter().any(|b| (*b < 0x20 && *b != b'\t') || *b == 0x7f) {
                    return Err("Synthetic request malformed CRLF header line");
                }
                return String::from_utf8(line).map_err(|_| "Synthetic request invalid header UTF-8");
            }
        }
    }
    fn accept(listener: &TcpListener, method: &str, route: &str) -> (TcpStream, Value) {
        let deadline = WallInstant::now() + Duration::from_secs(12);
        let mut socket = loop {
            match listener.accept() {
                Ok((socket, addr)) => { assert!(addr.ip().is_loopback()); break socket; }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock && WallInstant::now() < deadline =>
                    thread::sleep(Duration::from_millis(10)),
                Err(e) => panic!("Synthetic llama accept failed: {e}"),
            }
        };
        socket.set_nonblocking(false).unwrap();
        socket.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
        let request_deadline = WallInstant::now() + Duration::from_secs(5);
        let mut total = 0usize;
        let line = read_header_line(&mut socket, &mut total, 8192, request_deadline).unwrap();
        assert_eq!(line, format!("{method} {route} HTTP/1.1\r\n"));
        let mut seen_auth = 0;
        let mut content_length = None;
        loop {
            let line = read_header_line(&mut socket, &mut total, 8192, request_deadline).unwrap();
            if line == "\r\n" { break; }
            let (name, value) = line.strip_suffix("\r\n").unwrap().split_once(':').expect("Synthetic header missing separator");
            assert!(!name.is_empty() && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-'));
            if name.eq_ignore_ascii_case("authorization") {
                // Synthetic marker only. Never print a header value.
                assert!(value.trim() == format!("Bearer {TOKEN}"));
                seen_auth += 1;
            }
            if name.eq_ignore_ascii_case("content-length") {
                assert!(content_length.is_none(), "Duplicate synthetic content length");
                let value = value.trim();
                assert!(!value.is_empty() && value.bytes().all(|b| b.is_ascii_digit()));
                content_length = Some(value.parse::<usize>().unwrap());
            }
            assert!(!name.eq_ignore_ascii_case("transfer-encoding"), "Unexpected chunked synthetic request");
        }
        assert_eq!(seen_auth, 1);
        let content_length = content_length.unwrap_or(0);
        assert!(content_length <= 16*1024);
        assert_eq!(content_length > 0, method == "POST");
        let mut bytes = vec![0;content_length];
        let mut offset = 0;
        while offset < bytes.len() {
            offset += read_before(&mut socket, &mut bytes[offset..], request_deadline).unwrap();
        }
        // The request is fully admitted; later deliberate response-stall
        // fixtures use their own bounded disconnect observation.
        socket.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        (socket, if bytes.is_empty() { Value::Null } else { serde_json::from_slice(&bytes).unwrap() })
    }
    #[test]
    fn synthetic_server_header_bound_crlf_and_absolute_deadline() {
        let pair = || {
            let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
            let client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
            let (server, _) = listener.accept().unwrap();
            (client, server)
        };
        let (mut client, mut server) = pair();
        client.write_all(&[b'x';65]).unwrap();
        let mut total = 0;
        assert_eq!(read_header_line(&mut server, &mut total, 64,
            WallInstant::now()+Duration::from_secs(2)), Err("Synthetic request header limit"));
        assert_eq!(total, 64);
        let (mut client, mut server) = pair();
        client.write_all(b"bad\n").unwrap();
        let mut total = 0;
        assert_eq!(read_header_line(&mut server, &mut total, 64,
            WallInstant::now()+Duration::from_secs(2)), Err("Synthetic request malformed CRLF header line"));
        let (mut client, mut server) = pair();
        client.set_write_timeout(Some(Duration::from_millis(100))).unwrap();
        client.write_all(b"x").unwrap();
        // Prove the initially buffered byte is readable independently of
        // the timed drip, rather than assuming the reader is scheduled early.
        let mut first_byte = [0u8; 1];
        assert_eq!(read_before(&mut server, &mut first_byte,
            WallInstant::now()+Duration::from_secs(5)), Ok(1));
        assert_eq!(first_byte, [b'x']);
        let (ready_tx, ready_rx) = std::sync::mpsc::channel();
        let (go_tx, go_rx) = std::sync::mpsc::channel();
        let writer = thread::spawn(move || {
            ready_tx.send(()).unwrap();
            if go_rx.recv_timeout(Duration::from_secs(5)).is_err() { return; }
            // Drip well inside the 250 ms per-read bound, for longer than
            // the absolute deadline, without reaching the 64-byte limit.
            for _ in 0..60 {
                thread::sleep(Duration::from_millis(50));
                if client.write_all(b"x").is_err() { break; }
            }
        });
        ready_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        let start = WallInstant::now();
        let deadline = start + Duration::from_secs(1);
        go_tx.send(()).unwrap();
        let mut total = 0;
        assert_eq!(read_header_line(&mut server, &mut total, 64, deadline), Err("Synthetic request deadline"));
        assert!(total < 64);
        assert!(start.elapsed() < Duration::from_secs(5));
        drop(server);
        writer.join().unwrap();
    }
    fn respond(mut socket: TcpStream, status: &str, content_type: &str, body: &[u8]) {
        write!(socket, "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len()).unwrap();
        socket.write_all(body).unwrap();
    }
    fn models(listener: &TcpListener) {
        let (socket, body) = accept(listener, "GET", "/v1/models");
        assert_eq!(body, Value::Null);
        respond(socket, "200 OK", "application/json", &serde_json::to_vec(&json!({"data":[{"id":ALIAS}]})).unwrap());
    }
    fn chat(listener: &TcpListener, expected: &Value) -> TcpStream {
        let (socket, body) = accept(listener, "POST", "/v1/chat/completions");
        assert_eq!(body["model"], ALIAS);
        assert_eq!(body["messages"], *expected);
        assert_eq!(body["stream"], true);
        assert_eq!(body["max_tokens"], 512);
        assert_eq!(body["cache_prompt"], false);
        assert_eq!(body["stream_options"]["include_usage"], false);
        assert!(body.get("tools").is_none());
        socket
    }

    #[test]
    fn synthetic_llama_shared_native_chat_reopens_two_independent_sessions() {
        // Model replies are authored synthetic protocol fixture bytes, NOT
        // semantic model evidence. The actual Chat request builder, owned
        // curl transport, tickets, commits and disk history are exercised.
        let root = Root::new();
        let path = root.history();
        let mut history = History::default();
        let en = create_session(&mut history).unwrap().id;
        let ar = create_session(&mut history).unwrap().id;
        save(&path, &history).unwrap();
        let listener = listener();
        let endpoint = FixtureEndpoint::new_fixture(&listener, ALIAS, &root.0, TOKEN).unwrap();
        let cases = [
            (en, "My box is green.", "green", json!([{"role":"user","content":"My box is green."}])),
            (ar, "صندوقي أحمر.", "أحمر", json!([{"role":"user","content":"صندوقي أحمر."}])),
            (en, "What color?", "green", json!([{"role":"user","content":"My box is green."},{"role":"assistant","content":"green"},{"role":"user","content":"What color?"}])),
            (ar, "ما اللون؟", "أحمر", json!([{"role":"user","content":"صندوقي أحمر."},{"role":"assistant","content":"أحمر"},{"role":"user","content":"ما اللون؟"}])),
        ];
        thread::scope(|scope| {
            let server = scope.spawn(|| {
                for (_, _, answer, messages) in &cases {
                    models(&listener);
                    respond(chat(&listener, messages), "200 OK", "text/event-stream", &normal(answer));
                }
            });
            // Recreate the actual ChatStore after the first two real
            // transport commits; no second synthetic history engine.
            for (index, batch) in cases.chunks(2).enumerate() {
                let store = ChatStore::default();
                let mut temp = store.0.lock().unwrap();
                let ctl = &store.1;
                for (id, input, answer, _) in batch {
                    let ticket = reserve(&mut temp, &path, ctl, *id, (*input).into(), ALIAS.into(), None).unwrap();
                    let mut preview = String::new();
                    let result = run_fixture(&mut temp, &path, ctl, ticket, &endpoint, Instant::now()+Duration::from_secs(10),
                        |delta| { preview.push_str(&delta); Ok(()) }).unwrap();
                    assert_eq!(preview, *answer);
                    assert_eq!(result.receipt.outcome, Outcome::Committed);
                    assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap(), result.receipt);
                    assert_eq!(result.session.messages.last().unwrap().content, *answer);
                    assert_eq!(result.session.last_omitted_pairs, 0);
                }
                let restored = load(&path).unwrap();
                assert!(restored.sessions.iter().all(|s| s.messages.len() == (index+1)*2));
            }
            server.join().unwrap();
        });
        let restored = load(&path).unwrap();
        assert_eq!(restored.sessions.len(), 2);
        assert_eq!(restored.sessions[0].messages.len(), 4);
        assert_eq!(restored.sessions[1].messages.len(), 4);
        assert_eq!(restored.sessions[0].messages[3].content, "green");
        assert_eq!(restored.sessions[1].messages[3].content, "أحمر");
    }

    #[test]
    fn synthetic_llama_cap_and_invalid_http_never_commit() {
        let root = Root::new(); let path = root.history();
        let mut history = History::default(); let id = create_session(&mut history).unwrap().id; save(&path, &history).unwrap();
        let before = fs::read(&path).unwrap();
        let listener = listener(); let endpoint = FixtureEndpoint::new_fixture(&listener, ALIAS, &root.0, TOKEN).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let temporary = temp.create().unwrap().id;
        for (target, status, media, bytes, expected) in [
            (id, "200 OK", "text/event-stream", length("partial"), Outcome::LengthLimited),
            (temporary, "200 OK", "text/event-stream", length(""), Outcome::LengthLimited),
            (id, "302 Found", "text/event-stream", normal("not committed"), Outcome::Failed),
            (id, "200 OK", "text/plain", normal("wrong MIME"), Outcome::Failed),
            (id, "200 OK", "text/event-stream", b"data: [DONE]\n\n".to_vec(), Outcome::Failed),
        ] {
            let ticket = reserve(&mut temp, &path, ctl, target, "question".into(), ALIAS.into(), None).unwrap();
            let mut preview = String::new();
            thread::scope(|scope| {
                let server = scope.spawn(|| {
                    models(&listener);
                    respond(chat(&listener, &json!([{"role":"user","content":"question"}])), status, media, &bytes);
                });
                let result = run_fixture(&mut temp, &path, ctl, ticket, &endpoint, Instant::now()+Duration::from_secs(10),
                    |delta| { preview.push_str(&delta); Ok(()) });
                assert!(result.is_err());
                let expected_error = if expected == Outcome::LengthLimited {
                    FIXTURE_LENGTH_LIMIT
                } else if status == "302 Found" || media == "text/plain" {
                    "Fixture llama transfer failed: Http."
                } else {
                    "Fixture llama transfer failed: Parser."
                };
                assert_eq!(result.err().unwrap(), expected_error);
                server.join().unwrap();
            });
            if expected == Outcome::LengthLimited { assert_eq!(preview, if target == id { "partial" } else { "" }); }
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, expected);
            assert_eq!(fs::read(&path).unwrap(), before);
            assert!(temp.find_mut(temporary).unwrap().session.messages.is_empty());
        }
    }

    #[test]
    fn synthetic_llama_auth_and_wrong_model_fail_before_chat() {
        let root = Root::new(); let path = root.history();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let before = fs::read(&path).unwrap();
        let listener = listener(); let endpoint = FixtureEndpoint::new_fixture(&listener, ALIAS, &root.0, TOKEN).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        for (status, body, expected_error) in [
            ("401 Unauthorized", json!({"error":"fixture denied"}), "Fixture llama transfer failed: Http."),
            ("200 OK", json!({"data":[{"id":"foreign"}]}), "Fixture model identity mismatch."),
        ] {
            let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), ALIAS.into(), None).unwrap();
            thread::scope(|scope| {
                let server = scope.spawn(|| {
                    let (socket, _) = accept(&listener, "GET", "/v1/models");
                    respond(socket, status, "application/json", &serde_json::to_vec(&body).unwrap());
                });
                let result = run_fixture(&mut temp, &path, ctl, ticket, &endpoint, Instant::now()+Duration::from_secs(10),
                    |_| panic!("Model gate must fail before Chat preview"));
                assert_eq!(result.err().expect("Model gate must reject"), expected_error);
                server.join().unwrap();
            });
            assert!(matches!(listener.accept(), Err(e) if e.kind()==std::io::ErrorKind::WouldBlock));
            assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
            assert_eq!(fs::read(&path).unwrap(), before);
        }
    }

    #[test]
    fn synthetic_llama_stop_and_invalidated_capability_preserve_actual_history() {
        let root = Root::new(); let path = root.history();
        let mut h = History::default(); let id = create_session(&mut h).unwrap().id; save(&path, &h).unwrap();
        let before = fs::read(&path).unwrap();
        let listener = listener(); let endpoint = FixtureEndpoint::new_fixture(&listener, ALIAS, &root.0, TOKEN).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), ALIAS.into(), None).unwrap();
        thread::scope(|scope| {
            let server = scope.spawn(|| {
                models(&listener);
                let mut socket = chat(&listener, &json!([{"role":"user","content":"question"}]));
                // Withhold terminal until client explicitly requests Stop and
                // reaps the exact transport process.
                socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n").unwrap();
                let data = sse(STREAM_ID, ALIAS, json!({"role":"assistant","content":"partial"}), Value::Null);
                write!(socket, "{:x}\r\n", data.len()).unwrap();
                socket.write_all(&data).unwrap(); socket.write_all(b"\r\n").unwrap();
                let mut one = [0u8;1];
                assert!(match socket.read(&mut one) {
                    Ok(0) => true,
                    Err(e) => matches!(e.kind(), std::io::ErrorKind::ConnectionReset | std::io::ErrorKind::ConnectionAborted),
                    _ => false,
                });
            });
            assert!(run_fixture(&mut temp, &path, ctl, ticket, &endpoint, Instant::now()+Duration::from_secs(10),
                |delta| {
                    assert_eq!(delta, "partial");
                    assert_eq!(cancel_request(ctl, ticket).unwrap(), StopResult::Accepted);
                    Ok(())
                }).is_err());
            server.join().unwrap();
        });
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Cancelled);
        assert_eq!(fs::read(&path).unwrap(), before);
        assert!(!ctl.slot.lock().unwrap().retained());
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), ALIAS.into(), None).unwrap();
        thread::scope(|scope| {
            let server = scope.spawn(|| {
                models(&listener);
                respond(chat(&listener, &json!([{"role":"user","content":"question"}])), "200 OK", "text/event-stream", &normal("not saved"));
            });
            assert!(run_fixture(&mut temp, &path, ctl, ticket, &endpoint, Instant::now()+Duration::from_secs(10),
                |_| { endpoint.invalidate(); Ok(()) }).is_err());
            server.join().unwrap();
        });
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
        assert_eq!(fs::read(&path).unwrap(), before);
        let next = reserve(&mut temp, &path, ctl, id, "question".into(), ALIAS.into(), None).unwrap();
        assert!(run_fixture(&mut temp, &path, ctl, next, &endpoint, Instant::now()+Duration::from_secs(10), |_| panic!("Invalid capability dispatched")).is_err());
        assert!(matches!(listener.accept(), Err(e) if e.kind()==std::io::ErrorKind::WouldBlock));
        assert_eq!(ctl.registry.last_receipt(next).unwrap().unwrap().outcome, Outcome::Failed);
    }
    #[test]
    fn synthetic_llama_stale_history_and_deadline_use_shared_commit_fence() {
        let root = Root::new(); let path = root.history();
        let mut history = History::default();
        let id = create_session(&mut history).unwrap().id;
        let other = create_session(&mut history).unwrap().id;
        save(&path, &history).unwrap();
        let listener = listener(); let endpoint = FixtureEndpoint::new_fixture(&listener, ALIAS, &root.0, TOKEN).unwrap();
        let store = ChatStore::default(); let mut temp = store.0.lock().unwrap(); let ctl = &store.1;
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), ALIAS.into(), None).unwrap();
        let mut competing_history = None;
        thread::scope(|scope| {
            let server = scope.spawn(|| {
                models(&listener);
                respond(chat(&listener, &json!([{"role":"user","content":"question"}])), "200 OK", "text/event-stream", &normal("candidate"));
            });
            let result = run_fixture(&mut temp, &path, ctl, ticket, &endpoint, Instant::now()+Duration::from_secs(10),
                |_| {
                    let _lock = history_write_lock(&path).unwrap();
                    let mut changed = load(&path).unwrap();
                    exchange(&mut changed, other, "fixture", "competing edit", |_| Ok("preserve".into())).unwrap();
                    save(&path, &changed).unwrap();
                    competing_history = Some(fs::read(&path).unwrap());
                    Ok(())
                });
            assert!(result.err().unwrap().contains("History changed"));
            server.join().unwrap();
        });
        let before = competing_history.unwrap();
        assert_eq!(fs::read(&path).unwrap(), before);
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
        let ticket = reserve(&mut temp, &path, ctl, id, "question".into(), ALIAS.into(), None).unwrap();
        let deadline = Instant::now()+Duration::from_secs(5);
        let mut callback_entered = false;
        thread::scope(|scope| {
            let server = scope.spawn(|| {
                models(&listener);
                respond(chat(&listener, &json!([{"role":"user","content":"question"}])), "200 OK", "text/event-stream", &normal("late"));
            });
            let result = run_fixture(&mut temp, &path, ctl, ticket, &endpoint, deadline,
                |_| {
                    callback_entered = true;
                    let now = Instant::now();
                    if now < deadline { thread::sleep(deadline-now+Duration::from_millis(20)); }
                    Ok(())
                });
            assert!(result.is_err());
            server.join().unwrap();
        });
        assert!(callback_entered, "Deadline fixture did not reach actual transport callback");
        assert_eq!(ctl.registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Failed);
        assert_eq!(fs::read(&path).unwrap(), before);
        assert!(load(&path).unwrap().sessions[0].messages.is_empty());
    }

    #[test]
    fn synthetic_header_cannot_be_used_for_existing_ollama_routes() {
        let root = Root::new();
        let listener = listener();
        let endpoint = FixtureEndpoint::new_fixture(&listener, ALIAS, &root.0, TOKEN).unwrap();
        let port = endpoint.check(ALIAS).unwrap();
        let mut slot = TransferSlot::default();
        let (_cancel, mut rx) = watch::channel(false);
        let result = tauri::async_runtime::block_on(transport::transfer_fixture_llama(
            &mut slot, Route::Tags, port, None, Instant::now()+Duration::from_secs(2),
            &mut rx, |_| panic!("Invalid route dispatched"), &endpoint.header));
        assert_eq!(result.pid, None);
        assert_eq!(result.result, Err(Failure::InvalidInput));
        let result = tauri::async_runtime::block_on(transport::transfer(
            &mut slot, Route::FixtureLlamaModels, port, None, Instant::now()+Duration::from_secs(2),
            &mut rx, |_| panic!("Missing header dispatched")));
        assert_eq!(result.pid, None);
        assert_eq!(result.result, Err(Failure::InvalidInput));
        assert!(matches!(listener.accept(), Err(e) if e.kind()==std::io::ErrorKind::WouldBlock));
    }

    #[cfg(all(windows,target_arch="x86_64"))]
    #[test]
    fn synthetic_probe_requires_complete_curl_and_exact_b13368_error_shape() {
        use ProbeState::*;
        let root=Root::new();
        let path=root.0.clone();
        // No automatic recursive Drop while an owned transfer might be
        // unreaped. Exact fixture cleanup only after all cases succeed.
        std::mem::forget(root);
        let listener=listener();
        let endpoint=FixtureEndpoint::new_fixture(&listener,ALIAS,&path,TOKEN).unwrap();
        let warm=br#"{"error":{"message":"Loading model","type":"unavailable_error","code":503}}"#;
        let denied=br#"{"error":{"message":"Invalid API Key","type":"authentication_error","code":401}}"#;
        // Complete JSON claiming 503/401 plus a truncated HTTP body is
        // specifically a nonzero curl exit, not a classified warmup/denial.
        let cases: &[(Route,&str,&[u8],usize,Option<ProbeState>,bool)] = &[
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",warm,0,Some(Warming),true),
            (Route::FixtureLlamaHealthProbe,"200 OK",br#"{"status":"ok"}"#,0,Some(Healthy),true),
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",b"",0,None,true),
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",b"{",0,None,true),
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",br#"{"error":{"message":"Loading model","type":"unavailable_error","code":503,"code":503}}"#,0,None,true),
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",br#"{"error":{"message":"no slot available","type":"unavailable_error","code":503}}"#,0,None,true),
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",&warm[..warm.len()-1],0,None,true),
            (Route::FixtureLlamaHealthProbe,"503 Service Unavailable",warm,1,None,false),
            (Route::FixtureLlamaHealthProbe,"500 Internal Server Error",warm,0,None,false),
            (Route::FixtureLlamaHealthProbe,"200 OK",br#"{"status":"ok","extra":true}"#,0,None,true),
            (Route::FixtureLlamaAuthProbe,"401 Unauthorized",denied,0,Some(AuthRejected),true),
            (Route::FixtureLlamaAuthProbe,"401 Unauthorized",b"",0,None,true),
            (Route::FixtureLlamaAuthProbe,"401 Unauthorized",br#"{"error":{"message":"Invalid API Key","type":"authentication_error","code":401,"code":401}}"#,0,None,true),
            (Route::FixtureLlamaAuthProbe,"401 Unauthorized",br#"{"error":{"message":"Unauthorized","type":"authentication_error","code":401}}"#,0,None,true),
            (Route::FixtureLlamaAuthProbe,"401 Unauthorized",&denied[..denied.len()-1],0,None,true),
            (Route::FixtureLlamaAuthProbe,"401 Unauthorized",denied,1,None,false),
            (Route::FixtureLlamaAuthProbe,"503 Service Unavailable",warm,0,None,false),
        ];
        let mut slot=TransferSlot::default();
        let (_cancel,mut rx)=watch::channel(false);
        for (route,status,body,extra,expected,complete) in cases {
            let mut bytes=Vec::new();
            let deadline=Instant::now()+Duration::from_secs(10);
            let path=if *route==Route::FixtureLlamaHealthProbe {"/health"} else {"/v1/models"};
            let report=thread::scope(|scope| {
                let peer=scope.spawn(|| {
                    let (mut socket,request)=accept(&listener,"GET",path);
                    assert_eq!(request,Value::Null);
                    write!(socket,"HTTP/1.1 {status}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",body.len()+extra).unwrap();
                    socket.write_all(body).unwrap();
                });
                let report=tauri::async_runtime::block_on(transport::transfer_fixture_llama(
                    &mut slot,*route,endpoint.check(ALIAS).unwrap(),None,deadline,&mut rx,
                    |chunk| {bytes.extend_from_slice(chunk); Ok(())},&endpoint.header));
                peer.join().unwrap();
                report
            });
            if slot.retained() || !report.reaped {
                // Preserve fixture data if curl cleanup is not verified.
                panic!("Synthetic probe owned transfer cleanup unverified");
            }
            assert!(report.pid.is_some(),"Synthetic probe transfer never launched");
            if *complete {
                assert_eq!(report.result,Ok(body.len()));
                assert!(report.http_status.is_some());
            } else {
                assert!(report.result.is_err());
                assert_eq!(report.http_status,None);
            }
            assert_eq!(classify_probe(*route,&report,&bytes,ALIAS,deadline).ok(),*expected,
                "Synthetic probe response classification mismatch");
        }
        // Deterministic Stop delivered in the synchronous validation
        // interval, immediately before the final spawn fence.
        let (cancel,mut rx)=watch::channel(false);
        let mut reached=false;
        let report=tauri::async_runtime::block_on(transport::transfer_fixture_llama_validation_hook(
            &mut slot,Route::FixtureLlamaHealthProbe,endpoint.check(ALIAS).unwrap(),None,
            Instant::now()+Duration::from_secs(10),&mut rx,
            |_|panic!("Cancelled pre-spawn probe dispatched"),&endpoint.header,||{
                reached=true;
                cancel.send(true).unwrap();
            }));
        assert!(reached);
        assert_eq!(report.pid,None);
        assert_eq!(report.http_status,None);
        assert_eq!(report.result,Err(Failure::Cancelled));
        assert!(!slot.retained());
        assert!(matches!(listener.accept(),Err(e) if e.kind()==std::io::ErrorKind::WouldBlock));
        // The same late admission fence rejects an expired deadline.
        let (_cancel,mut rx)=watch::channel(false);
        let deadline=Instant::now()+Duration::from_secs(2);
        let mut reached=false;
        let report=tauri::async_runtime::block_on(transport::transfer_fixture_llama_validation_hook(
            &mut slot,Route::FixtureLlamaHealthProbe,endpoint.check(ALIAS).unwrap(),None,deadline,&mut rx,
            |_|panic!("Expired pre-spawn probe dispatched"),&endpoint.header,||{
                reached=true;
                thread::sleep(deadline.saturating_duration_since(Instant::now())+Duration::from_millis(20));
            }));
        assert!(reached);
        assert_eq!(report.pid,None);
        assert_eq!(report.http_status,None);
        assert_eq!(report.result,Err(Failure::Deadline));
        assert!(!slot.retained());
        assert!(matches!(listener.accept(),Err(e) if e.kind()==std::io::ErrorKind::WouldBlock));
        drop(endpoint);
        fs::remove_dir_all(path).unwrap();
        println!("SILENTEXEC_NATIVE_REAL_PROBE_RESPONSE_REGRESSION_PASS");
    }

}
