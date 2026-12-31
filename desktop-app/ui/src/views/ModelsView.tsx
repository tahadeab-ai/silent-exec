import React, { useState } from "react";
import { Cpu, RefreshCw, Activity, Search, CheckCircle2 } from "lucide-react";
import type { BackendTestResult } from "../types/tauri";

interface ModelsViewProps {
  ollamaModels: string[];
  activeModel: string;
  discovery: "loading" | "ready" | "error";
  backend: string;
  onSelectModel: (model: string) => void;
  onRefreshModels: () => void;
  onTestBackend: () => void;
  testResult: BackendTestResult | null;
  isTesting: boolean;
  isArabic: boolean;
}

export const ModelsView: React.FC<ModelsViewProps> = ({
  ollamaModels, activeModel, discovery, backend, onSelectModel, onRefreshModels,
  onTestBackend, testResult, isTesting, isArabic,
}) => {
  const t = (ar: string, en: string) => isArabic ? ar : en;
  const [query, setQuery] = useState("");
  const models = Array.from(new Set(ollamaModels)).filter((item) => item.toLowerCase().includes(query.toLowerCase()));
  return (
    <div className="h-full overflow-y-auto">
      <div className="workspace-page space-y-5">
        <header className="flex flex-wrap justify-between items-center gap-3">
          <div>
            <h1 className="text-xl font-semibold">{t("النماذج", "Models")}</h1>
            <p className="mt-1 text-sm text-slate-400">{t("نتائج الاكتشاف الفعلية من نقطة اتصال Ollama المحددة.", "Actual discovery results from the configured Ollama endpoint.")}</p>
          </div>
          <button type="button" onClick={onRefreshModels} disabled={discovery === "loading"}
            className="flex items-center gap-2 rounded-lg border border-borderSubtle bg-card px-4 min-h-10 text-sm disabled:opacity-50">
            <RefreshCw size={16} aria-hidden="true" />
            {discovery === "loading" ? t("جارٍ التحديث", "Refreshing") : t("تحديث القائمة", "Refresh list")}
          </button>
        </header>
        <section className="rounded-xl border border-borderSubtle bg-card p-4">
          <p className="text-xs font-medium text-slate-400">{t("نموذج الدردشة المحدد", "Selected chat model")}</p>
          <p dir="ltr" className="mt-1 text-lg font-medium break-all">{activeModel || t("غير محدد", "Not selected")}</p>
          <p className="mt-2 text-sm text-slate-400">{t("اختيار النموذج لا يثبت تشغيله محليًا. تتحقق الدردشة من أهلية النموذج عند الطلب.", "Selection does not prove local inference. Chat checks model admission when you send a request.")}</p>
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
          {discovery === "error" && <p role="alert" className="p-4 text-sm text-rose-400">{t("تعذر اكتشاف النماذج. القائمة السابقة ليست تحققًا حديثًا.", "Model discovery failed. Previously listed models are not fresh verification.")}</p>}
          {discovery === "loading" && <p role="status" className="p-4 text-sm text-slate-400">{t("جارٍ الاكتشاف...", "Discovering...")}</p>}
          {discovery === "ready" && models.length === 0 && <p className="p-6 text-sm text-slate-400">{query ? t("لا توجد نتائج مطابقة.", "No matching models.") : t("لم تُرجع نقطة الاتصال أي نماذج.", "The endpoint returned no models.")}</p>}
          {models.map((model) => (
            <div key={model} className="flex flex-wrap justify-between items-center gap-3 px-4 py-3 border-b last:border-b-0 border-borderSubtle">
              <div className="flex items-center gap-3 min-w-0">
                <Cpu size={18} className="text-sky-400 shrink-0" aria-hidden="true" />
                <div className="min-w-0">
                  <p dir="ltr" className="font-medium text-sm break-all">{model}</p>
                  <p className="text-xs text-slate-400">{t("ظهر في استجابة نقطة الاتصال", "Returned by endpoint")}</p>
                </div>
              </div>
              <button type="button" disabled={model === activeModel || discovery !== "ready"}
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
              <h2 className="font-medium">{t("اختبار المزود", "Provider test")}</h2>
              <p className="text-sm text-slate-400">{t("يرسل اختبارًا تجريبيًا قصيرًا إلى المزود المحدد؛ ليس إثباتًا لتشغيل الوكيل.", "Sends a short synthetic test to the selected provider; does not prove agent execution.")}</p>
            </div>
            <button type="button" onClick={onTestBackend} disabled={isTesting || backend !== "ollama"}
              className="min-h-10 flex items-center gap-2 rounded-lg border border-borderSubtle px-3 text-sm disabled:opacity-50">
              <Activity size={16} aria-hidden="true" />{isTesting ? t("جارٍ الفحص", "Testing") : t("اختبار", "Test")}
            </button>
          </div>
          {backend !== "ollama" && <p className="text-xs text-amber-400">{t("اختبارات هذا المزود معلقة حتى التحقق.", "Testing this provider is held pending qualification.")}</p>}
          {testResult && <div role="status" className="rounded-lg border border-borderSubtle p-3 text-sm text-slate-200 break-words">
            {testResult.message} · {testResult.latency_ms} ms
          </div>}
        </section>
      </div>
    </div>
  );
};
