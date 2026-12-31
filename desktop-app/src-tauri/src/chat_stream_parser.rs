//! Bounded Ollama NDJSON parser candidate. No transport, IPC, persistence or
//! tool execution. The host must qualify this parser with exact local fixtures,
//! and call finish only after a successful owned transport exit.
use serde::de::{value::MapAccessDeserializer, MapAccess, Visitor};
use serde::{Deserialize, Deserializer};
use serde_json::Value;
use std::{fmt, marker::PhantomData};

// Derived Rust structs can otherwise accept positional JSON arrays. Demand
// JSON objects at both the root and nested message boundary while delegating
// field duplicate detection to the derived map visitor.
struct MapOnly<T>(T);
impl<'de, T: Deserialize<'de>> Deserialize<'de> for MapOnly<T> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        struct ObjectVisitor<T>(PhantomData<T>);
        impl<'de, T: Deserialize<'de>> Visitor<'de> for ObjectVisitor<T> {
            type Value = MapOnly<T>;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a JSON object")
            }
            fn visit_map<A: MapAccess<'de>>(self, map: A) -> Result<Self::Value, A::Error> {
                T::deserialize(MapAccessDeserializer::new(map)).map(MapOnly)
            }
        }
        d.deserialize_map(ObjectVisitor(PhantomData))
    }
}

// Derive-based map visitors reject repeated known fields (including null
// followed by another value). Unknown benign provider telemetry remains
// forward-compatible; security/terminal/model/message fields are explicit.
#[derive(Deserialize)]
struct WireFrame {
    model: Option<String>,
    message: Option<MapOnly<WireMessage>>,
    done: Option<bool>,
    done_reason: Option<Value>,
    remote_model: Option<Value>,
    remote_host: Option<Value>,
    error: Option<Value>,
}

#[derive(Deserialize)]
struct WireMessage {
    role: Option<String>,
    content: Option<String>,
    tool_calls: Option<Value>,
    // Thinking may be reported by supported models. Never preview or save it.
    #[serde(rename = "thinking")]
    _thinking: Option<Value>,
}

const MAX_BODY: usize = 1024 * 1024;
const MAX_LINE: usize = 64 * 1024;
const MAX_FRAMES: usize = 2048;
const MAX_TEXT: usize = 8192;

pub struct StreamAccumulator {
    model: String,
    pending: Vec<u8>,
    answer: String,
    wire_bytes: usize,
    frames: usize,
    terminal: bool,
    failed: bool,
}

impl StreamAccumulator {
    pub fn new(model: &str) -> Result<Self, &'static str> {
        if model.trim().is_empty() || model.len() > 256 {
            return Err("Invalid stream model.");
        }
        Ok(Self {
            model: model.to_owned(),
            pending: Vec::new(),
            answer: String::new(),
            wire_bytes: 0,
            frames: 0,
            terminal: false,
            failed: false,
        })
    }

    /// Feed raw transport bytes. UTF-8 may split across network chunks; JSON
    /// decoding occurs only after a complete LF-delimited frame. Any error
    /// poisons the caller's operation: discard this parser and preview.
    /// Returns only newly decoded assistant content, never thinking or tools.
    pub fn push(&mut self, chunk: &[u8]) -> Result<String, &'static str> {
        if self.failed { return Err("Stream is already invalid."); }
        let result = self.push_inner(chunk);
        if result.is_err() { self.failed = true; }
        result
    }

    fn push_inner(&mut self, chunk: &[u8]) -> Result<String, &'static str> {
        self.wire_bytes = self.wire_bytes.checked_add(chunk.len()).ok_or("Stream body limit.")?;
        if self.wire_bytes > MAX_BODY {
            return Err("Stream body limit.");
        }
        let mut delta = String::new();
        for &byte in chunk {
            if self.terminal {
                return Err("Unexpected data after terminal frame.");
            }
            if byte == b'\n' {
                self.frames += 1;
                if self.frames > MAX_FRAMES || self.pending.is_empty() {
                    return Err("Invalid stream frame count or empty frame.");
                }
                let frame: MapOnly<WireFrame> = serde_json::from_slice(&self.pending)
                    .map_err(|_| "Ollama returned an invalid stream frame.")?;
                self.pending.clear();
                let content = self.frame(&frame.0)?;
                delta.push_str(content);
                self.answer.push_str(content);
            } else {
                if self.pending.len() >= MAX_LINE {
                    return Err("Stream frame exceeds limit.");
                }
                self.pending.push(byte);
            }
        }
        Ok(delta)
    }

    fn frame<'a>(&mut self, frame: &'a WireFrame) -> Result<&'a str, &'static str> {
        if frame.error.is_some() {
            return Err("Ollama reported a stream error.");
        }
        if [&frame.remote_model, &frame.remote_host].iter().any(|marker|
            marker.as_ref().is_some_and(|v| v.as_str() != Some("")))
        {
            return Err("Ollama reported a remote stream.");
        }
        if frame.model.as_deref() != Some(self.model.as_str()) {
            return Err("Ollama stream model identity mismatch.");
        }
        let message = &frame.message.as_ref().ok_or("Missing assistant stream message.")?.0;
        if message.role.as_deref() != Some("assistant") {
            return Err("Invalid assistant stream frame.");
        }
        if message.tool_calls.as_ref().is_some_and(|v|
            v.as_array().map_or(true, |calls| !calls.is_empty()))
        {
            return Err("Unexpected tool call in local text Chat.");
        }
        let content = message.content.as_deref().ok_or("Invalid stream content.")?;
        let done = frame.done.ok_or("Invalid stream terminal marker.")?;
        if self.answer.len().saturating_add(content.len()) > MAX_TEXT {
            return Err("Stream answer exceeds text limit.");
        }
        if done {
            // Strict candidate: only normal stop is considered a complete turn.
            // A length-limited or unknown terminal reason is not silently saved.
            if frame.done_reason.as_ref().and_then(Value::as_str) != Some("stop") {
                return Err("Ollama stream did not report a normal stop.");
            }
            self.terminal = true;
        } else if frame.done_reason.is_some() {
            return Err("Unexpected stream terminal reason.");
        }
        Ok(content)
    }

    /// The transport supervisor must have observed successful exit, EOF, and
    /// no cancellation before calling this. Do not persist preview deltas.
    pub fn finish(self) -> Result<String, &'static str> {
        if self.failed || !self.terminal || !self.pending.is_empty() || self.answer.trim().is_empty() {
            return Err("Incomplete or empty Ollama stream.");
        }
        Ok(self.answer)
    }
}

