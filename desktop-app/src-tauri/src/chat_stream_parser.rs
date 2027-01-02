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
pub const LENGTH_LIMIT: &str = "Local model reached its response limit (512 prediction tokens); reply was not saved.";

pub struct StreamAccumulator {
    model: String,
    pending: Vec<u8>,
    answer: String,
    wire_bytes: usize,
    frames: usize,
    terminal: bool,
    length_limited: bool,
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
            length_limited: false,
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
            // A verified capped terminal is preview-only; unknown reasons
            // still poison the stream. Do not settle before transport EOF.
            match frame.done_reason.as_ref().and_then(Value::as_str) {
                Some("stop") => {},
                Some("length") => self.length_limited = true,
                _ => return Err("Ollama stream did not report a normal stop."),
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
        if self.failed || !self.terminal || !self.pending.is_empty() {
            return Err("Incomplete or empty Ollama stream.");
        }
        // Reasoning can exhaust the prediction budget without visible text.
        // A clean capped terminal is still length-limited, never committed.
        if self.length_limited { return Err(LENGTH_LIMIT); }
        if self.answer.trim().is_empty() {
            return Err("Incomplete or empty Ollama stream.");
        }
        Ok(self.answer)
    }
}


#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn frame(content: &str, done: bool) -> Vec<u8> {
        let mut v = json!({"model":"fixture:latest","message":{"role":"assistant","content":content},"done":done});
        if done { v["done_reason"] = json!("stop"); }
        let mut b = serde_json::to_vec(&v).unwrap();
        b.push(b'\n');
        b
    }

    #[test]
    fn fragmented_unicode_and_coalesced_frames() {
        let mut bytes = frame("أه", false);
        bytes.extend(frame("لاً", false));
        bytes.extend(frame("!", true));
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        let mut delta = String::new();
        for chunk in bytes.chunks(1) { delta.push_str(&p.push(chunk).unwrap()); }
        assert_eq!(delta, "أهلاً!");
        assert_eq!(p.finish().unwrap(), delta);
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        assert_eq!(p.push(&bytes).unwrap(), delta);
        assert_eq!(p.finish().unwrap(), delta);
    }

    #[test]
    fn incomplete_or_extra_terminal_data_fails() {
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&frame("partial", false)).unwrap();
        assert!(p.finish().is_err());
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        let mut b = frame("ok", true);
        b.pop();
        p.push(&b).unwrap();
        assert!(p.finish().is_err());
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&frame("ok", true)).unwrap();
        assert!(p.push(&frame("extra", false)).is_err());
        assert!(p.finish().is_err());
    }

    #[test]
    fn malformed_and_remote_and_non_text_fail() {
        for v in [
            json!({"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x"},"remote_host":"remote"}),
            json!({"model":"other","done":false,"message":{"role":"assistant","content":"x"}}),
            json!({"model":"fixture:latest","done":false,"message":{"role":"tool","content":"x"}}),
            json!({"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x","tool_calls":[{}]}}),
            json!({"model":"fixture:latest","done":true,"done_reason":"unknown","message":{"role":"assistant","content":"x"}}),
            json!({"error":"synthetic failure"}),
        ] {
            let mut p = StreamAccumulator::new("fixture:latest").unwrap();
            let mut b = serde_json::to_vec(&v).unwrap(); b.push(b'\n');
            assert!(p.push(&b).is_err());
        }
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        assert!(p.push(b"{no}\n").is_err());
    }

    #[test]
    fn capped_terminal_preview_only_and_strict_finish() {
        let capped = |content: &str| {
            let mut b = serde_json::to_vec(&json!({"model":"fixture:latest","done":true,
                "done_reason":"length","message":{"role":"assistant","content":content}})).unwrap();
            b.push(b'\n');
            b
        };
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        let mut both = frame("partial", false);
        both.extend(capped(" final"));
        assert_eq!(p.push(&both).unwrap(), "partial final");
        assert_eq!(p.finish(), Err(LENGTH_LIMIT));
        for empty in ["", " \t"] {
            let mut p = StreamAccumulator::new("fixture:latest").unwrap();
            assert_eq!(p.push(&capped(empty)).unwrap(), empty);
            assert_eq!(p.finish(), Err(LENGTH_LIMIT));
        }
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&frame("", true)).unwrap();
        assert_ne!(p.finish().unwrap_err(), LENGTH_LIMIT);
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&capped("partial")).unwrap();
        assert!(p.push(b"extra").is_err());
        assert_ne!(p.finish(), Err(LENGTH_LIMIT));
    }

    #[test]
    fn hard_wire_frame_and_generated_text_budgets() {
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        assert!(p.push(&vec![b'a'; MAX_BODY+1]).is_err());
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        assert!(p.push(&vec![b'a'; MAX_LINE+1]).is_err());
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&frame(&"x".repeat(MAX_TEXT), false)).unwrap();
        assert!(p.push(&frame("x", true)).is_err());
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        for _ in 0..MAX_FRAMES { p.push(&frame("", false)).unwrap(); }
        assert!(p.push(&frame("end", true)).is_err());
    }
    #[test]
    fn raw_duplicate_known_fields_are_rejected_before_preview() {
        // Deliberately raw JSON: json! would collapse duplicate keys itself.
        let cases = [
            r#"{"model":"fixture:latest","model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":null,"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":true,"done":false,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":true,"done_reason":"length","done_reason":"stop","message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"remote_model":"foreign","remote_model":null,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"remote_host":"foreign","remote_host":"","message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"remote_host":null,"remote_host":null,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"error":"failed","error":null,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"tool","content":"secret"},"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"tool","role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"bad","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x","tool_calls":[{}],"tool_calls":[]}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x","tool_calls":null,"tool_calls":[]}}"#,
            r#"{"model":"fixture:latest","done":null,"done":false,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":true,"done_reason":null,"done_reason":"stop","message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":null,"message":{"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"assistant","content":null,"content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":null,"role":"assistant","content":"x"}}"#,
            r#"{"model":"fixture:latest","done":false,"message":{"role":"assistant","content":"x","thinking":null,"thinking":"ignored"}}"#,
        ];
        for case in cases {
            let mut p = StreamAccumulator::new("fixture:latest").unwrap();
            assert!(p.push(format!("{case}\n").as_bytes()).is_err(), "{case}");
            assert!(p.push(&frame("ignored", true)).is_err());
            assert!(p.finish().is_err());
        }
    }

    #[test]
    fn crlf_and_benign_metadata_null_and_empty_values() {
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        let b = b"{\"model\":\"fixture:latest\",\"done\":false,\"remote_model\":null,\"remote_host\":\"\",\"error\":null,\"done_reason\":null,\"created_at\":\"fixture\",\"message\":{\"role\":\"assistant\",\"content\":\"yes\",\"tool_calls\":[],\"thinking\":\"ignore me\"}}\r\n";
        assert_eq!(p.push(b).unwrap(), "yes");
        let b = b"{\"model\":\"fixture:latest\",\"done\":true,\"done_reason\":\"stop\",\"eval_count\":1,\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":null}}\r\n";
        assert_eq!(p.push(b).unwrap(), "");
        assert_eq!(p.finish().unwrap(), "yes");
    }

    #[test]
    fn blank_missing_fields_invalid_utf8_and_thinking_only() {
        let cases = [
            b"\n".as_slice(), b"\r\n".as_slice(),
            b"[]\n".as_slice(),
            b"{\"model\":\"fixture:latest\",\"done\":false,\"message\":[\"assistant\",\"x\"]}\n".as_slice(),
            b"{\"done\":false,\"message\":{\"role\":\"assistant\",\"content\":\"x\"}}\n".as_slice(),
            b"{\"model\":\"fixture:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"x\"}}\n".as_slice(),
            b"{\"model\":\"fixture:latest\",\"done\":false,\"message\":{\"content\":\"x\"}}\n".as_slice(),
            b"{\"model\":\"fixture:latest\",\"done\":true,\"message\":{\"role\":\"assistant\",\"content\":\"x\"}}\n".as_slice(),
            b"{\"model\":\"fixture:latest\",\"done\":false,\"message\":{\"role\":\"assistant\"}}\n".as_slice(),
            b"{\"model\":\"fixture:latest\",\"done\":false,\"message\":{\"role\":\"assistant\",\"content\":\"\xff\"}}\n".as_slice(),
        ];
        for b in cases {
            let mut p = StreamAccumulator::new("fixture:latest").unwrap();
            assert!(p.push(b).is_err());
            assert!(p.finish().is_err());
        }
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        let b = b"{\"model\":\"fixture:latest\",\"done\":false,\"message\":{\"role\":\"assistant\",\"content\":\"\",\"thinking\":\"not an answer\"}}\n";
        assert_eq!(p.push(b).unwrap(), "");
        assert_eq!(p.push(&frame("", true)).unwrap(), "");
        assert!(p.finish().is_err());
    }

    #[test]
    fn late_remote_and_duplicate_terminal_poison_even_after_valid_preview() {
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        assert_eq!(p.push(&frame("provisional", false)).unwrap(), "provisional");
        let b = b"{\"model\":\"fixture:latest\",\"done\":true,\"done_reason\":\"stop\",\"remote_host\":\"foreign\",\"message\":{\"role\":\"assistant\",\"content\":\"x\"}}\n";
        assert!(p.push(b).is_err());
        assert!(p.finish().is_err());
        let mut both = frame("one", true);
        both.extend(frame("two", true));
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        assert!(p.push(&both).is_err());
        assert!(p.finish().is_err());
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&frame("one", true)).unwrap();
        assert!(p.push(&frame("two", true)).is_err());
        assert!(p.finish().is_err());
    }

    fn padded_frame(content: &str, done: bool, wire_len: usize) -> Vec<u8> {
        let mut b = frame(content, done);
        assert!(b.len() <= wire_len);
        b.pop();
        b.resize(wire_len - 1, b' ');
        b.push(b'\n');
        b
    }

    #[test]
    fn exact_bounds_are_accepted_and_one_extra_is_not() {
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        let one = padded_frame("", false, MAX_LINE + 1);
        assert_eq!(one.len(), MAX_LINE + 1);
        for _ in 0..15 { p.push(&one).unwrap(); }
        let last = padded_frame("ok", true, MAX_BODY - 15 * one.len());
        p.push(&last).unwrap();
        assert_eq!(p.finish().unwrap(), "ok");
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        for _ in 0..MAX_FRAMES - 1 { p.push(&frame("", false)).unwrap(); }
        assert_eq!(p.push(&frame("ok", true)).unwrap(), "ok");
        assert_eq!(p.finish().unwrap(), "ok");
        let mut p = StreamAccumulator::new("fixture:latest").unwrap();
        p.push(&frame(&"z".repeat(MAX_TEXT), true)).unwrap();
        assert_eq!(p.finish().unwrap().len(), MAX_TEXT);
    }

}
