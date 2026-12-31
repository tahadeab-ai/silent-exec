//! Local-only text chat. It does not use the agent executor or cloud providers.
#[path = "local_chat_live.rs"] pub(crate) mod live;
use serde::{Deserialize, Serialize};
use crate::local_chat_attachment::{AttachmentMetadata, AttachmentPrompt, AttachmentRef, AttachmentSet, validate_history_evidence};
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    process::Stdio,
    sync::Mutex,
};

const ENDPOINT: &str = "http://127.0.0.1:11434/api/chat";
const TAGS_ENDPOINT: &str = "http://127.0.0.1:11434/api/tags";
const SHOW_ENDPOINT: &str = "http://127.0.0.1:11434/api/show";
const MAX_INPUT: usize = 2_048;
const MAX_TEXT: usize = 8_192;
// Use a conservative UTF-8 byte budget plus bounded message count for 4K context.
// This is a budget, not an exact model-token count.
const MAX_CONTEXT: usize = 3_072;
const MAX_MESSAGES: usize = 24;
const MAX_FILE: u64 = 8 * 1024 * 1024;
const MAX_RESPONSE: usize = 1024 * 1024;
const MAX_SESSIONS: usize = 100;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
enum Role {
    User,
    Assistant,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct ChatMessage {
    role: Role,
    content: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct ChatSession {
    id: u64,
    title: String,
    messages: Vec<ChatMessage>,
    #[serde(default)]
    last_omitted_pairs: usize,
}

#[derive(Default, Serialize, Deserialize)]
struct History {
    next_id: u64,
    sessions: Vec<ChatSession>,
}

/// The renderer never receives paths, provider credentials or arbitrary network access.
// Temporary chats use an independent ID namespace within JS safe integers and
// are never passed to the existing disk history writer.
const TEMP_ID_BASE: u64 = 1 << 52;
const MAX_TEMP_SESSIONS: usize = 8;
const MAX_TEMP_TURNS: usize = 100;
#[derive(Default)]
pub struct ChatStore(Mutex<TemporaryChats>, live::StreamControl);
#[derive(Default)]
struct TemporaryChats {
    entries: Vec<TemporaryChat>,
    next_id: u64,
}
#[derive(Clone)]
struct TemporaryChat {
    session: ChatSession,
    evidence: AttachmentSet,
    last_attachment: Option<AttachmentReceipt>,
}
#[derive(Clone, Serialize)]
struct AttachmentReceipt {
    reference: AttachmentRef,
    included_text_bytes: usize,
    source_text_bytes: usize,
}
/// Explicit IPC projection: no private AttachmentSet or raw selected bytes.
#[derive(Serialize)]
pub struct ChatSessionDto {
    id: u64,
    title: String,
    messages: Vec<ChatMessage>,
    last_omitted_pairs: usize,
    temporary: bool,
    attachments: Vec<AttachmentMetadata>,
    last_attachment: Option<AttachmentReceipt>,
}
fn session_dto(session: &ChatSession, temp: Option<&TemporaryChat>) -> Result<ChatSessionDto, String> {
    Ok(ChatSessionDto {
        id: session.id,
        title: session.title.clone(),
        messages: session.messages.clone(),
        last_omitted_pairs: session.last_omitted_pairs,
        temporary: temp.is_some(),
        attachments: temp.map(|t| t.evidence.metadata(session.id)).transpose()?.unwrap_or_default(),
        last_attachment: temp.and_then(|t| t.last_attachment.clone()),
    })
}
impl TemporaryChats {
    fn create(&mut self) -> Result<ChatSessionDto, String> {
        if self.entries.len() >= MAX_TEMP_SESSIONS {
            return Err("Temporary conversation limit reached (8). Close a conversation or restart the app.".into());
        }
        // The renderer cannot retain a temporary conversation through process exit.
        // IDs are never reused within this process.
        let id = TEMP_ID_BASE.checked_add(self.next_id).filter(|id| *id < (1 << 53))
            .ok_or("Temporary conversation ID exhausted.")?;
        self.next_id += 1;
        let session = ChatSession {id, title: String::new(), messages: vec![], last_omitted_pairs: 0};
        let entry = TemporaryChat {session, evidence: AttachmentSet::new(id)?, last_attachment: None};
        self.entries.push(entry);
        let entry = self.entries.last().unwrap();
        session_dto(&entry.session, Some(entry))
    }
    fn find_mut(&mut self, id: u64) -> Result<&mut TemporaryChat, String> {
        self.entries.iter_mut().find(|entry| entry.session.id == id)
            .ok_or_else(|| "Temporary conversation not found.".into())
    }
    fn add(&mut self, id: u64, basename: &str, bytes: &[u8]) -> Result<ChatSessionDto, String> {
        let entry = self.find_mut(id)?;
        let mut candidate = entry.evidence.clone();
        candidate.insert(id, basename, bytes)?;
        validate_history_evidence(self.entries.iter().map(|item| {
            (item.session.id, if item.session.id == id { &candidate } else { &item.evidence })
        }))?;
        let entry = self.find_mut(id)?;
        entry.evidence = candidate;
        session_dto(&entry.session, Some(entry))
    }
    fn remove(&mut self, id: u64, reference: AttachmentRef) -> Result<ChatSessionDto, String> {
        let entry = self.find_mut(id)?;
        entry.evidence.remove(id, reference)?;
        session_dto(&entry.session, Some(entry))
    }
    fn close(&mut self, id: u64) -> Result<(), String> {
        let index = self.entries.iter().position(|entry| entry.session.id == id)
            .ok_or("Temporary conversation not found.")?;
        self.entries.remove(index);
        Ok(())
    }
    fn send<F>(&mut self, id: u64, model: &str, input: &str, reference: Option<AttachmentRef>, generate: F)
        -> Result<ChatSessionDto, String>
    where F: FnOnce(&Value) -> Result<String, String> {
        let entry = self.find_mut(id)?;
        if entry.session.messages.len() / 2 >= MAX_TEMP_TURNS {
            return Err("Temporary conversation turn limit reached (100).".into());
        }
        let attachment = reference.map(|r| entry.evidence.prepare_prompt(id, r, input, MAX_CONTEXT)).transpose()?;
        let (payload, omitted_pairs) = request_with_attachment(model, &entry.session, input, attachment.as_ref())?;
        let answer = generate(&payload)?;
        // Do not persist even assistant replies: they can quote file content.
        record_exchange(&mut entry.session, input, answer, omitted_pairs);
        entry.last_attachment = attachment.map(|p| AttachmentReceipt {
            reference: p.reference(), included_text_bytes: p.included_text_bytes(), source_text_bytes: p.source_text_bytes(),
        });
        session_dto(&entry.session, Some(entry))
    }
}

fn history_path() -> PathBuf {
    silent_exec_pc::AppConfig::default_config_dir().join("local-chat-history.json")
}

fn load(path: &Path) -> Result<History, String> {
    let file = match fs::File::open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(History::default()),
        Err(_) => return Err("Could not open local chat history.".into()),
    };
    let mut bytes = Vec::new();
    file.take(MAX_FILE + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "Could not read local chat history.")?;
    if bytes.len() as u64 > MAX_FILE {
        return Err("Local chat history exceeds the supported size.".into());
    }
    let history: History = serde_json::from_slice(&bytes).map_err(|_| "Local chat history is invalid; it has not been reset.")?;
    if history.next_id >= TEMP_ID_BASE || history.sessions.iter().any(|s| s.id >= TEMP_ID_BASE) {
        return Err("Local chat history contains an invalid conversation ID; it has not been reset.".into());
    }
    Ok(history)
}

fn save(path: &Path, history: &History) -> Result<(), String> {
    let bytes = serde_json::to_vec(history).map_err(|_| "Could not serialize chat history.")?;
    if bytes.len() as u64 > MAX_FILE {
        return Err("Local chat history exceeds the supported size.".into());
    }
    let parent = path.parent().ok_or("Invalid chat history location.")?;
    fs::create_dir_all(parent).map_err(|_| "Could not create local chat history directory.")?;
    // Never truncate the existing history. Unique temporary files survive crashes
    // without preventing future saves. The app data directory is user-scoped.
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
            Ok(file) => { tmp = Some((candidate, file)); break; }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return Err("Could not create temporary chat history.".into()),
        }
    }
    let (tmp_path, mut file) = tmp.ok_or("Could not create temporary chat history.")?;
    let result = file.write_all(&bytes).and_then(|_| file.sync_all());
    drop(file);
    if result.is_err() || fs::rename(&tmp_path, path).is_err() {
        let _ = fs::remove_file(&tmp_path);
        return Err("Could not save local chat history; the previous history was preserved.".into());
    }
    Ok(())
}

