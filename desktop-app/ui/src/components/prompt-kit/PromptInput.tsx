import React from "react";
import { Send, Square, ShieldCheck } from "lucide-react";

interface PromptInputProps {
  value: string;
  onChange: (val: string) => void;
  onSubmit: () => void;
  onStop: () => void;
  isRunning: boolean;
  approvalPending: boolean;
  submissionBlocked?: boolean;
  mode: string;
  isArabic?: boolean;
}

export const PromptInput: React.FC<PromptInputProps> = ({
  value, onChange, onSubmit, onStop, isRunning, approvalPending, submissionBlocked = false, mode, isArabic = true,
}) => {
  const t = (ar: string, en: string) => isArabic ? ar : en;
  const modeLabel = mode === "dry_run" ? t("معاينة فقط", "Preview only") :
    mode === "interactive" ? t("تأكيد الخطوة", "Step confirmation") : t("تنفيذ مباشر", "Direct dispatch");
  return (
    <div className="rounded-2xl border border-borderSubtle bg-card p-3 space-y-2">
      {approvalPending && <p role="status" className="text-sm text-amber-400">{t("أجب عن التأكيد المعلّق أولًا.", "Resolve the pending confirmation first.")}</p>}
      <textarea value={value} onChange={(event) => onChange(event.target.value)} rows={2} dir="auto"
        disabled={isRunning || approvalPending}
        aria-label={t("هدف المهمة", "Task goal")}
        onKeyDown={(event) => {
          if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) {
            event.preventDefault();
            if (!isRunning && !approvalPending && !submissionBlocked && value.trim()) onSubmit();
          }
        }}
        placeholder={t("صف هدف المهمة...", "Describe the task goal...")}
        className="w-full resize-none bg-transparent text-sm p-2" />
      <div className="flex flex-wrap items-center justify-between gap-2 border-t border-borderSubtle pt-2">
        <div className="flex items-center gap-2 text-xs text-slate-400">
          <ShieldCheck size={16} aria-hidden="true" /><span>{modeLabel}</span>
        </div>
        {isRunning ? (
          <button type="button" onClick={onStop} className="min-h-10 flex items-center gap-2 px-4 rounded-lg bg-rose-600 text-white text-sm">
            <Square size={15} aria-hidden="true" />{t("طلب إيقاف", "Request stop")}
          </button>
        ) : (
          <button type="button" onClick={onSubmit} disabled={!value.trim() || approvalPending || submissionBlocked}
            className="min-h-10 flex items-center gap-2 px-4 rounded-lg bg-sky-500 text-slate-950 text-sm font-medium disabled:opacity-40">
            <Send size={15} aria-hidden="true" />{t("بدء المهمة", "Start task")}
          </button>
        )}
      </div>
    </div>
  );
};
