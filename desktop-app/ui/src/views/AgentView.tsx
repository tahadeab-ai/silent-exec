import React, { useMemo } from "react";
import { AssistantRuntimeProvider, useExternalStoreRuntime, type ThreadMessageLike } from "@assistant-ui/react";
import { Sparkles, CheckCircle2, Info, Trash2 } from "lucide-react";
import type { ModeSaveStatus } from "../App";
import type { AgentGoalKind, AgentHistoryRecord, AgentHistoryStatus, ExecutionReport } from "../types/tauri";
import {
  ApprovalBar,
  PromptInput,
  ReasoningAccordion,
  ToolCallCard,
} from "../components/prompt-kit";

export interface AgentTurn {
  id: string;
  role: "user" | "assistant";
  text: string;
  report?: ExecutionReport;
}

interface AgentViewProps {
  turns: AgentTurn[];
  composerText: string;
  onComposerChange: (val: string) => void;
  onSend: (query?: string) => void;
  onStop: () => void;
  onClear: () => void;
  history: AgentHistoryRecord[];
  historyError: boolean;
  selectedHistoryId: number | null;
  historyLocked: boolean;
  onSelectHistory: (id: number | null) => void;
  isRunning: boolean;
  mode: string;
  modeSave: ModeSaveStatus;
  takeoverReason: string | null;
  onAllowOnce: () => void;
  onDeny: () => void;
  onTakeOver: () => void;
  isArabic: boolean;
}