fn create_session(history: &mut History) -> Result<ChatSession, String> {
    if history.sessions.len() >= MAX_SESSIONS {
        return Err("The local conversation limit has been reached.".into());
    }
    history.next_id = history.next_id.checked_add(1).filter(|id| *id < TEMP_ID_BASE).ok_or("Conversation ID exhausted.")?;
    let session = ChatSession { id: history.next_id, title: String::new(), messages: vec![], last_omitted_pairs: 0 };
    history.sessions.push(session.clone());
    Ok(session)
}

fn request(model: &str, session: &ChatSession, input: &str) -> Result<(Value, usize), String> {
    request_with_attachment(model, session, input, None)
}

fn request_with_attachment(model: &str, session: &ChatSession, input: &str, attachment: Option<&AttachmentPrompt>) -> Result<(Value, usize), String> {
    if model.trim().is_empty() || model.len() > 256 {
        return Err("Select an installed local Ollama model first.".into());
    }
    if input.trim().is_empty() || input.len() > MAX_INPUT {
        return Err("Enter a non-empty message of at most 2 KiB.".into());
    }
    // Keep the entire durable history; only select the newest contiguous suffix
    // of complete user/assistant exchanges for model input. Never cut UTF-8,
    // orphan an assistant turn, or silently skip an intervening exchange.
    if session.messages.len() % 2 != 0 || session.messages.chunks_exact(2).any(|pair| {
        pair[0].role != Role::User || pair[1].role != Role::Assistant
    }) {
        return Err("Local conversation has invalid turn ordering; it was not modified.".into());
    }
    let mut total = attachment.map_or(input.len(), AttachmentPrompt::content_bytes);
    let mut selected_messages = if attachment.is_some() { 2 } else { 1 };
    let mut start = session.messages.len();
    for pair in session.messages.chunks_exact(2).rev() {
        let pair_size = pair[0].content.len().saturating_add(pair[1].content.len());
        if total.saturating_add(pair_size) > MAX_CONTEXT || selected_messages + 2 > MAX_MESSAGES {
            break;
        }
        total += pair_size;
        selected_messages += 2;
        start -= 2;
    }
    let omitted_pairs = start / 2;
    let mut messages = Vec::new();
    if let Some(attachment) = attachment {
        messages.push(json!({"role":"system", "content":attachment.system_content()}));
    }
    messages.extend(session.messages[start..].iter().map(|m| json!(m)));
    messages.push(json!({"role":"user", "content": attachment.map_or(input, AttachmentPrompt::user_content)}));
    Ok((json!({
        "model": model,
        "messages": messages,
        "stream": false,
        "options": { "num_ctx": 4096, "num_predict": 512 }
    }), omitted_pairs))
}

