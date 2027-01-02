import React from "react";
import { Shield, Globe, Bot, Download, Monitor } from "lucide-react";
import type { Appearance, EndpointSaveStatus, ModeSaveStatus } from "../App";
import type { AppConfigDto, UpdateInfoDto } from "../types/tauri";

interface SettingsViewProps {
  config: AppConfigDto;
  safeMode: boolean | null;
  appearance: Appearance;
  onAppearanceChange: (mode: Appearance) => void;
  settingsError: boolean;
  modeSave: ModeSaveStatus;
  endpointSave: EndpointSaveStatus;
  endpoint: string;
  onEndpointChange: (value: string) => void;
  agentModel: string;
  agentModelSave: EndpointSaveStatus;
  onAgentModelChange: (value: string) => void;
  updateInfo: UpdateInfoDto | null;
  onUpdateConfig: (patch: Partial<AppConfigDto>) => void;
  onCheckUpdates: () => void;
  isArabic: boolean;
}

export const SettingsView: React.FC<SettingsViewProps> = ({
  config, safeMode, appearance, onAppearanceChange, settingsError, modeSave, endpointSave, endpoint, onEndpointChange,
  agentModel, agentModelSave, onAgentModelChange,
  updateInfo, onUpdateConfig, onCheckUpdates, isArabic,
}) => {
  const t = (ar: string, en: string) => isArabic ? ar : en;
  const modes = [{id:"dry_run", label:t("معاينة", "Preview")}, {id:"interactive", label:t("تأكيد", "Confirm")}, {id:"silent", label:t("تنفيذ مباشر", "Direct dispatch")}] as const;
  const requestedModeLabel = modeSave ? modes.find((mode) => mode.id === modeSave.requested)?.label ?? modeSave.requested : "";
  const canSaveEndpoint = endpointSave?.phase !== "pending" && Boolean(endpoint.trim()) &&
    (endpoint.trim() !== config.ollama_url || endpointSave?.phase === "failed");
  const canSaveAgentModel = agentModelSave?.phase !== "pending" && Boolean(agentModel.trim()) &&
    (agentModel.trim() !== config.ollama_model || agentModelSave?.phase === "failed");
  const buttonClass = (selected: boolean) => "min-h-10 px-3 rounded-lg border text-sm font-medium " +
    (selected ? "bg-sky-500/15 border-sky-500/40 text-sky-400" : "border-borderSubtle text-slate-400 hover:bg-slate-800");
  return (
    <div className="h-full overflow-y-auto">
      <div className="workspace-page space-y-5">
        <header>
          <h1 className="text-xl font-semibold">{t("الإعدادات", "Settings")}</h1>
          <p className="mt-1 text-sm text-slate-400">{t("إدارة المظهر واللغة والمزود وحالة الخصوصية.", "Appearance, language, provider and privacy status.")}</p>
        </header>
        {settingsError && <p role="status" className="text-sm text-amber-400">{t("لم يتم تأكيد آخر تغيير للإعدادات.", "The latest settings change was not confirmed.")}</p>}
        <p className="text-xs text-slate-400">{t("إذا احتوى ملف الإعدادات القديم على إدخالات MCP، فالحفظ مؤجل لحمايتها؛ لا تتغير إعدادات MCP عند فتح التطبيق.", "If legacy settings contain MCP entries, saving is held to preserve them; opening this app does not change MCP configuration.")}</p>
        <section className="rounded-xl border border-borderSubtle bg-card p-4 space-y-4">
          <h2 className="font-semibold flex items-center gap-2"><Monitor size={18} className="text-sky-400" aria-hidden="true" />{t("المظهر", "Appearance")}</h2>
          <div className="flex flex-wrap gap-2" role="group" aria-label={t("المظهر", "Appearance")}>
            {([{id:"system", label:t("النظام", "System")}, {id:"light", label:t("فاتح", "Light")}, {id:"dark", label:t("داكن", "Dark")}] as const).map((item) =>
              <button key={item.id} type="button" aria-pressed={appearance === item.id} className={buttonClass(appearance === item.id)}
                onClick={() => onAppearanceChange(item.id)}>{item.label}</button>
            )}
          </div>
          <h3 className="font-medium flex items-center gap-2"><Globe size={16} className="text-slate-400" aria-hidden="true" />{t("اللغة", "Language")}</h3>
          <div className="flex gap-2" role="group" aria-label={t("اللغة", "Language")}>
            <button type="button" aria-pressed={config.language === "ar"} className={buttonClass(config.language === "ar")} onClick={() => onUpdateConfig({language:"ar"})}>العربية</button>
            <button type="button" aria-pressed={config.language === "en"} className={buttonClass(config.language === "en")} onClick={() => onUpdateConfig({language:"en"})}>English</button>
          </div>
        </section>
        <section className="rounded-xl border border-borderSubtle bg-card p-4 space-y-4">
          <h2 className="font-semibold flex items-center gap-2"><Bot size={18} className="text-sky-400" aria-hidden="true" />{t("الذكاء الاصطناعي والوكيل", "AI and Agent")}</h2>
          <p className="text-sm text-slate-400">{t("وضع تنفيذ الوكيل", "Agent execution mode")}</p>
          <div className="flex flex-wrap gap-2" role="group" aria-label={t("وضع التنفيذ", "Execution mode")}>
            {modes.map((mode) =>
              <button key={mode.id} type="button" aria-pressed={config.mode === mode.id} disabled={modeSave?.phase === "pending"} className={buttonClass(config.mode === mode.id) + " disabled:opacity-50"}
                onClick={() => onUpdateConfig({mode:mode.id})}>{mode.label}</button>
            )}
          </div>
          {modeSave && <p role="status" className="text-sm text-amber-400">{modeSave.phase === "pending"
            ? t(`جار حفظ وضع التنفيذ: ${requestedModeLabel}؛ لم يتم تأكيده بعد.`, `Saving execution mode: ${requestedModeLabel}; not yet confirmed.`)
            : t(`تعذر حفظ الوضع المطلوب: ${requestedModeLabel}. اختر الوضع مجددًا قبل بدء مهمة.`, `Requested mode not confirmed: ${requestedModeLabel}. Choose a mode again before starting a task.`)}</p>}
          <p className="text-xs text-slate-400">{t("هذه تفضيلات محفوظة؛ تنفيذ الوكيل معلق حاليا.", "These preferences are saved; Agent execution is currently held.")}</p>
          <div className="border-t border-borderSubtle pt-4">
            <p className="text-sm font-medium">{t("المزود المحدد", "Selected provider")}: <span dir="ltr">{config.backend}</span></p>
            <button type="button" className={"mt-2 " + buttonClass(config.backend === "ollama")}
              disabled={config.backend === "ollama"} onClick={() => onUpdateConfig({backend:"ollama"})}>Ollama</button>
            <p className="mt-2 text-sm text-slate-400">{t("لا تزال llama.cpp والمزودات السحابية غير مؤهلة. الدردشة تستخدم اتصال Ollama المحلي المحدد داخل التطبيق.", "llama.cpp and cloud providers remain unqualified. Chat uses the app's fixed loopback Ollama connection.")}</p>
          </div>
          <form className="space-y-2" onSubmit={(event) => {event.preventDefault(); if (canSaveEndpoint) onUpdateConfig({ollama_url:endpoint.trim()});}}>
            <label htmlFor="ollama-endpoint" className="text-xs text-slate-400">{t("نقطة اتصال الوكيل (ليست إعداد الدردشة)", "Agent endpoint (not Chat)")}</label>
            <div className="flex flex-wrap gap-2">
              <input id="ollama-endpoint" dir="ltr" value={endpoint} onChange={(event) => onEndpointChange(event.target.value)}
                className="min-w-0 flex-1 rounded-lg border border-borderSubtle bg-canvas px-3 py-2 text-sm" />
              <button type="submit" disabled={!canSaveEndpoint} className="min-h-10 rounded-lg border border-borderSubtle px-4 text-sm disabled:opacity-50">{t("حفظ", "Save")}</button>
            </div>
            <p role="status" className="text-xs text-amber-400">{t("تنفيذ الوكيل معلق لكل المزودات حتى التحقق. تحفظ القيمة دون اتصال تلقائي أو استخدام في الدردشة.", "Agent dispatch is held for every provider pending qualification. The value is retained without automatic connection or Chat use.")}</p>
            {endpointSave && <p role="status" className="text-xs text-amber-400">{endpointSave.phase === "pending"
              ? t("جار حفظ نقطة الاتصال المقدمة؛ يمكنك متابعة التحرير.", "Saving the submitted endpoint; you can keep editing.")
              : t("تعذر تأكيد نقطة الاتصال المقدمة. بقيت المسودة؛ يمكنك حفظها مجددًا.", "The submitted endpoint was not confirmed. Your draft was kept; you can save it again.")}</p>}
          </form>
          <form className="space-y-2" onSubmit={(event) => {event.preventDefault(); if (canSaveAgentModel) onUpdateConfig({ollama_model:agentModel.trim()});}}>
            <label htmlFor="agent-ollama-model" className="text-xs text-slate-400">{t("نموذج الوكيل (مستقل عن الدردشة)", "Agent model (separate from Chat)")}</label>
            <div className="flex flex-wrap gap-2">
              <input id="agent-ollama-model" dir="ltr" value={agentModel} onChange={(event) => onAgentModelChange(event.target.value)}
                className="min-w-0 flex-1 rounded-lg border border-borderSubtle bg-canvas px-3 py-2 text-sm" />
              <button type="submit" disabled={!canSaveAgentModel} className="min-h-10 rounded-lg border border-borderSubtle px-4 text-sm disabled:opacity-50">{t("حفظ نموذج الوكيل", "Save Agent model")}</button>
            </div>
            {agentModelSave && <p role="status" className="text-xs text-amber-400">{agentModelSave.phase === "pending"
              ? t("جار حفظ نموذج الوكيل.", "Saving Agent model.")
              : t("لم يتم تأكيد نموذج الوكيل. بقيت المسودة.", "Agent model not confirmed. Draft retained.")}</p>}
            <p className="text-xs text-slate-400">{t("تحفظ إعدادات الوكيل دون اختبار تلقائي. لا تستخدم الدردشة نقطة الاتصال هذه. عند بدء التطبيق قد يستخدم نموذج الوكيل المحفوظ صراحةً كتلميح لاختيار نموذج الدردشة، دون اتصال تلقائي. يمكنك اختيار نموذج الدردشة بشكل مستقل من صفحة النماذج.", "Agent settings are saved without an automatic connection test. Chat does not use this endpoint. On startup, an explicitly saved Agent model may seed the Chat model selection without automatically connecting. You can select a Chat model independently on Models.")}</p>
          </form>
        </section>
        <section className="rounded-xl border border-borderSubtle bg-card p-4 space-y-3">
          <h2 className="font-semibold flex items-center gap-2"><Shield size={18} className="text-sky-400" aria-hidden="true" />{t("الأمان والخصوصية", "Security and privacy")}</h2>
          <p className="text-sm text-slate-400">{safeMode === null ? t("حالة الوضع الآمن غير معروفة.", "Safe Mode preference status is unknown.") : safeMode ? t("إعداد الوضع الآمن مفعّل؛ هذا ليس إثباتًا لتطبيق جميع الضوابط.", "Safe Mode preference enabled; this does not prove enforcement.") : t("إعداد الوضع الآمن غير مفعّل.", "Safe Mode preference disabled.")}</p>
          <p className="text-sm text-slate-400">{t("تم تعليق التحكم في MCP والجسر والمزودات السحابية حتى التحقق الأمني. لا يوجد تبديل واجهة يوهم بتطبيق الحماية.", "MCP startup, bridge startup and cloud providers are held pending security qualification.")}</p>
          <div className="rounded-lg bg-canvas border border-borderSubtle p-3 text-sm">
            <p className="font-medium">{t("المفتاح السابق", "Legacy credential")}</p>
            <p className="mt-1 text-slate-400">
              {config.openai_api_key_saved === null ? t("الحالة غير معروفة", "Status unknown") :
                config.openai_api_key_saved ? t("محفوظ دون عرضه", "Retained, not displayed") : t("لا يوجد مفتاح سابق", "None saved")}
            </p>
            <p className="mt-1 text-xs text-slate-400">{t("استخدام أو استبدال أو مسح المفتاح معلق حتى تأهيل التخزين الآمن وربط المزود.", "Using, replacing or clearing the credential is held pending secure storage and provider binding.")}</p>
          </div>
        </section>
        <section className="rounded-xl border border-borderSubtle bg-card p-4 space-y-3">
          <h2 className="font-semibold flex items-center gap-2"><Download size={18} className="text-sky-400" aria-hidden="true" />{t("التحديثات", "Updates")}</h2>
          <button type="button" onClick={onCheckUpdates} className="min-h-10 rounded-lg border border-borderSubtle px-4 text-sm">{t("فحص التحديثات", "Check updates")}</button>
          {updateInfo && <p role="status" className="text-sm text-slate-400" dir="ltr">{updateInfo.update_available ? "Update available: " + updateInfo.latest_version : "No update reported · " + updateInfo.current_version}</p>}
        </section>
      </div>
    </div>
  );
};
