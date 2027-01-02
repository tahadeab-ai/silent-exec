//! Qualification-only read-only WebView2 receipt gate.
//! No dispatch, IPC, native owner admission, or product feature is provided.
//! The eventual external host must prove its exact app/browser Job and HWND,
//! the exact local navigation generation, and final owned process retirement.

use serde::Deserialize;
use std::{
    sync::{
        atomic::{AtomicU8, Ordering},
        mpsc::{sync_channel, Receiver, TryRecvError},
        Arc,
    },
    time::{Duration, Instant},
};

pub(crate) const FIXED_READ_ONLY_SCRIPT: &str = r#"
(() => {
  try {
    if (location.href !== "http://tauri.localhost/" ||
        document.readyState !== "complete") return null;
    const cap = xs => Math.min(xs.length, 2);
    const one = xs => xs.length === 1 ? xs[0] : null;
    const all = (base, selector) => Array.from(base.querySelectorAll(selector));
    const width = window.innerWidth, height = window.innerHeight;
    if (!Number.isSafeInteger(width) || !Number.isSafeInteger(height) ||
        width < 1 || height < 1 || width > 16384 || height > 16384) return null;
    const visible = el => {
      if (!el || !el.isConnected) return false;
      const r = el.getBoundingClientRect();
      if (!Number.isFinite(r.x) || !Number.isFinite(r.y) ||
          !Number.isFinite(r.width) || !Number.isFinite(r.height) ||
          r.width <= 0 || r.height <= 0 ||
          r.left < 0 || r.top < 0 || r.right > width || r.bottom > height) return false;
      for (let p = el; p; p = p.parentElement) {
        const s = getComputedStyle(p);
        if (s.display === "none" || s.visibility !== "visible" ||
            !Number.isFinite(Number(s.opacity)) || Number(s.opacity) <= 0) return false;
      }
      const at = document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
      return at !== null && (at === el || el.contains(at));
    };
    const mains = all(document, "main");
    const main = one(mains);
    const heads = main ? all(main, "h1").filter(x => x.textContent === "Chat") : [];
    const composers = main ? all(main, 'textarea[aria-label="Message"][placeholder="Write a message..."]') : [];
    const sends = main ? all(main, 'button[aria-label="Send"]') : [];
    const answers = main ? all(main, "article > div > div[dir=auto]") : [];
    const selected = answers.filter(x => x.textContent === "Fixture selected answer 3817" &&
      x.previousElementSibling?.tagName === "P" &&
      x.previousElementSibling.textContent === "SilentExec");
    const unrelated = answers.filter(x => x.textContent === "Fixture unrelated answer 9201" ||
      x.textContent === "Fixture unrelated question");
    const selectedQuestion = answers.filter(x => x.textContent === "Fixture selected question" &&
      x.previousElementSibling?.tagName === "P" && x.previousElementSibling.textContent === "You");
    const navs = all(document, 'nav[aria-label="Workspaces"]');
    const nav = one(navs);
    const buttons = nav ? all(nav, "button") : [];
    const expected = ["Chat", "Agent", "Models", "Tools", "Settings"];
    const n = expected.map(label => buttons.filter(x => x.getAttribute("aria-label") === label));
    const navExact = buttons.length === 5 && n.every(xs => xs.length === 1);
    const current = navExact && n[0][0].getAttribute("aria-current") === "page" &&
      n.slice(1).every(xs => xs[0].getAttribute("aria-current") !== "page");
    const disabled = cap(sends.filter(x => x.disabled));
    const draftEmpty = !!one(composers) && one(composers).value === "";
    const layout = visible(one(heads)) && visible(one(composers)) &&
      visible(one(sends)) && visible(one(selected)) && visible(one(selectedQuestion)) && navExact &&
      n.every(xs => visible(xs[0]));
    return {
      main: cap(mains), heading: cap(heads), composer: cap(composers),
      send: cap(sends), disabled, selected: cap(selected), selected_question: cap(selectedQuestion),
      unrelated: cap(unrelated),
      nav: cap(navs), nav_exact: navExact, nav_current: current, draft_empty: draftEmpty,
      layout, visible: document.visibilityState === "visible", focus: document.hasFocus(),
      width, height
    };
  } catch (_) { return null; }
})()
"#;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Hold {
    Invalid, Stale, Busy, Deadline, Limit, Duplicate, Disconnected, Retired,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Observation {
    Pending,
    Ready { document_focused: bool, width: u16, height: u16 },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawObservation {
    main: u8,
    heading: u8,
    composer: u8,
    send: u8,
    disabled: u8,
    selected: u8,
    selected_question: u8,
    unrelated: u8,
    nav: u8,
    nav_exact: bool,
    nav_current: bool,
    draft_empty: bool,
    layout: bool,
    visible: bool,
    focus: bool,
    width: u16,
    height: u16,
}

fn decode(raw: &str) -> Result<Observation, Hold> {
    if raw.is_empty() || raw.len() > 2048 {
        return Err(Hold::Invalid);
    }
    let v: RawObservation = serde_json::from_str(raw).map_err(|_| Hold::Invalid)?;
    let counts = [v.main, v.heading, v.composer, v.send, v.selected, v.selected_question, v.nav];
    if counts.iter().any(|x| *x > 1) || v.unrelated != 0 ||
        v.disabled > v.send || v.nav_current && !v.nav_exact ||
        !(1..=16384).contains(&v.width) || !(1..=16384).contains(&v.height)
    {
        return Err(Hold::Invalid);
    }
    // If controls are present but contradictory, do not wait for a different state.
    if (v.send == 1 && v.disabled != 1) ||
        (v.composer == 1 && !v.draft_empty)
    {
        return Err(Hold::Invalid);
    }
    if counts.iter().all(|x| *x == 1) && v.nav_exact && v.nav_current &&
        v.layout && v.visible
    {
        Ok(Observation::Ready {
            document_focused: v.focus, width: v.width, height: v.height,
        })
    } else { Ok(Observation::Pending) }
}

const WAIT: Duration = Duration::from_millis(200);
const MAX_ATTEMPTS: usize = 20;
const FRESH: u8 = 0;
const DELIVERED: u8 = 1;
const REPEATED: u8 = 2;
const RETIRED: u8 = 3;

struct Pending {
    receipt: Receiver<Result<Observation, Hold>>,
    watch: Arc<AtomicU8>,
}

/// The fixed host callback is the only producer of decoded observations.
/// A caller must still independently hold exact native authority before invoking
/// Tauri eval_with_callback, and reprove it before interpreting Ready.
pub(crate) struct CallbackGate {
    epoch: u64,
    deadline: Instant,
    earliest: Instant,
    pending: Option<Pending>,
    watches: Vec<Arc<AtomicU8>>,
    terminal: bool,
    ready: bool,
}

impl CallbackGate {
    pub(crate) fn new(epoch: u64, now: Instant) -> Result<Self, Hold> {
        if epoch == 0 { return Err(Hold::Invalid); }
        let deadline = now.checked_add(Duration::from_secs(20)).ok_or(Hold::Invalid)?;
        Ok(Self {
            epoch, deadline, earliest: now, pending: None, watches: Vec::new(),
            terminal: false, ready: false,
        })
    }

    fn retire(&mut self) {
        self.terminal = true;
        for watch in &self.watches { watch.store(RETIRED, Ordering::SeqCst); }
        self.pending = None;
    }

    fn check(&mut self, epoch: u64, now: Instant) -> Result<(), Hold> {
        if self.terminal { return Err(Hold::Retired); }
        let error = if epoch != self.epoch { Some(Hold::Stale) }
            else if now >= self.deadline { Some(Hold::Deadline) }
            else if self.watches.iter().any(|w| w.load(Ordering::SeqCst) == REPEATED) { Some(Hold::Duplicate) }
            else { None };
        if let Some(error) = error { self.retire(); return Err(error); }
        Ok(())
    }

    pub(crate) fn begin(
        &mut self, epoch: u64, now: Instant,
    ) -> Result<impl Fn(String) + Send + 'static, Hold> {
        self.check(epoch, now)?;
        if self.ready || self.pending.is_some() || now < self.earliest {
            return Err(Hold::Busy);
        }
        if self.watches.len() >= MAX_ATTEMPTS {
            self.retire();
            return Err(Hold::Limit);
        }
        let watch = Arc::new(AtomicU8::new(FRESH));
        let (tx, rx) = sync_channel(1);
        let deadline = self.deadline;
        let callback_watch = watch.clone();
        self.watches.push(watch.clone());
        self.pending = Some(Pending { receipt: rx, watch });
        Ok(move |raw: String| {
            // Never block the UI/COM event loop or retain the raw input.
            match callback_watch.compare_exchange(FRESH, DELIVERED, Ordering::SeqCst, Ordering::SeqCst) {
                Ok(_) => {
                    let result = if Instant::now() >= deadline { Err(Hold::Deadline) }
                        else { decode(&raw) };
                    let _ = tx.try_send(result);
                }
                Err(DELIVERED) => {
                    let _ = callback_watch.compare_exchange(DELIVERED, REPEATED, Ordering::SeqCst, Ordering::SeqCst);
                }
                Err(_) => {}
            }
        })
    }

    pub(crate) fn poll(
        &mut self, epoch: u64, now: Instant,
    ) -> Result<Option<Observation>, Hold> {
        self.check(epoch, now)?;
        let pending = self.pending.as_ref().ok_or(Hold::Busy)?;
        let result = match pending.receipt.try_recv() {
            Ok(receipt) => receipt,
            Err(TryRecvError::Empty) => return Ok(None),
            Err(TryRecvError::Disconnected) => Err(Hold::Disconnected),
        };
        let state = pending.watch.load(Ordering::SeqCst);
        self.pending = None;
        if state != DELIVERED {
            self.retire();
            // A dropped, never-delivered callback has no duplicate receipt.
            // Preserve every other non-delivered state as a duplicate HOLD.
            return Err(if state == FRESH && result == Err(Hold::Disconnected) {
                Hold::Disconnected
            } else {
                Hold::Duplicate
            });
        }
        if let Err(error) = result {
            self.retire();
            return Err(error);
        }
        let observation = result?;
        self.earliest = now.checked_add(WAIT).ok_or(Hold::Invalid)?;
        self.ready = matches!(observation, Observation::Ready { .. });
        Ok(Some(observation))
    }

    /// Only after the external host has re-proved unchanged navigation and
    /// actual native owner. Does not claim native proof or GPU/render success.
    /// A late duplicate after local retirement cannot publish another result.
    pub(crate) fn finish_ready(&mut self, epoch: u64, now: Instant) -> Result<(), Hold> {
        self.check(epoch, now)?;
        if !self.ready || self.pending.is_some() { return Err(Hold::Busy); }
        // CAS each completed callback to retire its right before acceptance.
        for watch in &self.watches {
            if watch.compare_exchange(DELIVERED, RETIRED, Ordering::SeqCst, Ordering::SeqCst).is_err() {
                self.retire();
                return Err(Hold::Duplicate);
            }
        }
        self.retire();
        Ok(())
    }

    pub(crate) fn abort(&mut self) { self.retire(); }
}