// serde_json::Value normally uses last-key-wins. For untrusted local
// metadata/legacy replies, reject duplicate fields at every object level
// before evaluating any remote routing, model identity or capability marker.
struct UniqueJson(Value);
impl<'de> Deserialize<'de> for UniqueJson {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        struct UniqueVisitor;
        impl<'de> serde::de::Visitor<'de> for UniqueVisitor {
            type Value = UniqueJson;
            fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("JSON with unique object keys")
            }
            fn visit_bool<E: serde::de::Error>(self, v: bool) -> Result<UniqueJson, E> { Ok(UniqueJson(Value::Bool(v))) }
            fn visit_i64<E: serde::de::Error>(self, v: i64) -> Result<UniqueJson, E> { Ok(UniqueJson(Value::from(v))) }
            fn visit_u64<E: serde::de::Error>(self, v: u64) -> Result<UniqueJson, E> { Ok(UniqueJson(Value::from(v))) }
            fn visit_f64<E: serde::de::Error>(self, v: f64) -> Result<UniqueJson, E> {
                serde_json::Number::from_f64(v).map(|n| UniqueJson(Value::Number(n))).ok_or_else(|| E::custom("invalid number"))
            }
            fn visit_str<E: serde::de::Error>(self, v: &str) -> Result<UniqueJson, E> { Ok(UniqueJson(Value::String(v.to_owned()))) }
            fn visit_string<E: serde::de::Error>(self, v: String) -> Result<UniqueJson, E> { Ok(UniqueJson(Value::String(v))) }
            fn visit_unit<E: serde::de::Error>(self) -> Result<UniqueJson, E> { Ok(UniqueJson(Value::Null)) }
            fn visit_seq<A: serde::de::SeqAccess<'de>>(self, mut seq: A) -> Result<UniqueJson, A::Error> {
                let mut values = Vec::new();
                while let Some(UniqueJson(value)) = seq.next_element::<UniqueJson>()? { values.push(value); }
                Ok(UniqueJson(Value::Array(values)))
            }
            fn visit_map<A: serde::de::MapAccess<'de>>(self, mut map: A) -> Result<UniqueJson, A::Error> {
                let mut values = serde_json::Map::new();
                while let Some(key) = map.next_key::<String>()? {
                    if values.contains_key(&key) { return Err(serde::de::Error::custom("duplicate JSON key")); }
                    let UniqueJson(value) = map.next_value::<UniqueJson>()?;
                    values.insert(key, value);
                }
                Ok(UniqueJson(Value::Object(values)))
            }
        }
        d.deserialize_any(UniqueVisitor)
    }
}
fn unique_json_object(bytes: &[u8]) -> Result<Value, String> {
    let UniqueJson(body) = serde_json::from_slice(bytes).map_err(|_| "Ollama returned invalid or ambiguous JSON.")?;
    if !body.is_object() { return Err("Ollama returned an invalid JSON object.".into()); }
    Ok(body)
}

fn parse_reply(bytes: &[u8]) -> Result<String, String> {
    let body = unique_json_object(bytes)?;
    if remote_marker(&body) {
        return Err("Ollama reported a remote reply; it was not saved.".into());
    }
    if body.get("done").and_then(Value::as_bool) != Some(true)
        || body.pointer("/message/role").and_then(Value::as_str) != Some("assistant")
    {
        return Err("Ollama did not return a completed assistant reply.".into());
    }
    let answer = body.pointer("/message/content").and_then(Value::as_str)
        .filter(|text| !text.trim().is_empty() && text.len() <= MAX_TEXT)
        .ok_or("Ollama returned an empty or oversized reply.")?;
    Ok(answer.to_owned())
}

