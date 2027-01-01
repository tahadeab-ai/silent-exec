//! Private, pure Windows-x64 test-only b13368 native text protocol.
//! No socket, process, curl command, provider activation, renderer or
//! persistence. Synthetic evidence here is not actual transfer attestation.
//! Reuses the reviewed prior parser's bounded SSE state and strict duplicate
//! rejection, with fixed stable-model to private-alias mapping.
use crate::local_chat::{unique_json_object, remote_marker, MAX_CONTEXT, MAX_MESSAGES, MAX_TEXT};
use serde_json::{json, Value};
use tokio::time::Instant;
use super::Failure;
use super::super::parser;

const MAX_BODY: usize = 1024 * 1024;
const MAX_LINE: usize = 64 * 1024;
const MAX_FRAMES: usize = 2048;
const MAX_REQUEST: usize = 16 * 1024;
const MAX_PROBE: usize = 1024;
const MAX_MODELS: usize = 64 * 1024;
const INVALID: &str = "Invalid local llama.cpp stream.";
const INVALID_REQUEST: &str = "Invalid native Chat request.";
const INVALID_PROBE: &str = "Invalid native Chat probe.";
// Internal stable identity only, independent of runtime alias or file path.
// Model bytes/provenance are verified separately by native bundle admission.
const STABLE_MODEL: &str = "native-llama-qwen3.5-2b-q4_k_m";

fn valid_alias(alias: &str) -> bool {
    alias.strip_prefix("silentexec-ci-").is_some_and(|s|
        s.len()==32 && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)))
}

// This private mapping validates a protocol identity only. It does not own
// or authenticate a runtime. Later integration must obtain the alias from a
// sealed auth/owned-process capability, never caller or renderer strings.
struct NativeIdentity {
    alias: String,
}
impl NativeIdentity {
    fn new(alias: &str) -> Result<Self, &'static str> {
        if !valid_alias(alias) { return Err(INVALID_REQUEST); }
        Ok(Self { alias: alias.into() })
    }
    fn stable(&self) -> &'static str { STABLE_MODEL }
    fn wire_alias(&self) -> &str { &self.alias }
}

fn exact_fields(value: &Value, keys: &[&str]) -> bool {
    value.as_object().is_some_and(|obj| obj.len() == keys.len() &&
        keys.iter().all(|name| obj.contains_key(*name)))
}
fn bounded_metadata(value: Option<&Value>) -> bool {
    value.and_then(Value::as_str).is_some_and(|s|
        !s.is_empty() && s.len() <= 256 && !s.chars().any(char::is_control))
}
fn valid_timings(value: &Value) -> bool {
    // Exact primary b13368 server_slot_stats::to_json keys, only nonnegative
    // finite numbers. Optional draft counts are both present or both absent.
    // Telemetry is never emitted or used as proof of runtime capability.
    let Some(obj) = value.as_object() else { return false; };
    let required = ["cache_n","prompt_n","prompt_ms","prompt_per_token_ms","prompt_per_second",
        "predicted_n","predicted_ms","predicted_per_token_ms","predicted_per_second"];
    if !required.iter().all(|key| obj.contains_key(*key)) ||
        obj.keys().any(|key| !required.contains(&key.as_str()) &&
            !matches!(key.as_str(),"draft_n"|"draft_n_accepted")) ||
        obj.contains_key("draft_n") != obj.contains_key("draft_n_accepted") {
        return false;
    }
    for (key, number) in obj {
        if matches!(key.as_str(),"cache_n"|"prompt_n"|"predicted_n"|"draft_n"|"draft_n_accepted") {
            if number.as_u64().is_none() { return false; }
        } else if !number.as_f64().is_some_and(|n| n.is_finite() && n >= 0.0) { return false; }
    }
    match (obj.get("draft_n"), obj.get("draft_n_accepted")) {
        (Some(all),Some(accepted)) => match (all.as_u64(),accepted.as_u64()) {
            (Some(all),Some(accepted)) => accepted <= all,
            _ => false,
        },
        (None,None) => true,
        _ => false,
    }
}

// Only these protocol routes are represented, with no URL/path, network,
// arbitrary endpoint or HTTP redirect policy exposed here.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum NativeRoute { Health, Models, MissingAuth, WrongAuth, Chat }

