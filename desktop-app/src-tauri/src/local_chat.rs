//! Local-only text chat. It does not use the agent executor or cloud providers.
use serde::{Deserialize, Serialize};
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
#[derive(Default)]
pub struct ChatStore(Mutex<()>);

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
    serde_json::from_slice(&bytes).map_err(|_| "Local chat history is invalid; it has not been reset.".into())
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
    history.next_id = history.next_id.checked_add(1).ok_or("Conversation ID exhausted.")?;
    let session = ChatSession { id: history.next_id, title: String::new(), messages: vec![], last_omitted_pairs: 0 };
    history.sessions.push(session.clone());
    Ok(session)
}

fn request(model: &str, session: &ChatSession, input: &str) -> Result<(Value, usize), String> {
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
    let mut total = input.len();
    let mut selected_messages = 1;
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
    let mut messages = session.messages[start..].to_vec();
    messages.push(ChatMessage { role: Role::User, content: input.to_owned() });
    Ok((json!({
        "model": model,
        "messages": messages,
        "stream": false,
        "options": { "num_ctx": 4096, "num_predict": 512 }
    }), omitted_pairs))
}

fn parse_reply(bytes: &[u8]) -> Result<String, String> {
    let body: Value = serde_json::from_slice(bytes).map_err(|_| "Ollama returned invalid JSON.")?;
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
    let installed: Value = serde_json::from_slice(&tags).map_err(|_| "Ollama returned invalid installed model list.")?;
    validate_installed_model(&installed, model)?;
    let metadata = http_json(Some(&json!({"model": model})), SHOW_ENDPOINT)?;
    let body: Value = serde_json::from_slice(&metadata).map_err(|_| "Ollama returned invalid model metadata.")?;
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
    #[cfg(windows)]
    let curl_path = PathBuf::from(std::env::var_os("SystemRoot").ok_or("Windows system root unavailable.")?)
        .join("System32").join("curl.exe");
    #[cfg(not(windows))]
    let curl_path = PathBuf::from("/usr/bin/curl");
    let mut command = silent_exec_pc::hidden_command(&curl_path.to_string_lossy());
    command.env_clear();
    #[cfg(windows)]
    if let Some(root) = std::env::var_os("SystemRoot") {
        command.env("SystemRoot", root);
    }
    let timeout = if endpoint == TAGS_ENDPOINT || endpoint == SHOW_ENDPOINT { "10" } else { "120" };
    command.args(["-q", "--noproxy", "*", "--proto", "=http", "--fail", "--silent",
        "--connect-timeout", "5", "--max-time", timeout, "--max-filesize", "1048576"]);
    if payload.is_some() {
        command.args(["--header", "Content-Type: application/json", "--data-binary", "@-"]);
    }
    let bytes = payload.map(serde_json::to_vec).transpose().map_err(|_| "Could not encode local request.")?;
    let mut child = command.arg(endpoint)
        .stdin(if payload.is_some() { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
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
    // A failed request never corrupts the durable history or inserts an assistant error.
    if session.title.is_empty() {
        session.title = input.chars().take(64).collect();
    }
    session.messages.push(ChatMessage { role: Role::User, content: input.to_owned() });
    session.messages.push(ChatMessage { role: Role::Assistant, content: answer });
    session.last_omitted_pairs = omitted_pairs;
    Ok(session.clone())
}

#[tauri::command]
pub async fn local_chat_list(app: tauri::AppHandle) -> Result<Vec<ChatSession>, String> {
    use tauri::Manager;
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let _guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        Ok(load(&history_path())?.sessions)
    }).await.map_err(|_| "Local chat history task failed.")?
}

#[tauri::command]
pub async fn local_chat_new(app: tauri::AppHandle) -> Result<ChatSession, String> {
    use tauri::Manager;
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let _guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        let path = history_path();
        let mut history = load(&path)?;
        let session = create_session(&mut history)?;
        save(&path, &history)?;
        Ok(session)
    }).await.map_err(|_| "Local chat history task failed.")?
}

#[tauri::command]
pub async fn local_chat_send(
    app: tauri::AppHandle, session_id: u64, input: String, selected_model: String, trusted_ollama: bool,
) -> Result<ChatSession, String> {
    if !trusted_ollama {
        return Err("Confirm that you trust your local Ollama server and have disabled its cloud features.".into());
    }
    use tauri::Manager;
    tauri::async_runtime::spawn_blocking(move || {
        let store = app.state::<ChatStore>();
        let _guard = store.0.try_lock().map_err(|_| "A local chat request is in progress.")?;
        let path = history_path();
        let mut history = load(&path)?;
        let model = silent_exec_pc::AppConfig::load().ollama_model;
        if model != selected_model {
            return Err("The selected model changed. Review and confirm the model again.".into());
        }
        let session = exchange(&mut history, session_id, &model, &input, complete)?;
        save(&path, &history)?;
        Ok(session)
    }).await.map_err(|_| "Local chat request task failed.")?
}

#[cfg(test)]
mod tests {
    use super::*;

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
