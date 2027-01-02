import React, { useEffect, useRef, useState } from "react";
import { Channel } from "@tauri-apps/api/core";
import { MessageCircle, Paperclip, Plus, Send, Square, X } from "lucide-react";
import { tauriInvoke } from "../types/tauri";

interface LocalChatMessage {
  role: "user" | "assistant";
  content: string;
}

interface AttachmentRef {
  session_id: number;
  attachment_id: number;
}
interface AttachmentMetadata {
  reference: AttachmentRef;
  basename: string;
  kind: "plain_text" | "markdown_text" | "csv_text";
  source_bytes: number;
  text_bytes: number;
}
interface AttachmentReceipt {
  reference: AttachmentRef;
  included_text_bytes: number;
  source_text_bytes: number;
}
interface LocalChatSession {
  id: number;
  title: string;
  messages: LocalChatMessage[];
  last_omitted_pairs: number;
  temporary?: boolean;
  attachments?: AttachmentMetadata[];
  last_attachment?: AttachmentReceipt | null;
}

interface Props {
  model: string;
  isArabic: boolean;
}

interface StreamTicket {
  session_id: number;
  request_id: number;
}
type StreamOutcome = "committed" | "cancelled" | "failed" | "length_limited";
interface ArchiveReceipt { session_id: number; archive_name: string; archive_directory: string; }
interface LimitedPreview { input: string; text: string; invalid: boolean; }
interface StreamReceipt {
  ticket: StreamTicket;
  outcome: StreamOutcome;
}
interface StreamResult {
  receipt: StreamReceipt;
  session: LocalChatSession;
}
interface StreamDelta {
  ticket: StreamTicket;
  sequence: number;
  text: string;
}
type StopResult =
  | { state: "accepted" | "already_requested" | "too_late" | "not_current" }
  | { state: "finished"; outcome: StreamOutcome };
type Phase = "reserving" | "streaming" | "stopping" | "committing" | "uncertain";
interface StreamRun {
  targetId: number | null;
  draft: string;
  input: string;
  model: string;
  attachment: AttachmentRef | null;
  attachmentTextBytes: number | null;
  priorMessages: readonly Readonly<LocalChatMessage>[];
  temporary: boolean;
  ticket: StreamTicket | null;
  channel?: Channel<StreamDelta>;
  watchdog?: number;
  sequence: number;
  preview: string;
  previewInvalid: boolean;
  phase: Phase;
  stopWanted: boolean;
  stopPending: boolean;
  checking: boolean;
  settling: boolean;
  failure?: string;
}
interface StreamUi {
  targetId: number | null;
  input: string;
  preview: string;
  previewInvalid: boolean;
  phase: Phase;
  hasTicket: boolean;
  stopPending: boolean;
  checking: boolean;
}

function sameTicket(left: StreamTicket | null | undefined, right: StreamTicket | null | undefined): boolean {
  return Boolean(left && right && left.session_id === right.session_id && left.request_id === right.request_id);
}
function validTicket(value: StreamTicket | null | undefined, sessionId: number): value is StreamTicket {
  return Boolean(value && Number.isSafeInteger(value.session_id) && value.session_id === sessionId &&
    Number.isSafeInteger(value.request_id) && value.request_id > 0);
}
function matchesAttachmentReceipt(candidate: LocalChatSession, run: StreamRun): boolean {
  const receipt = candidate.last_attachment;
  if (!run.attachment) return receipt == null;
  return Boolean(receipt && receipt.reference &&
    receipt.reference.session_id === run.attachment.session_id &&
    receipt.reference.attachment_id === run.attachment.attachment_id &&
    Number.isSafeInteger(receipt.included_text_bytes) && receipt.included_text_bytes > 0 &&
    Number.isSafeInteger(receipt.source_text_bytes) &&
    receipt.source_text_bytes === run.attachmentTextBytes &&
    receipt.included_text_bytes <= receipt.source_text_bytes);
}
function validOutcome(value: unknown): value is StreamOutcome {
  return value === "committed" || value === "cancelled" || value === "failed" || value === "length_limited";
}