struct TransferEvidence<'a> {
    route: NativeRoute,
    pid: Option<u32>,
    reaped: bool,
    exit_success: bool,
    body_eof: bool,
    stderr_eof: bool,
    cancelled: bool,
    result: Result<usize, Failure>,
    stderr: &'a [u8],
}

fn completed_status(evidence: &TransferEvidence<'_>, count: usize, deadline: Instant) -> Result<u16, &'static str> {
    if Instant::now() >= deadline || evidence.cancelled ||
        !evidence.pid.is_some_and(|pid| pid != 0) || !evidence.reaped ||
        !evidence.exit_success || !evidence.body_eof || !evidence.stderr_eof ||
        evidence.result != Ok(count) || evidence.stderr.len() > 128 {
        return Err(INVALID);
    }
    let (limit, media, allowed): (usize, &str, &[u16]) = match evidence.route {
        NativeRoute::Health => (MAX_PROBE, "application/json", &[200,503]),
        NativeRoute::MissingAuth | NativeRoute::WrongAuth => (MAX_PROBE, "application/json", &[401]),
        NativeRoute::Models => (MAX_MODELS, "application/json", &[200]),
        NativeRoute::Chat => (MAX_BODY, "text/event-stream", &[200]),
    };
    if count == 0 || count > limit { return Err(INVALID); }
    // Reviewed curl writes exactly code|media, independent of body bytes.
    // Match only these shapes, no redirect/generic 2xx, CRLF or extra field.
    let text = std::str::from_utf8(evidence.stderr).map_err(|_| INVALID)?;
    let status = allowed.iter().copied().find(|code|
        text.eq_ignore_ascii_case(&format!("{code}|{media}")) ||
        text.eq_ignore_ascii_case(&format!("{code}|{media}; charset=utf-8")))
        .ok_or(INVALID)?;
    if Instant::now() >= deadline { return Err(INVALID); }
    Ok(status)
}

// One SSE data line per event, terminated by a blank LF/CRLF line. Only the
// pinned text response subset is accepted. Reasoning stays out of previews.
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
            frame.get("created").and_then(Value::as_u64).is_none() ||
            !bounded_metadata(frame.get("system_fingerprint")) ||
            fields.get("timings").is_some_and(|v| !valid_timings(v)) {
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
        // Pinned final serializer emits a separate empty delta. Never accept
        // payload on the terminal event or anything after that event.
        if finish.is_some() && !delta.is_empty() { return Err(INVALID); }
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
    fn finish(self, evidence: &TransferEvidence<'_>, deadline: Instant) -> Result<String, &'static str> {
        // The parser cannot certify a response from a successful-looking
        // prefix. Pure synthetic tests provide observations; eventual caller
        // must derive these from the existing supervised native transport.
        if evidence.route != NativeRoute::Chat ||
            completed_status(evidence, self.wire_bytes, deadline)? != 200 { return Err(INVALID); }

        if self.failed || !self.done || !self.pending.is_empty() || self.event.is_some() ||
            !self.held_prefix.is_empty() { return Err(INVALID); }
        match self.terminal {
            Some(true) => Err(parser::LENGTH_LIMIT),
            Some(false) if !self.answer.trim().is_empty() => Ok(self.answer),
            _ => Err(INVALID),
        }
    }
}

// Exact pinned direct b13368 get_res_models/get_res_model_info shapes, with
// fixed text-only configuration and one exact alias. No remote marker, extra
// provider metadata, alternative model, arbitrary capability or URL.
fn exact_models(bytes: &[u8], identity: &NativeIdentity) -> Result<(), &'static str> {
    if bytes.is_empty() || bytes.len() > MAX_MODELS { return Err(INVALID_PROBE); }
    let data = unique_json_object(bytes).map_err(|_| INVALID_PROBE)?;
    if !exact_fields(&data, &["models","object","data"]) ||
        data.get("object").and_then(Value::as_str) != Some("list") || remote_marker(&data) {
        return Err(INVALID_PROBE);
    }
    let models = data.get("models").and_then(Value::as_array).filter(|v| v.len()==1).ok_or(INVALID_PROBE)?;
    let entries = data.get("data").and_then(Value::as_array).filter(|v| v.len()==1).ok_or(INVALID_PROBE)?;
    let alias = identity.wire_alias();
    // Exact documented dummy fields emitted by the pinned server; no use of
    // placeholder digest as proof of model bytes. Bundle admission is separate.
    let expected_model = json!({
        "name":alias,"model":alias,"modified_at":"","size":"","digest":"",
        "type":"model","description":"","tags":[""],"capabilities":["completion"],
        "parameters":"","details":{"parent_model":"","format":"gguf","family":"",
            "families":[""],"parameter_size":"","quantization_level":""}
    });
    if models[0] != expected_model { return Err(INVALID_PROBE); }
    let entry = &entries[0];
    if !exact_fields(entry,&["id","aliases","tags","object","architecture","created","owned_by","meta"]) ||
        entry.get("id").and_then(Value::as_str) != Some(alias) ||
        entry.get("aliases") != Some(&json!([alias])) ||
        entry.get("tags") != Some(&json!([])) ||
        entry.get("object").and_then(Value::as_str) != Some("model") ||
        entry.get("owned_by").and_then(Value::as_str) != Some("llamacpp") ||
        entry.get("created").and_then(Value::as_u64).is_none() ||
        entry.get("architecture") != Some(&json!({"input_modalities":["text"],"output_modalities":["text"]})) ||
        remote_marker(entry) {
        return Err(INVALID_PROBE);
    }
    let meta = entry.get("meta").ok_or(INVALID_PROBE)?;
    if !exact_fields(meta,&["vocab_type","n_vocab","n_ctx","n_ctx_train","n_embd","n_params","size","ftype"]) ||
        meta.get("vocab_type").and_then(Value::as_u64).is_none() ||
        meta.get("n_ctx").and_then(Value::as_u64) != Some(4096) ||
        !bounded_metadata(meta.get("ftype")) ||
        !["n_vocab","n_ctx_train","n_embd","n_params","size"].iter().all(|key|
            meta.get(*key).and_then(Value::as_u64).is_some_and(|n| n>0)) {
        return Err(INVALID_PROBE);
    }
    Ok(())
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ProbeState { Healthy, Warming, AuthRejected, ModelReady }

fn classify_probe(evidence: &TransferEvidence<'_>, bytes: &[u8],
    identity: &NativeIdentity, deadline: Instant) -> Result<ProbeState, &'static str> {
    let status = completed_status(evidence, bytes.len(), deadline).map_err(|_| INVALID_PROBE)?;
    let state = match (evidence.route,status) {
        (NativeRoute::Health,200) => {
            if unique_json_object(bytes).map_err(|_| INVALID_PROBE)? != json!({"status":"ok"}) {
                return Err(INVALID_PROBE);
            }
            ProbeState::Healthy
        }
        (NativeRoute::Health,503) => {
            if unique_json_object(bytes).map_err(|_| INVALID_PROBE)? !=
                json!({"error":{"message":"Loading model","type":"unavailable_error","code":503}}) {
                return Err(INVALID_PROBE);
            }
            ProbeState::Warming
        }
        (NativeRoute::MissingAuth | NativeRoute::WrongAuth,401) => {
            if unique_json_object(bytes).map_err(|_| INVALID_PROBE)? !=
                json!({"error":{"message":"Invalid API Key","type":"authentication_error","code":401}}) {
                return Err(INVALID_PROBE);
            }
            ProbeState::AuthRejected
        }
        (NativeRoute::Models,200) => {
            exact_models(bytes,identity)?;
            ProbeState::ModelReady
        }
        _ => return Err(INVALID_PROBE),
    };
    if Instant::now() >= deadline { return Err(INVALID_PROBE); }
    Ok(state)
}

fn encode_body(payload: Value, identity: &NativeIdentity) -> Result<Vec<u8>, &'static str> {
    // Only the exact existing shared Chat request structure is admitted, not
    // arbitrary provider parameters, tools, multimodal messages or URLs.
    if !exact_fields(&payload,&["model","messages","stream","options"]) ||
        payload.get("model").and_then(Value::as_str) != Some(identity.stable()) ||
        payload.get("stream").and_then(Value::as_bool) != Some(false) ||
        payload.get("options") != Some(&json!({"num_ctx":4096,"num_predict":512})) {
        return Err(INVALID_REQUEST);
    }
    let messages = payload.get("messages").and_then(Value::as_array)
        .filter(|v| !v.is_empty() && v.len() <= MAX_MESSAGES).ok_or(INVALID_REQUEST)?;
    let has_system = messages.first().and_then(|m| m.get("role")).and_then(Value::as_str)==Some("system");
    let start = if has_system { 1 } else { 0 };
    if messages.len() <= start || (messages.len()-start)%2 != 1 { return Err(INVALID_REQUEST); }
    let mut total = 0usize;
    for (index,message) in messages.iter().enumerate() {
        let role = if has_system && index==0 { "system" }
            else if (index-start)%2==0 { "user" } else { "assistant" };
        if !exact_fields(message,&["role","content"]) ||
            message.get("role").and_then(Value::as_str) != Some(role) {
            return Err(INVALID_REQUEST);
        }
        let content = message.get("content").and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty()).ok_or(INVALID_REQUEST)?;
        total = total.checked_add(content.len()).ok_or(INVALID_REQUEST)?;
        if total > MAX_CONTEXT { return Err(INVALID_REQUEST); }
    }
    let body = serde_json::to_vec(&json!({"model":identity.wire_alias(),"messages":messages,"stream":true,
        "max_tokens":512,"cache_prompt":false,"temperature":0.0,"seed":141,
        "stream_options":{"include_usage":false}})).map_err(|_| INVALID_REQUEST)?;
    if body.is_empty() || body.len() > MAX_REQUEST { return Err(INVALID_REQUEST); }
    Ok(body)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;
    const ALIAS: &str = "silentexec-ci-0123456789abcdef0123456789abcdef";
    const OTHER_ALIAS: &str = "silentexec-ci-1123456789abcdef0123456789abcdef";
    const STREAM_ID: &str = "fixture-native-stream-1";
    const SSE_OK: &[u8] = b"200|text/event-stream";
    const JSON_OK: &[u8] = b"200|application/json";
    fn identity() -> NativeIdentity { NativeIdentity::new(ALIAS).unwrap() }
    fn deadline() -> Instant { Instant::now()+Duration::from_secs(10) }
    fn evidence(route: NativeRoute, count: usize, status: &[u8]) -> TransferEvidence<'_> {
        TransferEvidence { route, pid:Some(1), reaped:true, exit_success:true,
            body_eof:true, stderr_eof:true, cancelled:false, result:Ok(count), stderr:status }
    }
    fn frame(id: &str, alias: &str, delta: Value, finish: Value) -> Value {
        json!({"id":id,"model":alias,"object":"chat.completion.chunk","created":1,
            "system_fingerprint":"fixture-build","choices":[{"index":0,"delta":delta,"finish_reason":finish}]})
    }
    fn event(frame: &Value) -> Vec<u8> { format!("data: {frame}\n\n").into_bytes() }
    fn sse(id: &str, alias: &str, delta: Value, finish: Value) -> Vec<u8> {
        event(&frame(id,alias,delta,finish))
    }
    fn with_terminal(text: &str, finish: &str) -> Vec<u8> {
        let mut bytes = sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":text}),Value::Null);
        bytes.extend(sse(STREAM_ID,ALIAS,json!({}),json!(finish)));
        bytes.extend_from_slice(b"data: [DONE]\n\n");
        bytes
    }
    fn finish(parser: SseAccumulator, bytes: &[u8]) -> Result<String,&'static str> {
        parser.finish(&evidence(NativeRoute::Chat,bytes.len(),SSE_OK),deadline())
    }
    fn timings() -> Value {
        json!({"cache_n":0,"prompt_n":12,"prompt_ms":2.0,
            "prompt_per_token_ms":0.1,"prompt_per_second":500.0,
            "predicted_n":5,"predicted_ms":10.0,"predicted_per_token_ms":2.0,
            "predicted_per_second":500.0})
    }
    fn model_list(alias: &str) -> Value {
        // Full reviewed pinned get_res_models schema; no abbreviated fixture
        // that could accidentally qualify a different local/remote provider.
        json!({
            "models":[{"name":alias,"model":alias,"modified_at":"","size":"","digest":"",
                "type":"model","description":"","tags":[""],"capabilities":["completion"],
                "parameters":"","details":{"parent_model":"","format":"gguf","family":"",
                    "families":[""],"parameter_size":"","quantization_level":""}}],
            "object":"list",
            "data":[{"id":alias,"aliases":[alias],"tags":[],"object":"model","owned_by":"llamacpp",
                "created":1,"architecture":{"input_modalities":["text"],"output_modalities":["text"]},
                "meta":{"vocab_type":2,"n_vocab":1234,"n_ctx":4096,"n_ctx_train":8192,
                    "n_embd":256,"n_params":123456,"size":12345,"ftype":"fixture-quantization"}}]
        })
    }
    fn classify(route: NativeRoute, body: &[u8], status: &[u8]) -> Result<ProbeState,&'static str> {
        classify_probe(&evidence(route,body.len(),status),body,&identity(),deadline())
    }

    #[test]
    fn native_protocol_stable_identity_and_exact_shared_body() {
        use crate::local_chat::{request, ChatSession, ChatMessage, Role};
        let session = ChatSession { id:1,title:"Synthetic".into(),
            messages:vec![ChatMessage { role:Role::User,content:"أهلاً".into() },
                ChatMessage { role:Role::Assistant,content:"Hello".into() }],
            last_omitted_pairs:0 };
        let (payload, omitted) = request(STABLE_MODEL,&session,"follow up").unwrap();
        assert_eq!(omitted,0);
        let id = identity();
        let other = NativeIdentity::new(OTHER_ALIAS).unwrap();
        let first = encode_body(payload.clone(),&id).unwrap();
        let second = encode_body(payload.clone(),&other).unwrap();
        let first = unique_json_object(&first).unwrap();
        let second = unique_json_object(&second).unwrap();
        assert_eq!(id.stable(),other.stable());
        assert_eq!(payload.get("model").and_then(Value::as_str),Some(STABLE_MODEL));
        assert_eq!(first,json!({"model":ALIAS,"messages":payload["messages"].clone(),
            "stream":true,"max_tokens":512,"cache_prompt":false,"temperature":0.0,
            "seed":141,"stream_options":{"include_usage":false}}));
        assert_eq!(second["model"],json!(OTHER_ALIAS));
        assert_eq!(second["messages"],payload["messages"]);
        for alias in ["", "fixture-llama-model", "silentexec-ci-0123456789ABCDEF0123456789abcdef",
            "silentexec-ci-0123456789abcdef", "http://127.0.0.1:1234"] {
            assert!(NativeIdentity::new(alias).is_err());
        }
        let mut system = payload.clone();
        system["messages"].as_array_mut().unwrap().insert(0,json!({"role":"system","content":"Synthetic document evidence"}));
        assert!(encode_body(system.clone(),&id).is_ok());
        let mut bads = Vec::new();
        for (field,value) in [("model",json!(ALIAS)),("stream",json!(true)),
            ("options",json!({"num_ctx":4096,"num_predict":513})),
            ("options",json!({"num_ctx":4096,"num_predict":512,"tools":[] })),("tools",json!([])),
            ("base_url",json!("https://invalid.example"))] {
            let mut bad = payload.clone();
            bad[field]=value;
            bads.push(bad);
        }
        for messages in [
            json!([{"role":"assistant","content":"not user"}]),
            json!([{"role":"user","content":"ok"},{"role":"system","content":"late"}]),
            json!([{"role":"user","content":"ok","url":"https://invalid.example"}]),
            json!([{"role":"user","content":[{"type":"image_url"}]}]),
            json!([{"role":"user","content":" "}]),
            json!([{"role":"user","content":"x".repeat(MAX_CONTEXT+1)}]),
            json!([{"role":"user","content":"ok"},{"role":"assistant","content":"unpaired"}]),
        ] {
            let mut bad = payload.clone();
            bad["messages"]=messages;
            bads.push(bad);
        }
        for bad in bads { assert_eq!(encode_body(bad,&id).err(),Some(INVALID_REQUEST)); }
        let over_messages: Vec<Value> = (0..MAX_MESSAGES+1).map(|i|
            json!({"role":if i%2==0 {"user"} else {"assistant"},"content":"x"})).collect();
        let mut bad = payload.clone();
        bad["messages"] = json!(over_messages);
        assert_eq!(encode_body(bad,&id).err(),Some(INVALID_REQUEST));
    }

    #[test]
    fn native_protocol_fragmented_sse_reasoning_and_exact_eof() {
        let mut bytes = sse(STREAM_ID,ALIAS,json!({"role":"assistant","reasoning_content":"hidden"}),Value::Null);
        bytes.extend(sse(STREAM_ID,ALIAS,json!({"content":"أهلاً"}),Value::Null));
        bytes.extend(sse(STREAM_ID,ALIAS,json!({"content":" world"}),Value::Null));
        let mut terminal = frame(STREAM_ID,ALIAS,json!({}),json!("stop"));
        terminal["timings"] = timings();
        bytes.extend(event(&terminal));
        bytes.extend_from_slice(b"data: [DONE]\n\n");
        let mut parser = SseAccumulator::new(identity().wire_alias()).unwrap();
        let mut preview = String::new();
        for chunk in bytes.chunks(1) { preview.push_str(&parser.push(chunk).unwrap()); }
        assert_eq!(preview,"أهلاً world");
        assert_eq!(finish(parser,&bytes).unwrap(),preview);
        let crlf = String::from_utf8(bytes).unwrap().replace('\n',"\r\n");
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert_eq!(parser.push(crlf.as_bytes()).unwrap(),preview);
        assert_eq!(finish(parser,crlf.as_bytes()).unwrap(),preview);

        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        let first = sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"safe <th"}),Value::Null);
        let second = sse(STREAM_ID,ALIAS,json!({"content":"ink>hidden"}),Value::Null);
        assert_eq!(parser.push(&first).unwrap(),"safe ");
        assert!(parser.push(&second).is_err());
        let mut complete = first;
        complete.extend(second);
        assert_eq!(finish(parser,&complete),Err(INVALID));

        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        let first = sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"2 <"}),Value::Null);
        let second = sse(STREAM_ID,ALIAS,json!({"content":" 3"}),Value::Null);
        let terminal = sse(STREAM_ID,ALIAS,json!({}),json!("stop"));
        assert_eq!(parser.push(&first).unwrap(),"2 ");
        assert_eq!(parser.push(&second).unwrap(),"< 3");
        parser.push(&terminal).unwrap();
        parser.push(b"data: [DONE]\n\n").unwrap();
        let mut bytes = first; bytes.extend(second); bytes.extend(terminal); bytes.extend_from_slice(b"data: [DONE]\n\n");
        assert_eq!(finish(parser,&bytes).unwrap(),"2 < 3");
    }

    #[test]
    fn native_protocol_invalid_sse_duplicate_tools_terminal_and_bounds_fail_closed() {
        let mut invalid = vec![
            sse(STREAM_ID,OTHER_ALIAS,json!({"role":"assistant","content":"x"}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"content":"x"}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"role":"user","content":"x"}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"role":"assistant","tool_calls":[{}],"content":"x"}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"role":"assistant","function_call":{}}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"x"}),json!("tool_calls")),
            sse(STREAM_ID,ALIAS,json!({"role":"assistant","reasoning_content":{}}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"x","url":"foreign"}),Value::Null),
            sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"terminal"}),json!("stop")),
            b"data: [DONE]\n\n".to_vec(), b"event: message\n\n".to_vec(), b"data: {}\ndata: {}\n\n".to_vec(),
            b"data: \xff\n\n".to_vec(),
            format!("data: {{\"id\":\"{STREAM_ID}\",\"model\":\"foreign\",\"model\":\"{ALIAS}\",\"object\":\"chat.completion.chunk\",\"choices\":[]}}\n\n").into_bytes(),
            format!("data: {{\"id\":\"{STREAM_ID}\",\"model\":\"{ALIAS}\",\"object\":\"chat.completion.chunk\",\"created\":1,\"system_fingerprint\":\"fixture\",\"choices\":[{{\"index\":0,\"delta\":{{\"role\":\"assistant\",\"content\":\"x\",\"content\":\"y\"}},\"finish_reason\":null}}]}}\n\n").into_bytes(),
        ];
        for (field,value) in [("remote_host",json!("foreign")),("unexpected",json!(true)),
            ("created",Value::Null),("system_fingerprint",json!("line\nbreak")),
            ("timings",json!({"prompt_n":1,"remote_host":"foreign"}))] {
            let mut bad = frame(STREAM_ID,ALIAS,json!({"role":"assistant","content":"ok"}),Value::Null);
            bad[field]=value;
            invalid.push(event(&bad));
        }
        let mut bad = frame(STREAM_ID,ALIAS,json!({"role":"assistant","content":"ok"}),Value::Null);
        bad["choices"][0]["unexpected"]=json!(true); invalid.push(event(&bad));
        let mut bad = frame(STREAM_ID,ALIAS,json!({"role":"assistant","content":"ok"}),Value::Null);
        bad["choices"][0]["logprobs"]=json!({}); invalid.push(event(&bad));
        let mut bad = frame(STREAM_ID,ALIAS,json!({"role":"assistant","content":"ok"}),Value::Null);
        bad["timings"]=timings(); bad["timings"]["unknown"]=json!(1); invalid.push(event(&bad));
        for input in invalid {
            let mut parser = SseAccumulator::new(ALIAS).unwrap();
            assert!(parser.push(&input).is_err());
            assert_eq!(finish(parser,&input),Err(INVALID));
        }
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"ok"}),Value::Null)).unwrap();
        assert!(parser.push(&sse("foreign-stream",ALIAS,json!({"content":"foreign"}),Value::Null)).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&sse(STREAM_ID,ALIAS,json!({"role":"assistant","content":"ok"}),Value::Null)).unwrap();
        let terminal = sse(STREAM_ID,ALIAS,json!({}),json!("stop"));
        parser.push(&terminal).unwrap();
        assert!(parser.push(&terminal).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert!(parser.push(&vec![b'x';MAX_LINE+1]).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert!(parser.push(&vec![b'x';MAX_BODY+1]).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        assert!(parser.push(&with_terminal(&"x".repeat(MAX_TEXT+1),"stop")).is_err());
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&sse(STREAM_ID,ALIAS,json!({"role":"assistant"}),Value::Null)).unwrap();
        let empty = sse(STREAM_ID,ALIAS,json!({}),Value::Null);
        for _ in 1..MAX_FRAMES { parser.push(&empty).unwrap(); }
        assert!(parser.push(&empty).is_err());
    }

    #[test]
    fn native_protocol_transport_evidence_length_cap_and_prefix_never_validated() {
        for text in ["partial",""," "] {
            let bytes = with_terminal(text,"length");
            let mut parser = SseAccumulator::new(ALIAS).unwrap();
            assert_eq!(parser.push(&bytes).unwrap(),text);
            assert_eq!(finish(parser,&bytes),Err(parser::LENGTH_LIMIT));
        }
        let blank = with_terminal(" ","stop");
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&blank).unwrap();
        assert_eq!(finish(parser,&blank),Err(INVALID));
        let mut truncated = with_terminal("partial","stop");
        truncated.truncate(truncated.len()-1);
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&truncated).unwrap();
        assert_eq!(finish(parser,&truncated),Err(INVALID));
        let bytes = with_terminal("ok","stop");
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&bytes).unwrap();
        assert!(parser.push(b"extra").is_err());
        assert_eq!(finish(parser,&bytes),Err(INVALID));
        for index in 0..13 {
            let mut e = evidence(NativeRoute::Chat,bytes.len(),SSE_OK);
            match index {
                0 => e.pid=None, 1 => e.pid=Some(0), 2 => e.reaped=false,
                3 => e.exit_success=false, 4 => e.body_eof=false, 5 => e.stderr_eof=false,
                6 => e.cancelled=true, 7 => e.result=Err(Failure::Cleanup),
                8 => e.result=Ok(bytes.len()+1), 9 => e.stderr=b"302|text/event-stream",
                10 => e.stderr=JSON_OK, 11 => e.route=NativeRoute::Health,
                12 => e.stderr=b"200|text/event-stream\r\n", _=>unreachable!(),
            }
            let mut parser = SseAccumulator::new(ALIAS).unwrap();
            parser.push(&bytes).unwrap();
            assert_eq!(parser.finish(&e,deadline()),Err(INVALID));
        }
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&bytes).unwrap();
        assert_eq!(parser.finish(&evidence(NativeRoute::Chat,bytes.len(),SSE_OK),Instant::now()),Err(INVALID));
        let bytes = with_terminal("partial","length");
        let mut parser = SseAccumulator::new(ALIAS).unwrap();
        parser.push(&bytes).unwrap();
        let mut e = evidence(NativeRoute::Chat,bytes.len(),SSE_OK);
        e.reaped=false;
        assert_eq!(parser.finish(&e,deadline()),Err(INVALID));
    }

    #[test]
    fn native_protocol_probe_exact_b13368_models_status_and_metadata() {
        let healthy = br#"{"status":"ok"}"#;
        let warming = br#"{"error":{"message":"Loading model","type":"unavailable_error","code":503}}"#;
        let denied = br#"{"error":{"message":"Invalid API Key","type":"authentication_error","code":401}}"#;
        assert_eq!(classify(NativeRoute::Health,healthy,JSON_OK),Ok(ProbeState::Healthy));
        assert_eq!(classify(NativeRoute::Health,warming,b"503|APPLICATION/JSON; charset=utf-8"),Ok(ProbeState::Warming));
        for route in [NativeRoute::MissingAuth,NativeRoute::WrongAuth] {
            assert_eq!(classify(route,denied,b"401|application/json"),Ok(ProbeState::AuthRejected));
        }
        let model = model_list(ALIAS);
        let bytes = serde_json::to_vec(&model).unwrap();
        assert_eq!(classify(NativeRoute::Models,&bytes,JSON_OK),Ok(ProbeState::ModelReady));
        for (route,body,status) in [
            (NativeRoute::Health,healthy.as_slice(),b"302|application/json".as_slice()),
            (NativeRoute::Health,warming.as_slice(),JSON_OK),
            (NativeRoute::Health,br#"{"status":"ok","status":"ok"}"#.as_slice(),JSON_OK),
            (NativeRoute::Health,br#"{"status":"ok","extra":true}"#.as_slice(),JSON_OK),
            (NativeRoute::Health,br#"{"error":{"message":"no slot available","type":"unavailable_error","code":503}}"#.as_slice(),b"503|application/json".as_slice()),
            (NativeRoute::Health,&warming[..warming.len()-1],b"503|application/json".as_slice()),
            (NativeRoute::MissingAuth,denied.as_slice(),b"403|application/json".as_slice()),
            (NativeRoute::WrongAuth,denied.as_slice(),b"503|application/json".as_slice()),
            (NativeRoute::WrongAuth,br#"{"error":{"message":"Invalid API Key","type":"authentication_error","code":401,"code":401}}"#.as_slice(),b"401|application/json".as_slice()),
        ] { assert_eq!(classify(route,body,status),Err(INVALID_PROBE)); }
        for mutation in 0..9 {
            let mut bad = model.clone();
            match mutation {
                0 => bad["data"]=json!([]), 1 => bad["data"][0]["id"]=json!(OTHER_ALIAS),
                2 => bad["data"][0]["aliases"]=json!([ALIAS,OTHER_ALIAS]),
                3 => bad["models"][0]["name"]=json!(OTHER_ALIAS),
                4 => bad["models"][0]["capabilities"]=json!(["completion","multimodal"]),
                5 => bad["data"][0]["architecture"]["input_modalities"]=json!(["text","image"]),
                6 => bad["data"][0]["meta"]["remote_host"]=json!("foreign"),
                7 => bad["data"][0]["meta"]["n_ctx"]=json!(8192),
                8 => bad["unknown"]=json!(true), _=>unreachable!(),
            }
            let body = serde_json::to_vec(&bad).unwrap();
            assert_eq!(classify(NativeRoute::Models,&body,JSON_OK),Err(INVALID_PROBE));
        }
        let model_text = String::from_utf8(bytes.clone()).unwrap();
        let inner = model_text.strip_prefix('{').unwrap().strip_suffix('}').unwrap();
        let duplicate = format!("{{\"data\":[],{inner}}}");
        assert!(serde_json::from_str::<Value>(&duplicate).is_ok());
        assert_eq!(classify(NativeRoute::Models,duplicate.as_bytes(),JSON_OK),Err(INVALID_PROBE));
        let oversized = vec![b'x';MAX_MODELS+1];
        assert_eq!(classify(NativeRoute::Models,&oversized,JSON_OK),Err(INVALID_PROBE));
        let mut e = evidence(NativeRoute::Health,warming.len(),b"503|application/json");
        e.exit_success=false;
        assert_eq!(classify_probe(&e,warming,&identity(),deadline()),Err(INVALID_PROBE));
        e.exit_success=true; e.body_eof=false;
        assert_eq!(classify_probe(&e,warming,&identity(),deadline()),Err(INVALID_PROBE));
        e.body_eof=true; e.result=Ok(warming.len()-1);
        assert_eq!(classify_probe(&e,warming,&identity(),deadline()),Err(INVALID_PROBE));
        e.result=Ok(warming.len()); e.cancelled=true;
        assert_eq!(classify_probe(&e,warming,&identity(),deadline()),Err(INVALID_PROBE));
    }
}