impl Drop for CallbackGate {
    fn drop(&mut self) { self.retire(); }
}

#[cfg(test)]
mod tests {
    use super::*;
    const READY: &str = r#"{"main":1,"heading":1,"composer":1,"send":1,"disabled":1,"selected":1,"selected_question":1,"unrelated":0,"nav":1,"nav_exact":true,"nav_current":true,"draft_empty":true,"layout":true,"visible":true,"focus":false,"width":1050,"height":720}"#;

    #[test]
    fn strict_ready_preserves_observed_unfocused() {
        assert_eq!(decode(READY), Ok(Observation::Ready { document_focused:false,width:1050,height:720 }));
        assert_eq!(decode(&READY.replace("\"focus\":false","\"focus\":true")), Ok(Observation::Ready { document_focused:true,width:1050,height:720 }));
    }
    #[test]
    fn malformed_null_unknown_duplicate_and_double_encoded_rejected() {
        for raw in ["", "null", "{}", "[]", "true", "\"{}\"", READY.trim_end_matches('}')] {
            assert_eq!(decode(raw), Err(Hold::Invalid));
        }
        for suffix in [r#","extra":0}"#, r#","main":1}"#] {
            assert_eq!(decode(&format!("{}{}", READY.trim_end_matches('}'),suffix)), Err(Hold::Invalid));
        }
        assert_eq!(decode(&format!("{}{}", " ".repeat(2049),READY)), Err(Hold::Invalid));
    }
    #[test]
    fn contradictory_shape_and_wrong_content_rejected() {
        for (old,new) in [("\"main\":1","\"main\":2"),("\"unrelated\":0","\"unrelated\":1"),
            ("\"disabled\":1","\"disabled\":0"),("\"draft_empty\":true","\"draft_empty\":false"),
            ("\"width\":1050","\"width\":0"),("\"height\":720","\"height\":65536"),
            ("\"nav_exact\":true","\"nav_exact\":false"),("\"send\":1","\"send\":true")] {
            assert_eq!(decode(&READY.replace(old,new)),Err(Hold::Invalid));
        }
    }
    #[test]
    fn missing_or_clipped_not_ready() {
        for (old,new) in [("\"selected\":1","\"selected\":0"),("\"layout\":true","\"layout\":false"),
            ("\"visible\":true","\"visible\":false")] {
            assert_eq!(decode(&READY.replace(old,new)),Ok(Observation::Pending));
        }
    }
    #[test]
    fn single_outstanding_and_ready_retirement() {
        let now=Instant::now();
        let mut gate=CallbackGate::new(1,now).unwrap();
        let cb=gate.begin(1,now).unwrap();
        assert!(matches!(gate.begin(1,now),Err(Hold::Busy)));
        assert_eq!(gate.poll(1,now),Ok(None));
        cb(READY.to_string());
        assert!(matches!(gate.poll(1,now),Ok(Some(Observation::Ready {..}))));
        assert!(matches!(gate.begin(1,now),Err(Hold::Busy)));
        assert_eq!(gate.finish_ready(1,now),Ok(()));
        cb(READY.to_string());
        assert_eq!(gate.poll(1,now),Err(Hold::Retired));
    }
    #[test]
    fn pending_spacing_and_duplicate_old_callback_hold() {
        let now=Instant::now();
        let mut gate=CallbackGate::new(2,now).unwrap();
        let old=gate.begin(2,now).unwrap();
        old(READY.replace("\"selected\":1","\"selected\":0"));
        assert_eq!(gate.poll(2,now),Ok(Some(Observation::Pending)));
        assert!(matches!(gate.begin(2,now),Err(Hold::Busy)));
        let new=gate.begin(2,now+WAIT).unwrap();
        old(READY.to_string());
        new(READY.to_string());
        assert_eq!(gate.poll(2,now+WAIT),Err(Hold::Duplicate));
    }
    #[test]
    fn duplicate_after_ready_before_finish_holds() {
        let now=Instant::now();
        let mut gate=CallbackGate::new(3,now).unwrap();
        let cb=gate.begin(3,now).unwrap();
        cb(READY.to_string());
        assert!(matches!(gate.poll(3,now),Ok(Some(Observation::Ready {..}))));
        cb(READY.to_string());
        assert_eq!(gate.finish_ready(3,now),Err(Hold::Duplicate));
    }
    #[test]
    fn stale_epoch_deadline_and_abort_never_reissue() {
        let now=Instant::now();
        for (epoch,at,expected) in [(5,now,Hold::Stale),(4,now+Duration::from_secs(20),Hold::Deadline)] {
            let mut gate=CallbackGate::new(4,now).unwrap();
            let cb=gate.begin(4,now).unwrap();
            assert_eq!(gate.poll(epoch,at),Err(expected));
            cb(READY.to_string());
            assert!(matches!(gate.begin(4,now),Err(Hold::Retired)));
        }
        let mut gate=CallbackGate::new(4,now).unwrap();
        let cb=gate.begin(4,now).unwrap();
        gate.abort();
        cb(READY.to_string());
        assert_eq!(gate.poll(4,now),Err(Hold::Retired));
    }
    #[test]
    fn attempt_bound_and_disconnected_callback_hold() {
        let now=Instant::now();
        let mut gate=CallbackGate::new(6,now).unwrap();
        for n in 0..MAX_ATTEMPTS {
            let at=now+WAIT*n as u32;
            let cb=gate.begin(6,at).unwrap();
            cb(READY.replace("\"selected\":1","\"selected\":0"));
            assert_eq!(gate.poll(6,at),Ok(Some(Observation::Pending)));
        }
        assert!(matches!(gate.begin(6,now+WAIT*MAX_ATTEMPTS as u32),Err(Hold::Limit)));
        let mut gate=CallbackGate::new(6,now).unwrap();
        let cb=gate.begin(6,now).unwrap();
        drop(cb);
        assert_eq!(gate.poll(6,now),Err(Hold::Disconnected));
        assert!(matches!(gate.begin(6,now),Err(Hold::Retired)));
        assert_eq!(gate.poll(6,now),Err(Hold::Retired));
    }
}