export const AgentView: React.FC<AgentViewProps> = ({
  turns,
  composerText,
  onComposerChange,
  onSend,
  onStop,
  onClear,
  history,
  historyError,
  selectedHistoryId,
  historyLocked,
  onSelectHistory,
  isRunning,
  mode,
  modeSave,
  takeoverReason,
  onAllowOnce,
  onDeny,
  onTakeOver,
  isArabic,
}) => {
  const selectedRecord = history.find((record) => record.id === selectedHistoryId);
  const viewingHistory = selectedHistoryId !== null;
  const dispatchHeld = true; // Native Agent dispatch qualification is pending.
  const goalLabels: Record<AgentGoalKind, [string, string]> = {
    open: ["Open / launch", "فتح / تشغيل"], search: ["Search", "بحث"],
    read: ["Read / summarize", "قراءة / تلخيص"], write: ["Write / create", "كتابة / إنشاء"],
    organize: ["Organize / change", "تنظيم / تغيير"], device: ["Device", "جهاز"],
    system: ["System", "نظام"], other: ["Other task", "مهمة أخرى"],
  };
  const statusLabels: Record<AgentHistoryStatus, [string, string]> = {
    running: ["Running", "قيد التنفيذ"], awaiting_approval: ["Awaiting approval", "بانتظار تأكيد"],
    cancel_requested: ["Stop requested", "طلب إيقاف"], cancelled: ["Cancelled", "ألغيت"],
    declined: ["Declined", "رفضت"], preview: ["Preview only", "معاينة فقط"],
    blocked: ["Blocked", "مُنعت"], failed: ["Failed or stopped", "تعذرت أو توقفت"],
    unverified: ["Completion unverified", "الإكمال غير متحقق"],
    interrupted: ["Interrupted; not resumed", "توقفت ولم تُستأنف"],
  };
  const languageIndex = isArabic ? 1 : 0;
  const goalText = (record: AgentHistoryRecord) =>
    record.goal.map((kind) => goalLabels[kind][languageIndex]).join(" · ");
  const formatTime = (ms: number) => new Date(ms).toLocaleString(isArabic ? "ar" : "en");
  const starterTasks = isArabic
    ? ["افتح الآلة الحاسبة", "افتح الإعدادات"]
    : ["Open Calculator", "Open Settings"];

  const externalMessages = useMemo<ThreadMessageLike[]>(
    () =>
      turns.map((t) => ({
        id: t.id,
        role: t.role,
        content: [{ type: "text", text: t.text }],
      })),
    [turns]
  );

  const runtime = useExternalStoreRuntime({
    isRunning,
    messages: externalMessages,
    convertMessage: (m) => m,
    onNew: async (msg) => {
      const firstText = msg.content.find((c) => c.type === "text");
      if (!dispatchHeld && !viewingHistory && !modeSave && firstText && "text" in firstText) {
        onSend(firstText.text);
      }
    },
  });

  return (
    <AssistantRuntimeProvider runtime={runtime}>
      <div className="flex flex-col h-full">
        {/* Top Bar */}
        <header className="workspace-header border-b border-borderSubtle bg-card/50 flex items-center justify-between">
          <div className="min-w-0">
            <h1 className="text-base font-bold text-slate-100">
              {isArabic ? "مساحة عمل الوكيل" : "Agent Workspace"}
            </h1>
            <p className="text-xs text-slate-400">
              {isArabic
                ? "مسودات مهام فقط؛ التنفيذ والسجل غير مفعّلين"
                : "Draft workspace only; execution and history are held"}
            </p>
          </div>
          <button
            type="button"
            disabled={historyLocked}
            onClick={onClear}
            className="shrink-0 inline-flex items-center gap-1.5 px-3 py-1.5 rounded-xl border border-borderSubtle text-xs text-slate-300 hover:bg-slate-800/50 disabled:opacity-40 transition-colors"
          >
            <Trash2 className="w-3.5 h-3.5" />
            <span>{isArabic ? "مهمة جديدة" : "New task"}</span>
          </button>
        </header>

        <div className="workspace-content py-2 border-b border-borderSubtle flex flex-col gap-1">
          <label className="text-xs text-slate-400" htmlFor="agent-history-select">
            {isArabic ? "سجل الوكيل غير مفعّل في هذا الإصدار" : "Agent history is not enabled in this build"}
          </label>
          <select
            id="agent-history-select"
            disabled={historyLocked || historyError}
            value={selectedHistoryId ?? ""}
            onChange={(event) => onSelectHistory(event.target.value ? Number(event.target.value) : null)}
            className="max-w-full min-h-9 rounded-lg bg-card border border-borderSubtle text-slate-200 text-xs px-2"
          >
            <option value="">{isArabic ? "المهمة الحالية" : "Current task"}</option>
            {history.map((record) => (
              <option key={record.id} value={record.id}>
                {formatTime(record.created_ms)} · {goalText(record)} · {statusLabels[record.status][languageIndex]}
              </option>
            ))}
          </select>
          {historyError && (
            <p role="status" className="text-xs text-amber-400">
              {isArabic ? "السجل مؤجل حتى التحقق من الوكيل. لم تتغير الملفات الموجودة." : "History is held pending Agent qualification. Existing files are unchanged."}
            </p>
          )}
        </div>

        {/* Thread Area */}
        <div className="workspace-content flex-1 min-h-0 overflow-y-auto py-5 space-y-4">
          {viewingHistory ? (
            <section className="max-w-3xl mx-auto space-y-4">
              <p className="text-xs text-slate-400">
                {isArabic ? "سجل غير قابل للتنفيذ؛ لا يتضمن نص الأوامر أو بيانات الأدوات ولا يستأنف المهام." : "Read-only summary. No raw commands, tool data, approval or task replay."}
              </p>
              {selectedRecord ? (
                <article className="rounded-xl border border-borderSubtle bg-card p-4 space-y-3">
                  <h2 className="font-semibold text-slate-100">{goalText(selectedRecord)}</h2>
                  <p className="text-xs text-slate-400">{formatTime(selectedRecord.created_ms)}</p>
                  <p className="text-sm text-sky-300">{statusLabels[selectedRecord.status][languageIndex]}</p>
                  <p className="text-xs text-slate-400">
                    {isArabic ? "قد تكون الإجراءات السابقة قد أثرت على الجهاز؛ لا يعتبر هذا إثباتاً للإكمال." : "Previously dispatched actions may have taken effect; this is not proof of completion."}
                  </p>
                  {selectedRecord.steps.map((step, index) => (
                    <div key={index} className="flex items-center justify-between gap-3 text-xs border-t border-borderSubtle pt-2">
                      <span dir="ltr" className="font-mono text-slate-200">{step.label}</span>
                      <span dir="ltr" className="text-slate-400">{step.status}</span>
                    </div>
                  ))}
                </article>
              ) : (
                <p className="text-sm text-slate-400">{isArabic ? "الملخص غير متاح." : "Summary unavailable."}</p>
              )}
              <button type="button" onClick={() => onSelectHistory(null)}
                className="rounded-lg px-3 py-2 border border-borderSubtle text-sm text-slate-200">
                {isArabic ? "العودة للمهمة الحالية" : "Return to current task"}
              </button>
            </section>
          ) : turns.length === 0 ? (
            <div className="h-full flex flex-col items-center justify-center text-center max-w-xl mx-auto space-y-5">
              <div className="status-orb">
                <Sparkles className="w-7 h-7" />
              </div>
              <div className="space-y-1.5">
                <h2 className="text-xl font-bold text-slate-100">
                  {isArabic ? "صف المهمة" : "Describe a task"}
                </h2>
                <p className="text-sm text-slate-400">
                  {isArabic
                    ? "يمكنك إعداد مسودة؛ التنفيذ معلق حتى التحقق من المزود والإجراءات."
                    : "Prepare a draft; execution is held pending provider and action qualification."}
                </p>
              </div>
              <p className="text-xs text-slate-400">{isArabic ? "أمثلة لإدراج النص فقط" : "Examples fill the composer only"}</p>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5 w-full">
                {starterTasks.map((task) => (
                  <button
                    key={task}
                    type="button"
                    disabled={historyLocked || Boolean(composerText.trim())}
                    onClick={() => onComposerChange(task)}
                    className="text-start px-4 py-3 rounded-xl disabled:opacity-40 border border-borderSubtle bg-card hover:border-sky-500/40 hover:bg-slate-800/50 text-sm text-slate-200 transition-colors"
                  >
                    {task}
                  </button>
                ))}
              </div>
            </div>
          ) : (
            <div className="max-w-3xl mx-auto space-y-4">
              {turns.map((turn) =>
                turn.role === "user" ? (
                  <div key={turn.id} className="flex justify-end">
                    <div className="max-w-[80%] rounded-2xl bg-sky-500/15 border border-sky-500/30 px-4 py-2.5 text-sm text-slate-100">
                      {turn.text}
                    </div>
                  </div>
                ) : (
                  <div key={turn.id} className="space-y-3">
                    {turn.report?.steps.map((step, idx) => (
                      <div key={`${turn.id}-s-${idx}`} className="space-y-2">
                        {step.thought && (
                          <ReasoningAccordion
                            thought={step.thought}
                            stepIndex={step.step_index}
                            isArabic={isArabic}
                          />
                        )}
                        <ToolCallCard
                          serverName={step.server_name || "Agent"}
                          toolName={step.action || step.stage}
                          description={step.description}
                          elapsedMs={step.elapsed_ms}
                          status={
                            step.stage === "completed"
                              ? "completed"
                              : step.stage === "failed"
                              ? "failed"
                              : step.stage === "blocked"
                              ? "blocked"
                              : step.stage === "awaiting_confirm"
                              ? "awaiting_confirm"
                              : step.stage === "preview"
                              ? "preview"
                              : step.stage === "dispatched"
                              ? "dispatched"
                              : step.stage === "reply"
                              ? "reply"
                              : step.stage === "unverified"
                              ? "unverified"
                              : "recorded"
                          }
                          details={step.details}
                        />
                      </div>
                    ))}
                    <div className="rounded-2xl border border-borderSubtle bg-card p-4 flex items-start gap-3">
                      {turn.report?.success === true ? (
                        <CheckCircle2 className="w-5 h-5 shrink-0 mt-0.5 text-emerald-400" />
                      ) : (
                        <Info className="w-5 h-5 shrink-0 mt-0.5 text-slate-400" />
                      )}
                      <div className="text-sm text-slate-200 leading-relaxed whitespace-pre-wrap">
                        {turn.text}
                      </div>
                    </div>
                  </div>
                )
              )}

              {takeoverReason && (
                <ApprovalBar
                  reason={takeoverReason}
                  onAllowOnce={onAllowOnce}
                  onDeny={onDeny}
                  onTakeOver={onTakeOver}
                  isArabic={isArabic}
                />
              )}
            </div>
          )}
        </div>

        {/* Composer Dock */}
        {!viewingHistory && <div className="workspace-composer">
          <div className="max-w-3xl mx-auto">
            {modeSave && <p role="status" className="mb-2 text-sm text-amber-400">{modeSave.phase === "pending"
              ? (isArabic ? "جار حفظ وضع التنفيذ. بدء المهمة معلّق حتى التأكيد؛ بقيت مسودتك." : "Saving execution mode. Task start is held until confirmed; your draft is kept.")
              : (isArabic ? "لم يتم تأكيد وضع التنفيذ المطلوب. اختر الوضع مجددًا في الإعدادات قبل بدء مهمة." : "Requested execution mode not confirmed. Choose a mode again in Settings before starting a task.")}</p>}
            <PromptInput
              value={composerText}
              onChange={onComposerChange}
              onSubmit={() => onSend()}
              onStop={onStop}
              isRunning={isRunning}
              approvalPending={historyLocked && !isRunning}
              submissionBlocked={dispatchHeld || modeSave !== null}
              mode={mode}
              isArabic={isArabic}
            />
          </div>
        </div>}
      </div>
    </AssistantRuntimeProvider>
  );
};