fn remote_marker(body: &Value) -> bool {
    ["remote_model", "remote_host"].iter().any(|key|
        body.get(*key).is_some_and(|value| !value.is_null() && value.as_str() != Some("")))
}

fn validate_installed_model(body: &Value, model: &str) -> Result<(), String> {
    let matches: Vec<_> = body.get("models").and_then(Value::as_array)
        .ok_or("Invalid installed model list.")?.iter()
        .filter(|item| item.get("name").and_then(Value::as_str) == Some(model)
            && item.get("model").and_then(Value::as_str).map_or(true, |tag| tag == model))
        .collect();
    if matches.len() != 1 {
        return Err("Select an exact installed Ollama model tag first.".into());
    }
    let item = matches[0];
    if remote_marker(item)
        || item.get("size").and_then(Value::as_u64).map_or(true, |size| size == 0)
        || !item.get("digest").and_then(Value::as_str)
            .is_some_and(|digest| digest.len() == 64 && digest.bytes().all(|byte| byte.is_ascii_hexdigit()))
    {
        return Err("Could not verify an installed local model; remote or incomplete metadata was returned.".into());
    }
    Ok(())
}

fn validate_model_metadata(body: &Value) -> Result<(), String> {
    // Cloud models can also be routed through a local Ollama listener. Require
    // affirmative GGUF metadata and reject remote model/host fields before chat.
    if remote_marker(body) {
        return Err("Cloud-backed Ollama models cannot be used in local Chat.".into());
    }
    if body.pointer("/details/format").and_then(Value::as_str) != Some("gguf")
        || body.get("model_info").and_then(Value::as_object).map_or(true, |info| info.is_empty())
        || !body.get("capabilities").and_then(Value::as_array)
            .is_some_and(|caps| caps.iter().any(|cap| cap.as_str() == Some("completion")))
    {
        return Err("Could not verify a local GGUF model supporting text completion.".into());
    }
    Ok(())
}

fn complete(payload: &Value) -> Result<String, String> {
    let model = payload["model"].as_str().ok_or("Missing local model.")?;
    let lower = model.to_ascii_lowercase();
    if lower.ends_with(":cloud") || lower.ends_with("-cloud") {
        return Err("Cloud-backed Ollama models cannot be used in local Chat.".into());
    }
    let tags = http_json(None, TAGS_ENDPOINT)?;
    let installed = unique_json_object(&tags)?;
    validate_installed_model(&installed, model)?;
    let metadata = http_json(Some(&json!({"model": model})), SHOW_ENDPOINT)?;
    let body = unique_json_object(&metadata)?;
    validate_model_metadata(&body)?;
    complete_at(payload, ENDPOINT)
}

// Production always supplies the fixed loopback endpoint; tests supply another loopback port.
fn complete_at(payload: &Value, endpoint: &str) -> Result<String, String> {
    parse_reply(&http_json(Some(payload), endpoint)?)
}

fn http_json(payload: Option<&Value>, endpoint: &str) -> Result<Vec<u8>, String> {
    // curl is an existing runtime dependency. Disable user curl config and proxies;
    // do not follow redirects, send credentials, or accept renderer-provided endpoints.
    let (curl_path, windows_root) = live::trusted_curl()?;
    let parent = curl_path.parent().ok_or("Invalid trusted system curl path.")?.to_owned();
    let mut command = std::process::Command::new(curl_path);
    command.current_dir(parent);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    command.env_clear();
    #[cfg(windows)]
    if let Some(root) = windows_root { command.env("SystemRoot", root); }
    let timeout = if endpoint == TAGS_ENDPOINT || endpoint == SHOW_ENDPOINT { "10" } else { "120" };
    command.args(["-q", "--noproxy", "*", "--proto", "=http", "--fail", "--silent",
        "--connect-timeout", "5", "--max-time", timeout, "--max-filesize", "1048576",
        "--write-out", "%{stderr}%{http_code}"]);
    if payload.is_some() {
        command.args(["--header", "Content-Type: application/json", "--data-binary", "@-"]);
    }
    let bytes = payload.map(serde_json::to_vec).transpose().map_err(|_| "Could not encode local request.")?;
    let mut child = command.arg(endpoint)
        .stdin(if payload.is_some() { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|_| "Could not start local Ollama request (system curl unavailable).")?;
    let written = if let Some(bytes) = bytes {
        let mut stdin = child.stdin.take().ok_or("Could not open local request.")?;
        stdin.write_all(&bytes)
    } else {
        Ok(())
    };
    let mut response = Vec::new();
    let read = child.stdout.take().ok_or("Could not open local response.")?
        .take((MAX_RESPONSE + 1) as u64).read_to_end(&mut response);
    if written.is_err() || read.is_err() || response.len() > MAX_RESPONSE {
        let _ = child.kill();
        let _ = child.wait();
        return Err("Could not read a bounded local model response.".into());
    }
    // Curl writes only the status bytes to a separate pipe, not stdout.
    let mut status = Vec::new();
    let status_read = child.stderr.take().ok_or("Could not read local status.")?
        .take(4).read_to_end(&mut status);
    if status_read.is_err() || status.as_slice() != b"200" {
        let _ = child.kill();
        let _ = child.wait();
        return Err("Local Ollama response did not have an exact HTTP 200 status.".into());
    }
    if !child.wait().map_err(|_| "Local request failed.")?.success() {
        return Err("Local Ollama request failed. Check that Ollama is running and the selected model is installed.".into());
    }
    Ok(response)
}

fn exchange<F>(history: &mut History, id: u64, model: &str, input: &str, generate: F) -> Result<ChatSession, String>
where F: FnOnce(&Value) -> Result<String, String> {
    let session = history.sessions.iter_mut().find(|s| s.id == id).ok_or("Conversation not found.")?;
    let (payload, omitted_pairs) = request(model, session, input)?;
    let answer = generate(&payload)?;
    record_exchange(session, input, answer, omitted_pairs);
    Ok(session.clone())
}

fn record_exchange(session: &mut ChatSession, input: &str, answer: String, omitted_pairs: usize) {
    // A failed request never corrupts the durable history or inserts an assistant error.
    if session.title.is_empty() {
        session.title = input.chars().take(64).collect();
    }
    session.messages.push(ChatMessage { role: Role::User, content: input.to_owned() });
    session.messages.push(ChatMessage { role: Role::Assistant, content: answer });
    session.last_omitted_pairs = omitted_pairs;
}

#[tauri::command]
pub async fn local_chat_list(app: tauri::AppHandle) -> Result<Vec<ChatSessionDto>, String> {
    use tauri::Manager;
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        let history = load(&history_path())?;
        let mut result = history.sessions.iter().map(|s| session_dto(s, None)).collect::<Result<Vec<_>, _>>()?;
        for item in &guard.entries {
            result.push(session_dto(&item.session, Some(item))?);
        }
        Ok(result)
    }).await.map_err(|_| "Local chat history task failed.")?
}

