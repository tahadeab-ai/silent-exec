import React, { useEffect, useRef, useState } from "react";
import { MessageCircle, Paperclip, Plus, Send, X } from "lucide-react";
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

// Intentionally independent from AgentView; ordinary chat never dispatches device actions.
export function ChatView({ model, isArabic }: Props) {
  const [sessions, setSessions] = useState<LocalChatSession[]>([]);
  const [selected, setSelected] = useState<number | null>(null);
  const [drafts, setDrafts] = useState<Record<number, string>>({});
  const [selectedAttachments, setSelectedAttachments] = useState<Record<number, number | null>>({});
  const picker = useRef<HTMLInputElement | null>(null);
  const draftKey = selected ?? 0;
  const draft = drafts[draftKey] ?? "";
  const setDraft = (value: string) => setDrafts((previous) => ({ ...previous, [draftKey]: value }));
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [trustedModel, setTrustedModel] = useState<string | null>(null);
  const [trustedFileModel, setTrustedFileModel] = useState<string | null>(null);
  const inFlight = useRef(false);
  const responseEnd = useRef<HTMLDivElement | null>(null);
  const t = (ar: string, en: string) => (isArabic ? ar : en);
  const session = sessions.find((item) => item.id === selected);
  const trusted = Boolean(model.trim()) && (session?.temporary ? trustedFileModel : trustedModel) === model;
  const selectedAttachment = session?.attachments?.find((item) =>
    item.reference.attachment_id === selectedAttachments[draftKey]);

  async function refresh() {
    if (inFlight.current) return;
    inFlight.current = true;
    setLoading(true);
    setError("");
    try {
      const result = await tauriInvoke<LocalChatSession[]>("local_chat_list");
      setSessions(result);
      setSelected(result[result.length - 1]?.id ?? null);
    } catch (err) {
      setError(String(err));
    } finally {
      setLoading(false);
      inFlight.current = false;
    }
  }

  useEffect(() => {
    void refresh();
  }, []);

  useEffect(() => {
    setTrustedModel(null);
    setTrustedFileModel(null);
  }, [model]);

  useEffect(() => {
    responseEnd.current?.scrollIntoView({ block: "end" });
  }, [session?.messages.length, selected]);

  function putSession(item: LocalChatSession) {
    setSessions((previous) => {
      const index = previous.findIndex((old) => old.id === item.id);
      if (index === -1) return [...previous, item];
      return previous.map((old) => (old.id === item.id ? item : old));
    });
    setSelected(item.id);
  }

  async function create(temporary = false) {
    if (loading || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      putSession(await tauriInvoke<LocalChatSession>(temporary ? "local_chat_temporary_new" : "local_chat_new"));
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
    } catch (err) {
      setError(String(err));
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  async function send(event: React.FormEvent) {
    event.preventDefault();
    const input = draft.trim();
    if (loading || inFlight.current || !input || !trusted) return;
    if (new TextEncoder().encode(input).length > 2048) {
      setError(t("الرسالة طويلة جدًا. الحد 2 KiB.", "Message is too long (2 KiB limit)."));
      return;
    }
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const target = session ?? (await tauriInvoke<LocalChatSession>("local_chat_new"));
      if (!session) {
        setDrafts((previous) => ({ ...previous, 0: "", [target.id]: draft }));
        putSession(target);
      }
      const updated = await tauriInvoke<LocalChatSession>("local_chat_send", {
        sessionId: target.id,
        input,
        selectedModel: model,
        trustedOllama: trusted,
        attachment: target.temporary ? (selectedAttachment?.reference ?? null) : null,
      });
      putSession(updated);
      setDrafts((previous) => ({ ...previous, [target.id]: "" }));
      // Require an explicit selection for every request, including follow-ups.
      setSelectedAttachments((previous) => ({ ...previous, [target.id]: null }));
    } catch (err) {
      // Keep the draft intact; it is not recorded as a successful exchange.
      setError(String(err));
    } finally {
      inFlight.current = false;
      setBusy(false);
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
            const id = Number(event.target.value);
            if (!sessions.some((item) => item.id === id)) return;
            setSelected(id);
            setError("");
          }}
        >
          {!selected && <option value="">{t("اختر محادثة", "Choose conversation")}</option>}
          {sessions.slice().reverse().map((item) => (
            <option key={item.id} value={item.id}>
              {item.temporary ? t("[مؤقتة] ", "[Temporary] ") : ""}{item.title || t("محادثة بدون عنوان", "Untitled conversation")}
            </option>
          ))}
        </select>
        <div className="chat-history-list space-y-1">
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
          ) : !session?.messages.length ? (
            <div className="h-full flex flex-col justify-center items-center text-center gap-3 text-slate-400">
              <div className="status-orb"><MessageCircle className="w-8 h-8" aria-hidden="true" /></div>
              <h2 className="text-xl font-semibold text-slate-100">{t("كيف أساعدك؟", "How can I help?")}</h2>
              <p className="text-sm max-w-md">{t("ابدأ محادثة نصية مع نموذج مثبت في Ollama على جهازك.", "Start a text conversation with a model installed in Ollama on this computer.")}</p>
            </div>
          ) : (
            <div className="max-w-3xl mx-auto space-y-5">
              {session.messages.map((message, index) => (
                <article key={index} className={message.role === "user" ? "flex justify-end" : ""}>
                  <div className={"rounded-2xl px-4 py-3 whitespace-pre-wrap break-words text-sm leading-relaxed " +
                    (message.role === "user" ? "max-w-[85%] bg-sky-500/15 text-slate-100" : "text-slate-200")}>
                    <p className="text-xs font-semibold text-slate-400 mb-2">{message.role === "user" ? t("أنت", "You") : "SilentExec"}</p>
                    <div dir="auto">{message.content}</div>
                  </div>
                </article>
              ))}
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
                {!busy && !sessions.length && (
                  <button type="button" onClick={() => void refresh()} className="ms-2 underline">{t("إعادة تحميل السجل", "Reload history")}</button>
                )}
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
                  : t("اختر ملفًا لإرسال نصه إلى Ollama في الطلب التالي؛ قد يُختصر النص.", "Select a file to send its text to Ollama for the next request; text may be truncated.")}</p>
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
            {busy && <p role="status" className="text-xs mb-2 text-slate-400">{t("جار انتظار الرد المحلي...", "Waiting for the local model...")}</p>}
            </div>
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
                    event.currentTarget.form?.requestSubmit();
                  }
                }}
                placeholder={t("اكتب رسالتك...", "Write a message...")}
                className="min-w-0 flex-1 resize-none bg-transparent text-sm text-slate-100 outline-none"
              />
              <button type="submit" disabled={loading || busy || !draft.trim() || !trusted} aria-label={t("إرسال", "Send")}
                className="rounded-lg bg-sky-600 text-white p-3 disabled:opacity-40">
                <Send className="w-4 h-4" aria-hidden="true" />
              </button>
            </div>
            {!session?.temporary && <p className="mt-2 text-xs text-center text-slate-500">{t("السجل كامل على الكمبيوتر؛ النموذج يتلقى أحدث السياق المتاح فقط.", "Full history is saved on this computer. The model receives only the most recent context that fits.")}</p>}
          </div>
        </form>
      </section>
    </div>
  );
}
