import React, { useState } from "react";
import { Cpu, RefreshCw, Activity, Search, CheckCircle2 } from "lucide-react";
import type { BackendTestResult } from "../types/tauri";

interface ModelsViewProps {
  ollamaModels: string[];
  activeModel: string;
  discovery: "idle" | "loading" | "ready" | "error";
  selectError: boolean;
  isSelecting: boolean;
  onSelectModel: (model: string) => void;
  onRefreshModels: () => void;
  onTestBackend: () => void;
  testResult: BackendTestResult | null;
  isTesting: boolean;
  isArabic: boolean;
}

export const ModelsView: React.FC<ModelsViewProps> = ({
  ollamaModels, activeModel, discovery, selectError, isSelecting, onSelectModel, onRefreshModels,
  onTestBackend, testResult, isTesting, isArabic,
}) => {
  const t = (ar: string, en: string) => isArabic ? ar : en;
  const [query, setQuery] = useState("");
  const models = Array.from(new Set(ollamaModels)).filter((item) => item.toLowerCase().includes(query.toLowerCase()));
  const modelBusy = discovery === "loading" || isTesting || isSelecting;
  return (
    <div className="h-full overflow-y-auto">
      <div className="workspace-page space-y-5">
        <header className="flex flex-wrap justify-between items-center gap-3">
          <div>
            <h1 className="text-xl font-semibold">{t("النماذج", "Models")}</h1>
            <p className="mt-1 text-sm text-slate-400">{t("نماذج دردشة Ollama على هذا الجهاز فقط (127.0.0.1:11434).", "Chat models from Ollama on this computer only (127.0.0.1:11434).")}</p>
          </div>
          <button type="button" onClick={onRefreshModels} disabled={modelBusy}
            className="flex items-center gap-2 rounded-lg border border-borderSubtle bg-card px-4 min-h-10 text-sm disabled:opacity-50">
            <RefreshCw size={16} aria-hidden="true" />
            {discovery === "loading" ? t("جارٍ التحديث", "Refreshing") : t("تحديث القائمة", "Refresh list")}
          </button>
        </header>
        <section className="rounded-xl border border-borderSubtle bg-card p-4">
          <p className="text-xs font-medium text-slate-400">{t("نموذج الدردشة المحدد", "Selected chat model")}</p>
          <p dir="ltr" className="mt-1 text-lg font-medium break-all">{activeModel || t("غير محدد", "Not selected")}</p>
          <p className="mt-2 text-sm text-slate-400">{t("الاختيار لهذه الجلسة ولا يثبت تشغيل النموذج محليًا. تتحقق الدردشة من أهليته عند الطلب.", "Selection lasts for this app session and does not prove local inference. Chat checks model admission when you send a request.")}</p>
        </section>
        <section className="rounded-xl border border-borderSubtle bg-card overflow-hidden">
          <div className="p-4 border-b border-borderSubtle flex flex-wrap items-center justify-between gap-3">
            <h2 className="font-medium">{t("النماذج المُكتشفة", "Discovered models")} · {ollamaModels.length}</h2>
            <label className="flex items-center rounded-lg border border-borderSubtle px-3 min-h-10 gap-2">
              <Search size={15} className="text-slate-400" aria-hidden="true" />
              <input value={query} onChange={(event) => setQuery(event.target.value)} aria-label={t("بحث عن نموذج", "Find model")}
                placeholder={t("بحث", "Search")} className="min-w-0 w-36 bg-transparent text-sm" />
            </label>
          </div>
          {discovery === "idle" && <p className="p-4 text-sm text-slate-400">{t("اضغط تحديث القائمة لفحص خدمة Ollama المحلية. لا اتصال تلقائي.", "Choose Refresh list to check local Ollama. No automatic connection.")}</p>}
          {discovery === "error" && <p role="alert" className="p-4 text-sm text-rose-400">{t("تعذر اكتشاف النماذج المحلية أو لم يتم تأكيد تنظيف الطلب السابق. تحقق من Ollama واضغط تحديث مجددًا.", "Local discovery failed or prior cleanup is unresolved. Check Ollama and choose Refresh again.")}</p>}
          {selectError && <p role="alert" className="p-4 text-sm text-rose-400">{t("لم يتم تأكيد اختيار نموذج الدردشة.", "Chat model selection was not confirmed.")}</p>}
          {discovery === "loading" && <p role="status" className="p-4 text-sm text-slate-400">{t("جارٍ الاكتشاف...", "Discovering...")}</p>}
          {discovery === "ready" && models.length === 0 && <p className="p-6 text-sm text-slate-400">{query ? t("لا توجد نتائج مطابقة.", "No matching models.") : t("لم يتم العثور على نماذج محلية مؤهلة.", "No eligible local model tags were found.")}</p>}
          {models.map((model) => (
            <div key={model} className="flex flex-wrap justify-between items-center gap-3 px-4 py-3 border-b last:border-b-0 border-borderSubtle">
              <div className="flex items-center gap-3 min-w-0">
                <Cpu size={18} className="text-sky-400 shrink-0" aria-hidden="true" />
                <div className="min-w-0">
                  <p dir="ltr" className="font-medium text-sm break-all">{model}</p>
                  <p className="text-xs text-slate-400">{t("ظهر في استجابة نقطة الاتصال", "Returned by endpoint")}</p>
                </div>
              </div>
              <button type="button" disabled={model === activeModel || discovery !== "ready" || modelBusy}
                onClick={() => onSelectModel(model)} className="flex items-center gap-2 min-h-9 rounded-lg border border-borderSubtle px-3 text-sm disabled:opacity-60">
                {model === activeModel && <CheckCircle2 size={15} className="text-emerald-400" aria-hidden="true" />}
                {model === activeModel ? t("محدد", "Selected") : t("اختيار", "Select")}
              </button>
            </div>
          ))}
        </section>
        <section className="rounded-xl border border-borderSubtle bg-card p-4 space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <h2 className="font-medium">{t("اختبار الدردشة", "Chat test")}</h2>
              <p className="text-sm text-slate-400">{t("يرسل تبادلًا نصيًا تجريبيًا عبر مسار الدردشة المحلي نفسه دون حفظه في سجلك. لا يثبت الاستدلال دون إنترنت أو جاهزية الوكيل.", "Runs a synthetic text exchange through the same local Chat path without saving it to your history. It does not prove offline inference or Agent readiness.")}</p>
            </div>
            <button type="button" onClick={onTestBackend} disabled={modelBusy || !activeModel.trim()}
              className="min-h-10 flex items-center gap-2 rounded-lg border border-borderSubtle px-3 text-sm disabled:opacity-50">
              <Activity size={16} aria-hidden="true" />{isTesting ? t("جارٍ الفحص", "Testing") : t("اختبار", "Test")}
            </button>
          </div>
          {testResult && <div role="status" className="rounded-lg border border-borderSubtle p-3 text-sm text-slate-200 break-words">
            <span dir="ltr">{testResult.model}</span> · {testResult.message} · {testResult.latency_ms} ms
          </div>}
        </section>
      </div>
    </div>
  );
};