#[tauri::command]
pub async fn local_chat_new(app: tauri::AppHandle) -> Result<ChatSessionDto, String> {
    use tauri::Manager;
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let _guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        store.1.ensure_idle()?;
        let path = history_path();
        let mut history = load(&path)?;
        let session = create_session(&mut history)?;
        save(&path, &history)?;
        session_dto(&session, None)
    }).await.map_err(|_| "Local chat history task failed.")?
}

#[tauri::command]
pub async fn local_chat_send(
    app: tauri::AppHandle, session_id: u64, input: String, selected_model: String, trusted_ollama: bool,
    attachment: Option<AttachmentRef>,
) -> Result<ChatSessionDto, String> {
    if !trusted_ollama {
        return Err("Confirm that you trust your local Ollama server and have disabled its cloud features.".into());
    }
    use tauri::Manager;
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let mut guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        store.1.ensure_idle()?;
        let model = silent_exec_pc::AppConfig::load().ollama_model;
        if model != selected_model {
            return Err("The selected model changed. Review and confirm the model again.".into());
        }
        if session_id >= TEMP_ID_BASE {
            return guard.send(session_id, &model, &input, attachment, complete);
        }
        if attachment.is_some() {
            return Err("Attachments require a separate temporary conversation.".into());
        }
        let path = history_path();
        let mut history = load(&path)?;
        let session = exchange(&mut history, session_id, &model, &input, complete)?;
        save(&path, &history)?;
        session_dto(&session, None)
    }).await.map_err(|_| "Local chat request task failed.")?
}

