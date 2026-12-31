import React, { useEffect, useRef, useState } from "react";
import { MessageCircle, Plus, Send } from "lucide-react";
import { tauriInvoke } from "../types/tauri";

interface LocalChatMessage {
  role: "user" | "assistant";
  content: string;
}

interface LocalChatSession {
  id: number;
  title: string;
  messages: LocalChatMessage[];
  last_omitted_pairs: number;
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
  const draftKey = selected ?? 0;
  const draft = drafts[draftKey] ?? "";
  const setDraft = (value: string) => setDrafts((previous) => ({ ...previous, [draftKey]: value }));
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [trustedModel, setTrustedModel] = useState<string | null>(null);
  const trusted = Boolean(model.trim()) && trustedModel === model;
  const inFlight = useRef(false);
  const responseEnd = useRef<HTMLDivElement | null>(null);
  const t = (ar: string, en: string) => (isArabic ? ar : en);
  const session = sessions.find((item) => item.id === selected);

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

  async function create() {
    if (loading || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      putSession(await tauriInvoke<LocalChatSession>("local_chat_new"));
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
      });
      putSession(updated);
      setDrafts((previous) => ({ ...previous, [target.id]: "" }));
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
              {item.title || t("محادثة بدون عنوان", "Untitled conversation")}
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
            {item.title || t("محادثة بدون عنوان", "Untitled conversation")}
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
        <form onSubmit={send} className="workspace-composer">
          <div className="max-w-3xl mx-auto">
            {error && (
              <div role="alert" className="mb-3 rounded-xl border border-rose-500/40 px-3 py-2 text-sm text-rose-200">
                {error}
                {!busy && !sessions.length && (
                  <button type="button" onClick={() => void refresh()} className="ms-2 underline">{t("إعادة تحميل السجل", "Reload history")}</button>
                )}
              </div>
            )}
            <label className="mb-3 flex items-start gap-2 text-xs text-slate-400">
              <input type="checkbox" checked={trusted} disabled={loading || busy || !model.trim()}
                onChange={(event) => setTrustedModel(event.target.checked ? model : null)}
                className="mt-0.5 accent-sky-500" />
              <span>{t(
                "أثق بخادم Ollama على هذا الجهاز وعطّلت ميزاته السحابية. الاتصال المحلي وحده لا يثبت أن الاستدلال دون إنترنت.",
                "I trust the Ollama server on this computer and have disabled its cloud features. A loopback connection alone does not prove offline inference."
              )}</span>
            </label>
            {Boolean(session?.last_omitted_pairs) && (
              <p role="status" className="mb-3 text-xs text-amber-300">
                {t(
                  "السياق محدود: لم يُرسل هذا العدد من المحادثات السابقة في آخر رد، لكن سجلها محفوظ:",
                  "Context limited: earlier exchanges omitted from the last model request (history is still saved):"
                )} {session?.last_omitted_pairs}
              </p>
            )}
            {busy && <p role="status" className="text-xs mb-2 text-slate-400">{t("جار انتظار الرد المحلي...", "Waiting for the local model...")}</p>}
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
            <p className="mt-2 text-xs text-center text-slate-500">{t("السجل كامل على الكمبيوتر؛ النموذج يتلقى أحدث السياق المتاح فقط.", "Full history is saved on this computer. The model receives only the most recent context that fits.")}</p>
          </div>
        </form>
      </section>
    </div>
  );
}