// Intentionally independent from AgentView; ordinary chat never dispatches device actions.
export function ChatView({ model, isArabic }: Props) {
  const [sessions, setSessions] = useState<LocalChatSession[]>([]);
  const [selected, setSelected] = useState<number | null>(null);
  const [drafts, setDrafts] = useState<Record<number, string>>({});
  const [selectedAttachments, setSelectedAttachments] = useState<Record<number, number | null>>({});
  const picker = useRef<HTMLInputElement | null>(null);
  const sendButton = useRef<HTMLButtonElement | null>(null);
  const draftKey = selected ?? 0;
  const draft = drafts[draftKey] ?? "";
  const hasUnownedDraft = Boolean(drafts[0]);
  const setDraft = (value: string) => setDrafts((previous) => ({ ...previous, [draftKey]: value }));
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [historyLoaded, setHistoryLoaded] = useState(false);
  // A failed authoritative reload after native stale-baseline refusal
  // blocks only that conversation. The synchronous ref closes the event
  // boundary before React renders the disabled Send control.
  const [reloadRequired, setReloadRequired] = useState<ReadonlyMap<number, boolean>>(() => new Map());
  const reloadRequiredRef = useRef<ReadonlyMap<number, boolean>>(new Map());
  const [limitedPreviews, setLimitedPreviews] = useState<Record<number, LimitedPreview>>({});
  const [archiveReceipt, setArchiveReceipt] = useState<ArchiveReceipt | null>(null);
  const [busy, setBusy] = useState(false);
  const [trustedModel, setTrustedModel] = useState<string | null>(null);
  const [trustedFileModel, setTrustedFileModel] = useState<string | null>(null);
  const inFlight = useRef(false);
  const mounted = useRef(false);
  const activeStream = useRef<StreamRun | null>(null);
  const [streamUi, setStreamUi] = useState<StreamUi | null>(null);
  const [notice, setNotice] = useState<{ sessionId: number | null; kind: "cancelled" } | null>(null);
  const responseEnd = useRef<HTMLDivElement | null>(null);
  const t = (ar: string, en: string) => (isArabic ? ar : en);
  const session = sessions.find((item) => item.id === selected);
  const needsReload = selected !== null && reloadRequired.has(selected);
  const trusted = Boolean(model.trim()) && (session?.temporary ? trustedFileModel : trustedModel) === model;
  const limitedPreview = selected === null ? undefined : limitedPreviews[selected];
  const selectedAttachment = session?.attachments?.find((item) =>
    item.reference.attachment_id === selectedAttachments[draftKey]);

  function requireAuthoritativeReload(run: StreamRun) {
    if (run.targetId === null) return;
    const next = new Map(reloadRequiredRef.current);
    next.set(run.targetId, run.temporary);
    reloadRequiredRef.current = next;
    setReloadRequired(next);
  }

  function acknowledgeAuthoritativeReload(list: LocalChatSession[]) {
    const next = new Map(reloadRequiredRef.current);
    for (const item of list) {
      if (next.has(item.id) && next.get(item.id) === Boolean(item.temporary)) next.delete(item.id);
    }
    reloadRequiredRef.current = next;
    setReloadRequired(next);
  }

  async function refresh() {
    if (inFlight.current) return;
    inFlight.current = true;
    setLoading(true);
    setError("");
    try {
      const result = await tauriInvoke<LocalChatSession[]>("local_chat_list");
      setSessions(result);
      acknowledgeAuthoritativeReload(result);
      // The unowned composer is not part of any saved conversation. If
      // history was unavailable when it was written, keep it selected on
      // reload rather than attaching it to the newly discovered history.
      setSelected((current) => current === null && Boolean(drafts[0])
        ? null : result.some((item) => item.id === current) ? current : result[result.length - 1]?.id ?? null);
      setHistoryLoaded(true);
    } catch (err) {
      setError(String(err));
    } finally {
      setLoading(false);
      inFlight.current = false;
    }
  }

  useEffect(() => {
    mounted.current = true;
    void refresh();
    return () => {
      mounted.current = false;
      const run = activeStream.current;
      activeStream.current = null;
      if (run?.channel) run.channel.onmessage = () => {};
      if (run) clearWatchdog(run);
      // Do not mutate an unmounted workspace. A known native ticket gets an
      // explicit cancellation request, never a fabricated stopped outcome.
      if (run?.ticket) void tauriInvoke("local_chat_stream_cancel", { ticket: run.ticket }).catch(() => {});
    };
  }, []);

  useEffect(() => {
    setTrustedModel(null);
    setTrustedFileModel(null);
  }, [model]);

  useEffect(() => {
    responseEnd.current?.scrollIntoView({ block: "end" });
  }, [session?.messages.length, selected, streamUi?.preview]);

  function putSession(item: LocalChatSession, select = true) {
    setSessions((previous) => {
      const index = previous.findIndex((old) => old.id === item.id);
      if (index === -1) return [...previous, item];
      return previous.map((old) => (old.id === item.id ? item : old));
    });
    if (select) setSelected(item.id);
  }

  async function create(temporary = false) {
    if (loading || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    const fromInitialDraft = selected === null;
    try {
      const item = await tauriInvoke<LocalChatSession>(temporary ? "local_chat_temporary_new" : "local_chat_new");
      if (fromInitialDraft) {
        setDrafts((previous) => {
          // The unowned composer is reachable only until the first session
          // is selected. Transfer its latest text on confirmed creation.
          const initial = previous[0];
          if (initial === undefined) return previous;
          const next = { ...previous, [item.id]: initial };
          delete next[0];
          return next;
        });
      }
      putSession(item);
    } catch (err) {
      setError(String(err));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function importAttachment(event: React.ChangeEvent<HTMLInputElement>) {
    const file = event.currentTarget.files?.[0];
    event.currentTarget.value = "";
    const target = session;
    if (!file || !target?.temporary || loading || inFlight.current) return;
    if (!/\.(txt|md|markdown|csv)$/i.test(file.name)) {
      setError(t("الملفات المدعومة: TXT وMarkdown وCSV فقط. لا تدعم هذه الدردشة PDF أو الصور.",
        "Only TXT, Markdown and CSV are supported. PDF and image/OCR are not supported here."));
      return;
    }
    if (!file.size || file.size > 16 * 1024) {
      setError(t("الحد الأقصى 16 KiB لكل ملف غير فارغ.", "Select a non-empty file of at most 16 KiB."));
      return;
    }
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const bytes = new Uint8Array(await file.slice(0, 16 * 1024 + 1).arrayBuffer());
      if (bytes.byteLength !== file.size || bytes.byteLength > 16 * 1024) throw new Error("Invalid file size.");
      putSession(await tauriInvoke<LocalChatSession>("local_chat_attachment_add", {
        sessionId: target.id, basename: file.name, bytes: Array.from(bytes),
      }));
      // Imported files are not automatically selected for any model request.
    } catch (err) {
      setError(String(err));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function removeAttachment(reference: AttachmentRef) {
    if (!session?.temporary || loading || inFlight.current) return;
    const id = session.id;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      putSession(await tauriInvoke<LocalChatSession>("local_chat_attachment_remove", { sessionId: id, reference }));
      setSelectedAttachments((prev) => ({ ...prev, [id]: prev[id] === reference.attachment_id ? null : prev[id] }));
    } catch (err) {
      setError(String(err));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function closeTemporary() {
    if (!session?.temporary || loading || inFlight.current) return;
    const id = session.id;
    // Closing is an explicit destructive action; preserve draft and files on cancellation.
    if (!window.confirm(t("إغلاق المحادثة المؤقتة وحذف ملفاتها ورسائلها ومسودتها من ذاكرة SilentExec؟ لا يحذف ذلك سجلات Ollama أو النظام.",
      "Close this temporary conversation and discard its files, messages and draft from SilentExec memory? This does not delete any Ollama or system logs."))) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      await tauriInvoke("local_chat_temporary_close", { sessionId: id });
      const remaining = sessions.filter((item) => item.id !== id);
      setSessions(remaining);
      setSelected(remaining[remaining.length - 1]?.id ?? null);
      setDrafts((prev) => { const copy = { ...prev }; delete copy[id]; return copy; });
      setSelectedAttachments((prev) => { const copy = { ...prev }; delete copy[id]; return copy; });
      setLimitedPreviews((prev) => { const copy = { ...prev }; delete copy[id]; return copy; });
    } catch (err) {
      setError(String(err));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function archiveConversation() {
    const target = session;
    // Archiving saves the native history, not renderer-only drafts/previews.
    if (!target || target.temporary || !historyLoaded || loading || inFlight.current || draft || limitedPreview) return;
    if (!window.confirm(t("أرشفة هذه المحادثة المحفوظة؟ ستُنقل من السجل النشط إلى ملف JSON محلي خاص بالتطبيق. لا يوجد استرجاع تلقائي في هذه الواجهة.",
      "Archive this saved conversation? It will leave the active history and be retained as a local JSON file in private app data. This interface has no automatic restore."))) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    setArchiveReceipt(null);
    try {
      const receipt = await tauriInvoke<ArchiveReceipt>("local_chat_archive", { sessionId: target.id });
      if (!mounted.current) return;
      if (receipt?.session_id !== target.id || typeof receipt.archive_directory !== "string" || !receipt.archive_directory ||
        typeof receipt.archive_name !== "string" || !receipt.archive_name) throw new Error("Invalid archive receipt.");
      const remaining = sessions.filter((item) => item.id !== target.id);
      setSessions(remaining);
      setSelected(remaining[remaining.length - 1]?.id ?? null);
      setArchiveReceipt(receipt);
    } catch {
      if (!mounted.current) return;
      // An interrupted response can hide a native archive success. Do not
      // retry automatically or claim removal; require authoritative reload.
      setHistoryLoaded(false);
      setError(t("تعذر تأكيد الأرشفة. أعد تحميل السجل للتحقق؛ لا تعِد الأرشفة تلقائيًا.",
        "Archive could not be confirmed. Reload history to verify; do not retry automatically."));
    } finally {
      inFlight.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  const pending = streamUi && streamUi.targetId === selected ? streamUi : null;
  const visibleNotice = notice?.sessionId === selected ? notice?.kind : null;

  function isCurrent(run: StreamRun) {
    return mounted.current && activeStream.current === run;
  }

  function publish(run: StreamRun) {
    if (!isCurrent(run)) return;
    setStreamUi({
      targetId: run.targetId, input: run.input, preview: run.preview,
      previewInvalid: run.previewInvalid, phase: run.phase,
      hasTicket: run.ticket !== null, stopPending: run.stopPending,
      checking: run.checking || run.settling,
    });
  }

  function clearWatchdog(run: StreamRun) {
    if (run.watchdog !== undefined) {
      window.clearTimeout(run.watchdog);
      run.watchdog = undefined;
    }
  }

  function finish(run: StreamRun) {
    if (!isCurrent(run)) return;
    if (run.channel) run.channel.onmessage = () => {};
    clearWatchdog(run);
    activeStream.current = null;
    setStreamUi(null);
    inFlight.current = false;
    setBusy(false);
  }

  // Only the exact native ticket's receipt can establish a terminal outcome.
  // Channel messages are provisional, not acknowledgments of a saved turn.
  async function applyReceipt(run: StreamRun, receipt: StreamReceipt, returned?: LocalChatSession) {
    if (!isCurrent(run) || run.settling || !sameTicket(run.ticket, receipt?.ticket) ||
      !validOutcome(receipt?.outcome)) return false;
    run.settling = true;
    if (receipt.outcome === "committed") {
      run.phase = "committing";
      publish(run);
      try {
        const committedOffset = run.priorMessages.length;
        const committedEnd = committedOffset + 2;
        const matches = (candidate: LocalChatSession | undefined, authoritativeReload = false) => Boolean(candidate &&
          candidate.id === run.targetId && Boolean(candidate.temporary) === run.temporary &&
          matchesAttachmentReceipt(candidate, run) &&
          Array.isArray(candidate.messages) &&
          (candidate.messages.length === committedEnd ||
            // Only saved native history can have grown in another instance
            // after this ticket committed. A returned DTO or temporary
            // attachment session still needs its exact original length.
            (authoritativeReload && !run.temporary && !run.attachment &&
              candidate.messages.length > committedEnd &&
              (candidate.messages.length - committedEnd) % 2 === 0 &&
              candidate.messages.slice(committedEnd).every((later, index) =>
                later?.role === (index % 2 === 0 ? "user" : "assistant") &&
                typeof later.content === "string" && later.content.trim()))) &&
          run.priorMessages.every((prior, index) => candidate.messages[index]?.role === prior.role &&
            candidate.messages[index]?.content === prior.content) &&
          candidate.messages[committedOffset]?.role === "user" &&
          candidate.messages[committedOffset]?.content === run.input &&
          candidate.messages[committedOffset + 1]?.role === "assistant" &&
          typeof candidate.messages[committedOffset + 1]?.content === "string" &&
          candidate.messages[committedOffset + 1].content.trim());
        let item = matches(returned) ? returned : undefined;
        let authoritativeReload = false;
        // A lost/mismatched result is never reconstructed from streamed text.
        // Reload the native authoritative history using the confirmed receipt.
        if (!item) {
          const list = await tauriInvoke<LocalChatSession[]>("local_chat_list");
          item = list.find((candidate) => candidate.id === run.targetId);
          authoritativeReload = true;
        }
        if (!isCurrent(run)) return false;
        if (!item || !matches(item, authoritativeReload)) throw new Error("Confirmed complete exchange not found.");
        const id = item.id;
        putSession(item, false);
        setDrafts((previous) => previous[id] === run.draft ? { ...previous, [id]: "" } : previous);
        setSelectedAttachments((previous) => previous[id] === run.attachment?.attachment_id
          ? { ...previous, [id]: null } : previous);
        setError("");
        setNotice(null);
        finish(run);
      } catch (err) {
        if (!isCurrent(run)) return false;
        run.phase = "uncertain";
        setError(t("تأكيد الحفظ وصل، لكن تعذرت إعادة قراءة السجل. تحقق من الطلب؛ لا ترسل الرسالة مجددًا.",
          "Commit was confirmed, but history could not be reloaded. Check the request; do not resend."));
      } finally {
        run.settling = false;
        publish(run);
      }
      return true;
    }
    // Failed/cancelled/length-limited receipts do not consume draft or file selection.
    if (receipt.outcome === "length_limited") {
      if (run.targetId !== null) setLimitedPreviews((previous) => ({ ...previous, [run.targetId!]: {
        input: run.input, text: run.preview, invalid: run.previewInvalid,
      } }));
      setError("");
      setNotice(null);
    } else if (receipt.outcome === "cancelled") {
      setError("");
      setNotice({ sessionId: run.targetId, kind: "cancelled" });
    } else {
      setNotice(null);
      setError(run.failure || t("تعذر إكمال الطلب. بقيت المسودة دون حفظ رد.", "The request failed. Your draft was kept; no reply was saved."));
    }
    finish(run);
    return true;
  }

  async function checkRequest(run: StreamRun, markUnknown = false) {
    // A healthy reserve/start is not uncertain. Native reconcile may reject
    // while the active worker owns its store lock; never stop a good preview
    // just because a nonterminal status poll would find that lock busy.
    if (!isCurrent(run) || !run.ticket || run.settling ||
      run.phase === "reserving" || run.phase === "streaming") return;
    if (run.checking) return;
    run.checking = true;
    publish(run);
    try {
      const ticket = run.ticket;
      const receipt = await tauriInvoke<StreamReceipt | null>("local_chat_stream_receipt", { ticket });
      if (!isCurrent(run)) return;
      if (receipt && await applyReceipt(run, receipt)) return;
      // A retained owned process may block new operations until its actual
      // exit is verified. Reconcile only this ticket, never another request.
      const reconciled = await tauriInvoke<StreamReceipt | null>("local_chat_stream_reconcile", { ticket });
      if (!isCurrent(run)) return;
      if (reconciled && await applyReceipt(run, reconciled)) return;
      if (markUnknown && run.phase === "uncertain") {
        setError(t("لم يتأكد انتهاء الطلب. تحقق من حالته قبل إعادة الإرسال.",
          "The request outcome is not confirmed. Check its status before resending."));
      }
    } catch {
      if (isCurrent(run) && markUnknown && run.phase === "uncertain") {
        setError(t("تعذر التحقق من حالة الطلب. حاول التحقق مجددًا قبل إعادة الإرسال.",
          "Could not verify the request state. Check again before resending."));
      }
    } finally {
      run.checking = false;
      publish(run);
    }
  }

  async function requestStop(run: StreamRun) {
    if (!isCurrent(run) || run.stopPending || run.settling) return;
    run.stopWanted = true;
    run.phase = "stopping";
    publish(run);
    // During reservation, remember Stop and cancel the exact returned ticket
    // before start. There is no native ticket to cancel until it arrives.
    if (!run.ticket) return;
    run.stopPending = true;
    publish(run);
    try {
      const ticket = run.ticket;
      const result = await tauriInvoke<StopResult>("local_chat_stream_cancel", { ticket });
      if (!isCurrent(run)) return;
      if (result.state === "finished") {
        await applyReceipt(run, { ticket, outcome: result.outcome });
      } else if (result.state === "too_late") {
        run.phase = "committing";
      } else if (result.state === "accepted" || result.state === "already_requested") {
        // Accepted means Stop requested, not remote-model inference stopped.
        run.phase = "stopping";
      } else {
        run.phase = "uncertain";
      }
      // Reserved cancellation may already be terminal; active cancellation
      // waits for the actual child cleanup result or later user recheck.
      if (isCurrent(run)) await checkRequest(run, result.state === "not_current");
    } catch {
      if (isCurrent(run)) {
        run.phase = "uncertain";
        setError(t("تعذر تأكيد طلب الإيقاف. تحقق من حالة الطلب.", "Stop could not be confirmed. Check the request status."));
      }
    } finally {
      run.stopPending = false;
      publish(run);
    }
  }

  async function send(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    // Only the currently mounted, enabled Send button may submit. Stop is
    // a different control; a cancellation must never become an implicit
    // submit after its receipt unlocks the draft during click activation.
    const submitter = (event.nativeEvent as SubmitEvent).submitter;
    if (!sendButton.current || submitter !== sendButton.current || sendButton.current.disabled) return;
    const input = draft.trim();
    if (loading || inFlight.current || !input || !trusted ||
      (selected !== null && reloadRequiredRef.current.has(selected))) return;
    if (new TextEncoder().encode(input).length > 2048) {
      setError(t("الرسالة طويلة جدًا. الحد 2 KiB.", "Message is too long (2 KiB limit)."));
      return;
    }
    // The exact ordinary messages are already renderer-visible. Bound the
    // IPC baseline by the native history limit; no attachment source bytes,
    // paths, or another conversation are included.
    const priorMessages = (session?.messages ?? []).map(({ role, content }) => ({ role, content }));
    if (new TextEncoder().encode(JSON.stringify(priorMessages)).length > 8 * 1024 * 1024) {
      setError(t("سجل المحادثة أكبر من الحد المدعوم. أعد تحميل السجل.", "Conversation history exceeds the supported size. Reload history."));
      return;
    }
    // Beginning another explicit request replaces the unsaved preview for
    // this conversation; the retained draft and selected file are unchanged.
    if (selected !== null) setLimitedPreviews((previous) => { const copy = { ...previous }; delete copy[selected]; return copy; });
    const run: StreamRun = {
      targetId: session?.id ?? null, draft, input, model,
      attachment: session?.temporary ? (selectedAttachment?.reference ?? null) : null,
      attachmentTextBytes: session?.temporary ? (selectedAttachment?.text_bytes ?? null) : null,
      // Capture an independent append-only prefix before reserving. An old
      // DTO may have the same question, file and byte receipt as this turn.
      priorMessages,
      temporary: Boolean(session?.temporary),
      ticket: null, sequence: 0, preview: "", previewInvalid: false, phase: "reserving",
      stopWanted: false, stopPending: false, checking: false, settling: false,
    };
    activeStream.current = run;
    inFlight.current = true;
    setBusy(true);
    setError("");
    setNotice(null);
    publish(run);
    try {
      const target = session ?? (await tauriInvoke<LocalChatSession>("local_chat_new"));
      if (!isCurrent(run)) return;
      run.targetId = target.id;
      if (Boolean(target.temporary) !== run.temporary) throw new Error("Unexpected conversation kind.");
      if (!session) {
        setDrafts((previous) => ({ ...previous, 0: "", [target.id]: run.draft }));
        putSession(target);
      }
      if (run.stopWanted) {
        // No reservation or model start was issued.
        finish(run);
        return;
      }
      publish(run);
      const ticket = await tauriInvoke<StreamTicket>("local_chat_stream_reserve", {
        sessionId: target.id, input: run.input, selectedModel: run.model,
        trustedOllama: trusted, attachment: run.attachment,
        expectedMessages: run.priorMessages,
      });
      if (!validTicket(ticket, target.id)) throw new Error("Invalid native stream ticket.");
      if (!isCurrent(run)) {
        // Reservation response arrived after unmount; do not start it.
        void tauriInvoke("local_chat_stream_cancel", { ticket }).catch(() => {});
        return;
      }
      run.ticket = ticket;
      if (run.stopWanted) {
        await requestStop(run);
        return;
      }
      run.phase = "streaming";
      const channel = new Channel<StreamDelta>((delta) => {
        if (!isCurrent(run) || run.stopWanted || run.settling || run.phase !== "streaming" ||
          run.previewInvalid || !sameTicket(delta?.ticket, ticket)) return;
        if (!Number.isSafeInteger(delta.sequence) || delta.sequence !== run.sequence + 1 ||
          typeof delta.text !== "string" ||
          new TextEncoder().encode(run.preview + delta.text).length > 8192) {
          run.previewInvalid = true;
          run.preview = "";
        } else {
          run.sequence = delta.sequence;
          run.preview += delta.text;
        }
        publish(run);
      });
      run.channel = channel;
      publish(run);
      // Native work has a 120s budget plus child-cleanup time; a lost
      // final IPC response may otherwise look like a healthy stream forever.
      // This renderer watchdog only enables recovery. It proves no native
      // timeout, cancellation, or commit, and never starts another request.
      run.watchdog = window.setTimeout(() => {
        if (!isCurrent(run) || !sameTicket(run.ticket, ticket) || run.settling || run.phase !== "streaming") return;
        run.phase = "uncertain";
        setError(t("لم يصل رد نهائي خلال نافذة الانتظار المحلية المتوقعة. تحقق من الطلب أو اطلب الإيقاف؛ لا تعِد الإرسال.",
          "No final response arrived within the expected local wait. Check the request or request Stop; do not resend."));
        publish(run);
      }, 135_000);
      const result = await tauriInvoke<StreamResult>("local_chat_stream_start", { ticket, channel });
      clearWatchdog(run);
      if (!isCurrent(run)) return;
      if (!await applyReceipt(run, result?.receipt, result?.session)) {
        // Only an absent/invalid final result, not a healthy stream, can
        // enter recovery. Do not overwrite a concurrent receipt settlement.
        if (isCurrent(run) && !run.settling) {
          run.phase = "uncertain";
          publish(run);
          await checkRequest(run, true);
        }
      }
    } catch (err) {
      clearWatchdog(run);
      if (!isCurrent(run)) return;
      run.failure = String(err);
      if (run.ticket) {
        if (!run.settling) {
          run.phase = "uncertain";
          publish(run);
          await checkRequest(run, true);
        }
      } else if (run.failure === "LOCAL_CHAT_HISTORY_STALE") {
        // Native compares the exact renderer prefix against its own
        // reservation snapshot before creating a ticket. This specific
        // refusal proves no model start or new reservation was issued.
        // Refresh from the authoritative list, but never auto-reserve or
        // consume the draft/attachment even if the intervening turn matches.
        try {
          const list = await tauriInvoke<LocalChatSession[]>("local_chat_list");
          if (!isCurrent(run)) return;
          const current = list.find((item) => item.id === run.targetId);
          if (!current || Boolean(current.temporary) !== run.temporary) throw new Error("Conversation no longer available.");
          setSessions(list);
          acknowledgeAuthoritativeReload(list);
          setHistoryLoaded(true);
          setError(t("تغيّر سجل المحادثة، وتم تحديثه. بقيت مسودتك؛ راجع السجل ثم أرسل مجددًا إن أردت.",
            "Conversation history changed and was reloaded. Your draft was kept; review the history before sending again."));
        } catch (_) {
          if (!isCurrent(run)) return;
          requireAuthoritativeReload(run);
          setHistoryLoaded(false);
          setError(t("تغيّر سجل المحادثة ولم يبدأ الطلب. أعد تحميل السجل قبل الإرسال.",
            "Conversation history changed; no request started. Reload history before sending."));
        }
        finish(run);
      } else {
        // A reservation may have been created although its response was
        // lost. No start was sent; native expiry will clear it. No retry.
        setError(run.failure + " " + t("لم يبدأ الاستدلال؛ ربما يلزم انتظار انتهاء الحجز قبل المحاولة التالية.",
          "No model start was sent; the reservation may need to expire before another attempt."));
        finish(run);
      }
    }
  }

  return (
    <div className="chat-workspace flex h-full min-h-0">
      <aside className="chat-history shrink-0 border-e border-borderSubtle bg-card/50 p-3 overflow-y-auto">
        <button
          type="button"
          disabled={loading || busy}
          onClick={() => void create()}
          aria-label={t("محادثة جديدة", "New conversation")}
          className="chat-new-conversation w-full rounded-xl bg-sky-500/15 border border-sky-500/30 text-sky-300 px-3 py-2.5 flex items-center gap-2 text-sm font-medium disabled:opacity-50"
        >
          <Plus className="w-4 h-4" aria-hidden="true" />
          <span className="chat-new-label">{t("محادثة جديدة", "New conversation")}</span>
        </button>
        <h2 className="chat-history-heading mt-5 mb-2 px-2 text-xs text-slate-400 font-medium">
          {t("سجل المحادثات المحلية", "Local conversations")}
        </h2>
        <select
          className="chat-history-compact min-w-0 flex-1 rounded-lg border border-borderSubtle bg-card px-3 py-2 text-sm text-slate-100 disabled:opacity-60"
          aria-label={t("سجل المحادثات المحلية", "Local conversations")}
          disabled={loading || busy || sessions.length === 0}
          value={selected ?? ""}
          onChange={(event) => {
            if (event.target.value === "" && hasUnownedDraft) {
              setSelected(null);
              setError("");
              return;
            }
            const id = Number(event.target.value);
            if (!sessions.some((item) => item.id === id)) return;
            setSelected(id);
            setError("");
          }}
        >
          {hasUnownedDraft
            ? <option value="">{t("مسودة محادثة جديدة", "New conversation draft")}</option>
            : !selected && <option value="">{t("اختر محادثة", "Choose conversation")}</option>}
          {sessions.slice().reverse().map((item) => (
            <option key={item.id} value={item.id}>
              {item.temporary ? t("[مؤقتة] ", "[Temporary] ") : ""}{item.title || t("محادثة بدون عنوان", "Untitled conversation")}
            </option>
          ))}
        </select>
        <div className="chat-history-list space-y-1">
        {hasUnownedDraft && sessions.length > 0 && (
          <button type="button" disabled={loading || busy}
            aria-current={selected === null ? "true" : undefined}
            onClick={() => { setSelected(null); setError(""); }}
            className={"w-full rounded-lg px-3 py-2 text-sm text-start truncate disabled:opacity-60 " +
              (selected === null ? "bg-slate-800 text-slate-100" : "text-slate-400 hover:bg-slate-800/50")}>
            {t("مسودة محادثة جديدة", "New conversation draft")}
          </button>
        )}
        {sessions.slice().reverse().map((item) => (
          <button
            type="button"
            disabled={busy}
            key={item.id}
            aria-current={item.id === selected ? "true" : undefined}
            onClick={() => {
              setSelected(item.id);
              setError("");
            }}
            className={"w-full rounded-lg px-3 py-2 text-sm text-start truncate disabled:opacity-60 " +
              (item.id === selected ? "bg-slate-800 text-slate-100" : "text-slate-400 hover:bg-slate-800/50")}
          >
            {item.temporary ? t("[مؤقتة] ", "[Temporary] ") : ""}{item.title || t("محادثة بدون عنوان", "Untitled conversation")}
          </button>
        ))}
        </div>
      </aside>
      <section className="flex flex-col flex-1 min-w-0 min-h-0">
        <header className="workspace-header border-b border-borderSubtle flex items-center justify-between gap-3">
          <div className="min-w-0">
            <h1 className="font-semibold text-slate-100">{t("الدردشة", "Chat")}</h1>
            <p className="text-xs text-slate-400">{t("اتصال Ollama محلي • بدون أدوات الوكيل", "Loopback Ollama • no agent tools")}</p>
          </div>
          <div className="max-w-[48%] truncate rounded-lg border border-borderSubtle px-3 py-1.5 text-xs text-slate-300" dir="ltr" title={model}>
            {model || t("لم يُحدّد نموذج", "No model selected")}
          </div>
        </header>
        <div className="workspace-content flex-1 min-h-0 overflow-y-auto py-5">
          {loading ? (
            <p role="status" className="text-sm text-slate-400">{t("جار تحميل السجل...", "Loading history...")}</p>
          ) : !session?.messages.length && !pending && !limitedPreview ? (
            <div className="h-full flex flex-col justify-center items-center text-center gap-3 text-slate-400">
              <div className="status-orb"><MessageCircle className="w-8 h-8" aria-hidden="true" /></div>
              <h2 className="text-xl font-semibold text-slate-100">{t("كيف أساعدك؟", "How can I help?")}</h2>
              <p className="text-sm max-w-md">{t("ابدأ محادثة نصية مع نموذج مثبت في Ollama على جهازك.", "Start a text conversation with a model installed in Ollama on this computer.")}</p>
            </div>
          ) : (
            <div className="max-w-3xl mx-auto space-y-5">
              {session?.messages.map((message, index) => (
                <article key={index} className={message.role === "user" ? "flex justify-end" : ""}>
                  <div className={"rounded-2xl px-4 py-3 whitespace-pre-wrap break-words text-sm leading-relaxed " +
                    (message.role === "user" ? "max-w-[85%] bg-sky-500/15 text-slate-100" : "text-slate-200")}>
                    <p className="text-xs font-semibold text-slate-400 mb-2">{message.role === "user" ? t("أنت", "You") : "SilentExec"}</p>
                    <div dir="auto">{message.content}</div>
                  </div>
                </article>
              ))}
              {pending && (
                <div className="space-y-3" aria-label={t("رد مؤقت غير محفوظ", "Provisional unsaved reply")}>
                  <article className="flex justify-end">
                    <div className="max-w-[85%] rounded-2xl border border-sky-500/30 bg-sky-500/10 px-4 py-3 whitespace-pre-wrap break-words text-sm text-slate-100">
                      <p className="mb-2 text-xs text-slate-400">{t("أنت · قيد الإرسال، غير محفوظة", "You · in progress, not saved")}</p>
                      <div dir="auto">{pending.input}</div>
                    </div>
                  </article>
                  <article className="rounded-2xl border border-borderSubtle px-4 py-3 text-sm leading-relaxed text-slate-200">
                    <p className="mb-2 text-xs font-semibold text-slate-400">{t("SilentExec · معاينة غير محفوظة", "SilentExec · unsaved preview")}</p>
                    <div dir="auto" className="whitespace-pre-wrap break-words">
                      {pending.previewInvalid ? t("المعاينة غير مكتملة. انتظر النتيجة النهائية.", "Preview unavailable. Wait for the final result.")
                        : pending.preview || t("بانتظار الاستجابة...", "Waiting for response...")}
                    </div>
                  </article>
                </div>
              )}
              {limitedPreview && !pending && (
                <article className="rounded-2xl border border-amber-500/40 px-4 py-3 text-sm space-y-3 text-slate-200" aria-label={t("رد غير محفوظ بلغ الحد", "Unsaved reply reached limit")}>
                  <p role="status" className="font-semibold text-amber-200">{t("بلغ الرد حد الإخراج؛ لم تُحفظ الرسالة أو الرد. بقيت المسودة والملف المحدد كما هما.",
                    "Response limit reached; neither message nor reply was saved. Your draft and selected file were kept.")}</p>
                  <p dir="auto" className="whitespace-pre-wrap break-words text-slate-400">{limitedPreview.input}</p>
                  {!limitedPreview.invalid && limitedPreview.text ? (
                    <label className="block">{t("معاينة غير محفوظة؛ حدد النص لنسخه", "Unsaved preview; select text to copy")}
                      <textarea readOnly dir="auto" rows={4} value={limitedPreview.text} aria-label={t("نص المعاينة غير المحفوظة", "Unsaved preview text")}
                        className="mt-2 w-full resize-y rounded-lg border border-borderSubtle bg-card p-2 text-slate-100" />
                    </label>
                  ) : <p>{t("المعاينة غير متاحة أو غير مكتملة.", "Preview unavailable or incomplete.")}</p>}
                  <button type="button" onClick={() => { if (selected !== null) setLimitedPreviews((previous) => { const copy = { ...previous }; delete copy[selected]; return copy; }); }}
                    className="rounded-lg border border-borderSubtle px-3 py-2 text-xs">{t("إغلاق المعاينة غير المحفوظة", "Dismiss unsaved preview")}</button>
                </article>
              )}
              <div ref={responseEnd} />
            </div>
          )}
        </div>
        <form onSubmit={send} className={"workspace-composer shrink-0 " + (session?.temporary ? "!py-2" : "")}>
          <div className="max-w-3xl mx-auto min-w-0">
            <div className={session?.temporary ? "max-h-[min(28vh,14rem)] overflow-y-auto overflow-x-hidden overscroll-contain pe-1" : ""}
              tabIndex={session?.temporary ? 0 : undefined}
              role={session?.temporary ? "region" : undefined}
              aria-label={session?.temporary ? t("إعدادات الملفات والثقة", "Files and model trust") : undefined}>
            {error && (
              <div role="alert" className="mb-3 rounded-xl border border-rose-500/40 px-3 py-2 text-sm text-rose-200">
                {error}
              </div>
            )}
            {archiveReceipt && <div role="status" className="mb-3 rounded-xl border border-borderSubtle px-3 py-2 text-xs text-slate-200 break-all">
              <p>{t("تمت الأرشفة في ملف JSON محلي:", "Archived to a local JSON file:")}</p>
              <p dir="ltr" className="select-all">{archiveReceipt.archive_directory}{archiveReceipt.archive_directory.endsWith("\\") || archiveReceipt.archive_directory.endsWith("/") ? "" : "/"}{archiveReceipt.archive_name}</p>
              <button type="button" onClick={() => setArchiveReceipt(null)} className="underline">{t("إغلاق", "Dismiss")}</button>
            </div>}
            {!historyLoaded && !loading && (
              <div role="status" className="mb-3 rounded-xl border border-amber-500/40 px-3 py-2 text-sm text-amber-200">
                {t("لم يكتمل تحميل السجل المحلي. قد توجد محادثات أخرى محفوظة.", "Local history is not fully loaded. Other saved conversations may exist.")}
                <button type="button" disabled={busy} onClick={() => void refresh()} className="ms-2 underline disabled:opacity-50">{t("إعادة تحميل السجل", "Reload history")}</button>
              </div>
            )}
            {session?.temporary ? (
              <div className="mb-3 rounded-xl border border-amber-500/40 p-3 text-xs space-y-2 text-amber-200">
                <p>{t("لا يحفظ SilentExec المحادثات المؤقتة في سجل الدردشة. قد يحتفظ Ollama أو النظام بسجلات؛ لا يزيلها إغلاق المحادثة.",
                  "SilentExec does not save temporary sessions to its chat history. Ollama or the operating system may retain logs; closing this chat does not erase them.")}</p>
                <div className="flex flex-wrap gap-2 items-center">
                  <button type="button" disabled={loading || busy || (session.attachments?.length ?? 0) >= 4}
                    onClick={() => picker.current?.click()} className="rounded-lg border border-borderSubtle px-3 py-2 text-slate-100 disabled:opacity-50 flex gap-2 items-center">
                    <Paperclip className="w-4 h-4" aria-hidden="true" />{t("إضافة ملف نصي", "Add text file")}
                  </button>
                  <input ref={picker} type="file" accept=".txt,.md,.markdown,.csv" className="hidden"
                    aria-label={t("اختر ملفًا نصيًا", "Choose text file")} onChange={(event) => void importAttachment(event)} />
                  <button type="button" disabled={loading || busy} onClick={() => void closeTemporary()}
                    className="rounded-lg px-3 py-2 border border-borderSubtle text-slate-300 disabled:opacity-50">
                    {t("إغلاق المحادثة المؤقتة", "Close temporary chat")}
                  </button>
                </div>
                {Boolean(session.attachments?.length) && (
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 min-w-0">
                    {session.attachments?.map((item) => (
                      <div key={item.reference.attachment_id} className="flex gap-1 items-center min-w-0 max-w-full rounded-lg border border-borderSubtle">
                        <button type="button" disabled={busy} aria-pressed={selectedAttachment?.reference.attachment_id === item.reference.attachment_id}
                          className="px-2 py-2 text-start min-w-0 flex-1 flex items-center gap-1 text-slate-100 aria-pressed:bg-sky-600/40"
                          aria-label={item.basename + " (" + item.source_bytes + " B)"} title={item.basename}
                          onClick={() => setSelectedAttachments((prev) => ({ ...prev, [session.id]:
                            prev[session.id] === item.reference.attachment_id ? null : item.reference.attachment_id }))}>
                          <span dir="auto" className="truncate min-w-0">{item.basename}</span>
                          <span dir="ltr" className="shrink-0 text-slate-400">({item.source_bytes} B)</span>
                        </button>
                        <button type="button" disabled={busy} onClick={() => void removeAttachment(item.reference)}
                          className="p-2 shrink-0" aria-label={t("إزالة ", "Remove ") + item.basename}><X className="w-4 h-4" aria-hidden="true" /></button>
                      </div>
                    ))}
                  </div>
                )}
                <p>{selectedAttachment ? t("سيُرسل جزء من نص الملف المحدد إلى خادم Ollama في الطلب التالي فقط، وفق ميزانية السياق.", "Selected raw file text will be sent to your Ollama server for the next request only, within the context budget.")
                  : t("اختر ملفًا لإرسال نصه إلى Ollama في الطلب التالي؛ وللمتابعة اختر الملف نفسه مجددًا. قد يُختصر النص.", "Choose a file for the next request to Ollama; select it again for a follow-up. Text may be truncated.")}</p>
                <p>{t("إلغاء تحديد الملف أو إزالته يمنع إدراج نصه مباشرةً في الطلبات التالية. قد تبقى الاقتباسات السابقة في سجل المحادثة المؤقتة وتُرسل ضمن سياق الرسائل. أغلق المحادثة للتخلص من هذا السياق في SilentExec.",
                  "Deselecting or removing a file stops direct inclusion of its raw text in later requests. Earlier quotes may remain in chat history and be sent as conversation context. Close the temporary chat to discard that context in SilentExec.")}</p>
                {session.last_attachment && <p role="status">{t("نص الملف المرسل في آخر طلب (بايت): ", "File text included in the last request (bytes): ")}
                  {session.last_attachment.included_text_bytes}/{session.last_attachment.source_text_bytes}</p>}
              </div>
            ) : (
              <div className="mb-3 flex flex-wrap items-center gap-2">
                <button type="button" disabled={loading || busy} onClick={() => void create(true)}
                  className="rounded-lg border border-borderSubtle px-3 py-2 text-xs text-slate-200 disabled:opacity-50 flex gap-2 items-center">
                  <Paperclip className="w-4 h-4" aria-hidden="true" />{t("محادثة ملفات مؤقتة", "Temporary file chat")}
                </button>
                {session && <button type="button" disabled={loading || busy || !historyLoaded || Boolean(draft) || Boolean(limitedPreview)}
                  onClick={() => void archiveConversation()} className="rounded-lg border border-borderSubtle px-3 py-2 text-xs text-slate-200 disabled:opacity-50"
                  title={draft || limitedPreview ? t("احفظ أو امسح المسودة والمعاينة أولاً", "Copy or clear the draft and unsaved preview first") : undefined}>
                  {t("أرشفة المحادثة", "Archive conversation")}
                </button>}
                <span className="text-xs text-slate-400">{t("منفصلة؛ لا يحفظ SilentExec المحادثة المؤقتة في سجل الدردشة. قد يحتفظ Ollama أو النظام بسجلات.", "Separate; SilentExec does not save temporary sessions to chat history. Ollama or the operating system may retain logs.")}</span>
              </div>
            )}
            <label className="mb-3 flex items-start gap-2 text-xs text-slate-400">
              <input type="checkbox" checked={trusted} disabled={loading || busy || !model.trim()}
                onChange={(event) => (session?.temporary ? setTrustedFileModel : setTrustedModel)(event.target.checked ? model : null)}
                className="mt-0.5 accent-sky-500" />
              <span>{t(
                session?.temporary ? "أثق بخادم Ollama المحلي في التعامل مع نص الملف المحدد وسياق المحادثة، وعطّلت ميزاته السحابية. الاتصال المحلي وحده لا يثبت الاستدلال دون إنترنت." :
                "أثق بخادم Ollama على هذا الجهاز وعطّلت ميزاته السحابية. الاتصال المحلي وحده لا يثبت أن الاستدلال دون إنترنت.",
                session?.temporary ? "I trust my local Ollama server with selected file text and chat context, and have disabled its cloud features. Loopback alone does not prove offline inference." :
                "I trust the Ollama server on this computer and have disabled its cloud features. A loopback connection alone does not prove offline inference."
              )}</span>
            </label>
            {Boolean(session?.last_omitted_pairs) && (
              <p role="status" className="mb-3 text-xs text-amber-300">
                {t(
                  session?.temporary ? "السياق محدود: محادثات سابقة لم تُرسل في الطلب الأخير؛ محتفظ بها مؤقتًا في SilentExec:" : "السياق محدود: لم يُرسل هذا العدد من المحادثات السابقة في آخر رد، لكن سجلها محفوظ:",
                  session?.temporary ? "Context limited: earlier exchanges omitted from the last model request (retained temporarily in SilentExec):" : "Context limited: earlier exchanges omitted from the last model request (history is still saved):"
                )} {session?.last_omitted_pairs}
              </p>
            )}
            </div>
            {streamUi && (
              <div className="flex items-start justify-between gap-2 mb-2 min-w-0">
                <p role="status" className="text-xs text-slate-400 min-w-0">
                  {streamUi.phase === "reserving" ? t("جار تجهيز الطلب المحلي...", "Preparing local request...")
                    : streamUi.phase === "stopping" ? t("تم طلب الإيقاف؛ بانتظار التأكيد. لا يعني توقف استدلال Ollama.", "Stop requested; awaiting confirmation. This does not prove Ollama inference stopped.")
                    : streamUi.phase === "committing" ? t("بانتظار الحفظ أو إعادة قراءة النتيجة...", "Awaiting commit or reloading result...")
                    : streamUi.phase === "uncertain" ? t("حالة غير مؤكدة؛ تحقق قبل إعادة الإرسال.", "Outcome uncertain; check before resending.")
                    : t("جار استقبال معاينة محلية...", "Receiving local preview...")}
                </p>
                {streamUi.hasTicket && streamUi.phase !== "reserving" && streamUi.phase !== "streaming" && <button type="button" disabled={streamUi.checking}
                  onClick={() => { const run = activeStream.current; if (run) void checkRequest(run, run.phase === "uncertain"); }}
                  className="shrink-0 rounded-lg border border-borderSubtle px-2 py-1 text-xs text-slate-200 disabled:opacity-50">
                  {t("تحقق من الطلب", "Check request")}
                </button>}
              </div>
            )}
            {!streamUi && visibleNotice && <p role="status" className="text-xs mb-2 text-slate-400">
              {t("تأكد إلغاء الطلب المحلي قبل الحفظ؛ قد يستمر استدلال Ollama.", "Local request cancellation confirmed before saving; Ollama inference may continue.")}
            </p>}
            {busy && !streamUi && <p role="status" className="text-xs mb-2 text-slate-400">{t("جار معالجة المحادثة...", "Working on conversation...")}</p>}
            {session?.temporary && (
              <div className="flex items-center justify-between gap-2 min-w-0 my-1 text-xs text-amber-200">
                <span className="shrink-0 max-w-[70%] truncate">{t("مؤقتة · لا حفظ في سجل SilentExec", "Temporary · no chat-history save")}</span>
                <span className="truncate min-w-0" dir="auto" title={selectedAttachment?.basename}>
                  {!trusted ? t("يلزم تأكيد ثقة Ollama", "Ollama trust required") : selectedAttachment ? selectedAttachment.basename : t("لا ملف محدد", "No file selected")}
                </span>
              </div>
            )}
            <div className="flex gap-2 items-end rounded-2xl border border-borderSubtle bg-card px-3 py-2.5">
              <textarea
                dir="auto"
                rows={2}
                value={draft}
                disabled={loading || busy}
                aria-label={t("رسالة", "Message")}
                onChange={(event) => setDraft(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) {
                    event.preventDefault();
                    const button = sendButton.current;
                    if (button && !button.disabled) event.currentTarget.form?.requestSubmit(button);
                  }
                }}
                placeholder={t("اكتب رسالتك...", "Write a message...")}
                className="min-w-0 flex-1 resize-none bg-transparent text-sm text-slate-100 outline-none"
              />
              {streamUi ? (
                <button key="stream-stop" type="button"
                  disabled={streamUi.stopPending || streamUi.phase === "committing" || (streamUi.phase === "stopping" && !streamUi.hasTicket)}
                  aria-label={t("إيقاف", "Stop")}
                  onClick={(event) => {
                    // Cancel click activation before any async state change.
                    // Never let a reused/subsequently removed control submit.
                    event.preventDefault();
                    if (activeStream.current) void requestStop(activeStream.current);
                  }}
                  className="shrink-0 rounded-lg border border-rose-500/50 bg-rose-500/15 text-rose-300 p-3 disabled:opacity-40">
                  <Square className="w-4 h-4" aria-hidden="true" />
                </button>
              ) : (
                <button key="stream-send" ref={sendButton} type="submit" disabled={loading || busy || !draft.trim() || !trusted || needsReload} aria-label={t("إرسال", "Send")}
                  className="shrink-0 rounded-lg bg-sky-600 text-white p-3 disabled:opacity-40">
                  <Send className="w-4 h-4" aria-hidden="true" />
                </button>
              )}
            </div>
            {!session?.temporary && <p className="mt-2 text-xs text-center text-slate-500">{t("السجل كامل على الكمبيوتر؛ النموذج يتلقى أحدث السياق المتاح فقط.", "Full history is saved on this computer. The model receives only the most recent context that fits.")}</p>}
          </div>
        </form>
      </section>
    </div>
  );
}