#[tauri::command]
pub async fn local_chat_temporary_new(app: tauri::AppHandle) -> Result<ChatSessionDto, String> {
    use tauri::Manager;
    let store = app.state::<ChatStore>();
    let mut guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
    store.1.ensure_idle()?;
    guard.create()
}
#[tauri::command]
pub async fn local_chat_attachment_add(app: tauri::AppHandle, session_id: u64, basename: String, bytes: Vec<u8>) -> Result<ChatSessionDto, String> {
    use tauri::Manager;
    let store = app.state::<ChatStore>();
    let mut guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
    store.1.ensure_idle()?;
    guard.add(session_id, &basename, &bytes)
}
#[tauri::command]
pub async fn local_chat_attachment_remove(app: tauri::AppHandle, session_id: u64, reference: AttachmentRef) -> Result<ChatSessionDto, String> {
    use tauri::Manager;
    let store = app.state::<ChatStore>();
    let mut guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
    store.1.ensure_idle()?;
    guard.remove(session_id, reference)
}
#[tauri::command]
pub async fn local_chat_temporary_close(app: tauri::AppHandle, session_id: u64) -> Result<(), String> {
    use tauri::Manager;
    let store = app.state::<ChatStore>();
    let mut guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
    store.1.ensure_idle()?;
    guard.close(session_id)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn duplicate_security_metadata_and_reply_keys_are_rejected_at_all_depths() {
        for bytes in [
            br#"{"models":[],"models":[]}"#.as_slice(),
            br#"{"models":[{"model":"remote","model":"local"}]}"#,
            br#"{"models":[{"name":"remote","name":"local"}]}"#,
            br#"{"models":[{"digest":"bad","digest":"good"}]}"#,
            br#"{"models":[{"size":0,"size":1}]}"#,
            br#"{"remote_host":"remote","remote_host":null}"#,
            br#"{"remote_model":"remote","remote_model":""}"#,
            br#"{"details":{"format":"remote","format":"gguf"}}"#,
            br#"{"capabilities":[],"capabilities":["completion"]}"#,
            br#"{"details":null,"details":{"format":"gguf"}}"#,
            br#"{"message":{"role":"user","role":"assistant"}}"#,
            br#"{"remote_host":null,"remote_\u0068ost":""}"#,
            br#"{"a":1}{}"#,
            br#"[{"name":"local"}]"#,
        ] { assert!(unique_json_object(bytes).is_err()); }
        assert!(unique_json_object(br#"{"details":{"format":"gguf"},"model_info":{"size":42},"capabilities":["completion"]}"#).is_ok());
    }

    #[test]
    fn temporary_attachment_isolation_followup_failure_and_restart() {
        let mut history = History::default();
        let durable = create_session(&mut history).unwrap().id;
        exchange(&mut history, durable, "model", "Saved question", |_| Ok("Saved answer".into())).unwrap();
        let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("silentexec-temporary-chat-test-{}-{stamp}", std::process::id()));
        // Fresh isolated directory only; never use AppConfig/history_path here.
        fs::create_dir(&dir).unwrap();
        let path = dir.join("fixture-history.json");
        save(&path, &history).unwrap();
        let saved = fs::read(&path).unwrap();
        let mut temporary = TemporaryChats::default();
        let first = temporary.create().unwrap().id;
        let second = temporary.create().unwrap().id;
        let source = b"Synthetic invoice: sample-only-9021";
        let dto = temporary.add(first, "sample.txt", source).unwrap();
        let reference = dto.attachments[0].reference;
        let projection = serde_json::to_string(&dto).unwrap();
        assert!(!projection.contains("sample-only-9021"));
        assert!(projection.contains("sample.txt"));
        assert!(temporary.add(durable, "sample.txt", source).is_err());
        assert!(temporary.add(first, "sample.pdf", source).is_err());
        assert!(temporary.add(first, "sample.png", source).is_err());
        assert!(temporary.send(second, "model", "wrong", Some(reference), |_| panic!("wrong session must never generate")).is_err());
        assert!(temporary.send(first, "model", "failed", Some(reference), |_| Err("synthetic failure".into())).is_err());
        let restored = temporary.find_mut(first).unwrap();
        assert!(restored.session.messages.is_empty());
        assert_eq!(restored.evidence.metadata(first).unwrap().len(), 1);
        for question in ["What is the invoice ID?", "Repeat the invoice ID?"] {
            let response = temporary.send(first, "model", question, Some(reference), |payload| {
                let messages = payload["messages"].as_array().unwrap();
                assert_eq!(messages[0]["role"], "system");
                let request: Value = serde_json::from_str(messages.last().unwrap()["content"].as_str().unwrap()).unwrap();
                assert_eq!(request["question"], question);
                assert_eq!(request["attachment"]["text"], "Synthetic invoice: sample-only-9021");
                assert!(payload.get("tools").is_none());
                let bytes: usize = messages.iter().map(|m| m["content"].as_str().unwrap().len()).sum();
                assert!(bytes <= MAX_CONTEXT && messages.len() <= MAX_MESSAGES);
                Ok("sample-only-9021".into())
            }).unwrap();
            assert!(response.temporary);
            assert_eq!(response.last_attachment.unwrap().reference, reference);
        }
        temporary.send(first, "model", "Unselected", None, |payload| {
            assert_eq!(payload["messages"].as_array().unwrap().last().unwrap()["content"], "Unselected");
            Ok("No direct file selection".into())
        }).unwrap();
        temporary.remove(first, reference).unwrap();
        assert!(temporary.send(first, "model", "stale", Some(reference), |_| panic!("stale must never generate")).is_err());
        let newer = temporary.add(first, "sample.txt", source).unwrap().attachments[0].reference;
        assert_ne!(newer, reference);
        temporary.close(first).unwrap();
        assert!(temporary.find_mut(first).is_err());
        assert_eq!(serde_json::to_vec(&history).unwrap(), saved);
        let after_restart = TemporaryChats::default();
        assert!(after_restart.entries.is_empty());
        assert_eq!(fs::read(&path).unwrap(), saved);
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
        let restored = load(&path).unwrap();
        assert_eq!(restored.sessions[0].messages.len(), 2);
        assert!(!String::from_utf8(saved).unwrap().contains("sample-only-9021"));
        fs::remove_file(&path).unwrap();
        fs::remove_dir(&dir).unwrap();
    }

    #[test]
    fn temporary_limits_preserve_evidence() {
        let mut temporary = TemporaryChats::default();
        let id = temporary.create().unwrap().id;
        for index in 0..4 {
            temporary.add(id, &format!("fixture{index}.md"), b"text").unwrap();
        }
        assert!(temporary.add(id, "fifth.txt", b"text").is_err());
        let second = temporary.create().unwrap().id;
        assert!(temporary.add(second, "large.txt", &vec![b'a';16385]).is_err());
        assert_eq!(temporary.find_mut(second).unwrap().evidence.metadata(second).unwrap().len(), 0);
        for _ in 2..MAX_TEMP_SESSIONS { temporary.create().unwrap(); }
        assert!(temporary.create().is_err());
        assert_eq!(temporary.find_mut(id).unwrap().evidence.metadata(id).unwrap().len(), 4);
        temporary.find_mut(id).unwrap().session.messages = (0..MAX_TEMP_TURNS).flat_map(|_| [
            ChatMessage {role: Role::User, content: "question".into()},
            ChatMessage {role: Role::Assistant, content: "answer".into()},
        ]).collect();
        assert!(temporary.send(id, "model", "over limit", None, |_| panic!("turn cap must never generate")).is_err());
    }

    #[test]
    fn exact_multiturn_context_and_isolation() {
        let mut history = History::default();
        let first = create_session(&mut history).unwrap().id;
        let second = create_session(&mut history).unwrap().id;
        exchange(&mut history, first, "test-model", "اسمي اختبار", |p| {
            assert_eq!(p["messages"], json!([{ "role": "user", "content": "اسمي اختبار" }]));
            assert_eq!(p["stream"], false);
            assert!(p.get("tools").is_none());
            Ok("مرحبا".into())
        }).unwrap();
        exchange(&mut history, first, "test-model", "ما اسمي؟", |p| {
            assert_eq!(p["messages"], json!([
                {"role":"user","content":"اسمي اختبار"},
                {"role":"assistant","content":"مرحبا"},
                {"role":"user","content":"ما اسمي؟"}
            ]));
            Ok("اختبار".into())
        }).unwrap();
        exchange(&mut history, second, "test-model", "Another chat", |p| {
            assert_eq!(p["messages"].as_array().unwrap().len(), 1);
            Ok("Another reply".into())
        }).unwrap();
    }

    #[test]
    fn failure_does_not_append_or_accept_non_assistant_reply() {
        let mut history = History::default();
        let id = create_session(&mut history).unwrap().id;
        assert!(exchange(&mut history, id, "m", "test", |_| Err("network".into())).is_err());
        assert!(history.sessions[0].messages.is_empty());
        assert!(parse_reply(br#"{"done":false,"message":{"role":"assistant","content":"partial"}}"#).is_err());
        assert!(parse_reply(br#"{"done":true,"message":{"role":"tool","content":"test"}}"#).is_err());
        assert_eq!(parse_reply(br#"{"done":true,"message":{"role":"assistant","content":"hello"}}"#).unwrap(), "hello");
    }

    #[test]
    fn loopback_transport_posts_exact_payload() {
        use std::net::TcpListener;
        use std::time::{Duration, Instant};
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let endpoint = format!("http://{}/api/chat", listener.local_addr().unwrap());
        let payload = json!({"model":"test", "messages":[{"role":"user","content":"hello"}], "stream":false});
        let expected = payload.clone();
        listener.set_nonblocking(true).unwrap();
        let server = std::thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(5);
            let mut socket = loop {
                match listener.accept() {
                    Ok((socket, _)) => break socket,
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock && Instant::now() < deadline => {
                        std::thread::sleep(Duration::from_millis(10));
                    }
                    Err(error) => panic!("synthetic HTTP listener failed or timed out: {error}"),
                }
            };
            socket.set_nonblocking(false).unwrap();
            socket.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
            socket.set_write_timeout(Some(Duration::from_secs(5))).unwrap();
            let mut buffer = Vec::new();
            let mut part = [0_u8; 1024];
            loop {
                let size = socket.read(&mut part).unwrap();
                assert!(size > 0);
                buffer.extend_from_slice(&part[..size]);
                if let Some(end) = buffer.windows(4).position(|w| w == b"\r\n\r\n") {
                    let head = String::from_utf8_lossy(&buffer[..end]);
                    assert!(head.starts_with("POST /api/chat HTTP/"));
                    let count: usize = head.lines()
                        .find_map(|line| line.split_once(':').filter(|(key, _)| key.eq_ignore_ascii_case("content-length")))
                        .unwrap().1.trim().parse().unwrap();
                    if buffer.len() >= end + 4 + count {
                        let value: Value = serde_json::from_slice(&buffer[end + 4..end + 4 + count]).unwrap();
                        assert_eq!(value, expected);
                        break;
                    }
                }
                assert!(buffer.len() <= 16384);
            }
            let response = br#"{"done":true,"message":{"role":"assistant","content":"hello local"}}"#;
            write!(socket, "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", response.len()).unwrap();
            socket.write_all(response).unwrap();
        });
        assert_eq!(complete_at(&payload, &endpoint).unwrap(), "hello local");
        server.join().unwrap();
    }

    #[test]
    fn rejects_cloud_metadata_before_any_chat() {
        let installed = json!({"models":[{"name":"local:latest", "model":"local:latest",
            "size":12345, "digest":"a".repeat(64)}]});
        assert!(validate_installed_model(&installed, "local:latest").is_ok());
        assert!(validate_installed_model(&installed, "local").is_err());
        assert!(validate_installed_model(&json!({"models":[{"name":"fake","size":0,"digest":"a".repeat(64)}]}), "fake").is_err());
        assert!(validate_installed_model(&json!({"models":[{"name":"fake","size":100,"digest":"a".repeat(64),"remote_host":"https://ollama.com"}]}), "fake").is_err());
        assert!(validate_model_metadata(&json!({
            "details":{"format":"gguf"}, "model_info":{"general.architecture":"qwen"},
            "capabilities":["completion"]
        })).is_ok());
        assert!(validate_model_metadata(&json!({
            "details":{"format":"gguf"}, "model_info":{"general.architecture":"qwen"},
            "capabilities":["completion"], "remote_host":"https://ollama.com"
        })).is_err());
        assert!(validate_model_metadata(&json!({"capabilities":["completion"]})).is_err());
        assert!(parse_reply(br#"{"done":true,"remote_host":"https://ollama.com","message":{"role":"assistant","content":"remote"}}"#).is_err());
    }

    #[test]
    fn bounded_suffix_keeps_full_history_and_allows_followup_after_long_reply() {
        let mut history = History::default();
        let id = create_session(&mut history).unwrap().id;
        let other_id = create_session(&mut history).unwrap().id;
        exchange(&mut history, other_id, "test", "other session", |_| Ok("other reply".into())).unwrap();
        exchange(&mut history, id, "test", "قديم", |_| Ok("b".repeat(4000))).unwrap();
        let result = exchange(&mut history, id, "test", "سؤال جديد", |payload| {
            assert_eq!(payload["messages"], json!([{"role":"user","content":"سؤال جديد"}]));
            Ok("جواب".into())
        }).unwrap();
        assert_eq!(result.last_omitted_pairs, 1);
        assert_eq!(result.messages.len(), 4);
        assert_eq!(result.messages[1].content.len(), 4000);
        let result = exchange(&mut history, id, "test", "متابعة", |payload| {
            assert_eq!(payload["messages"], json!([
                {"role":"user","content":"سؤال جديد"},
                {"role":"assistant","content":"جواب"},
                {"role":"user","content":"متابعة"}
            ]));
            Ok("رد".into())
        }).unwrap();
        assert_eq!(result.last_omitted_pairs, 1);
        assert_eq!(result.messages.len(), 6);
        assert_eq!(result.messages[1].content.len(), 4000);
        let dir = std::env::temp_dir().join(format!("silentexec-context-test-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("test.json");
        save(&path, &history).unwrap();
        let restored = load(&path).unwrap();
        assert_eq!(restored.sessions[0].messages.len(), 6);
        assert_eq!(restored.sessions[0].last_omitted_pairs, 1);
        assert_eq!(restored.sessions[0].messages[1].content.len(), 4000);
        assert_eq!(restored.sessions[1].messages.len(), 2);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn context_uses_newest_complete_pairs_and_stops_at_first_oversized_pair() {
        let mut history = History::default();
        let id = create_session(&mut history).unwrap().id;
        exchange(&mut history, id, "test", "small old", |_| Ok("small reply".into())).unwrap();
        exchange(&mut history, id, "test", "large middle", |_| Ok("x".repeat(4000))).unwrap();
        exchange(&mut history, id, "test", "new", |payload| {
            assert_eq!(payload["messages"].as_array().unwrap().len(), 1);
            Ok("new reply".into())
        }).unwrap();
        let result = exchange(&mut history, id, "test", "next", |payload| {
            assert_eq!(payload["messages"], json!([
                {"role":"user","content":"new"},
                {"role":"assistant","content":"new reply"},
                {"role":"user","content":"next"}
            ]));
            Ok("next reply".into())
        }).unwrap();
        assert_eq!(result.last_omitted_pairs, 2);
        assert_eq!(result.messages.len(), 8);
    }

    #[test]
    fn persistence_and_corruption_do_not_reset() {
        let dir = std::env::temp_dir().join(format!("silentexec-local-chat-test-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("test.json");
        let mut history = History::default();
        let id = create_session(&mut history).unwrap().id;
        exchange(&mut history, id, "m", "hello", |_| Ok("hi".into())).unwrap();
        save(&path, &history).unwrap();
        let mut loaded = load(&path).unwrap();
        assert_eq!(loaded.sessions[0].messages.len(), 2);
        create_session(&mut loaded).unwrap();
        save(&path, &loaded).unwrap();
        assert_eq!(load(&path).unwrap().sessions.len(), 2);
        fs::write(&path, b"invalid").unwrap();
        assert!(load(&path).is_err());
        fs::remove_dir_all(&dir).unwrap();
    }
}
