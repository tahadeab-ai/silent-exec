import React from "react";
import { Smartphone, Wrench } from "lucide-react";

interface McpToolsViewProps {
  isArabic: boolean;
}

// No MCP details (including launch arguments or credentials) are read by this
// renderer. Existing legacy configuration is untouched by opening this tab.
export const McpToolsView: React.FC<McpToolsViewProps> = ({ isArabic }) => (
  <div className="h-full overflow-y-auto workspace-page space-y-5">
    <div>
      <h1 className="text-lg font-bold text-slate-100">
        {isArabic ? "خوادم الأدوات و MCP" : "MCP Servers & Bridges"}
      </h1>
      <p className="text-xs text-slate-400">
        {isArabic
          ? "إعدادات الأدوات القديمة محفوظة؛ لا تُحمّل الأدوات في إصدار الدردشة فقط."
          : "Existing tool configuration is preserved; no tools are loaded in this Chat-only build."}
      </p>
    </div>
    <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
      <section className="rounded-2xl border border-borderSubtle bg-card p-4 space-y-3">
        <h2 className="flex items-center gap-2 text-sm font-bold text-slate-100">
          <Wrench className="w-4 h-4 text-sky-400" aria-hidden="true" />
          {isArabic ? "أدوات MCP" : "MCP tools"}
        </h2>
        <p className="text-xs text-slate-400">
          {isArabic ? "عرض الإعدادات وتعديلها والتشغيل مؤجلة حتى التحقق الأمني." : "Configuration access, edits and execution are held pending qualification."}
        </p>
        <span className="inline-flex items-center gap-1.5 text-xs text-slate-300">
          {isArabic ? "غير مفعّل في هذا الإصدار" : "Not enabled in this build"}
        </span>
      </section>
      <section className="rounded-2xl border border-borderSubtle bg-card p-4 space-y-3">
        <h2 className="flex items-center gap-2 text-sm font-bold text-slate-100">
          <Smartphone className="w-4 h-4 text-sky-400" aria-hidden="true" />
          {isArabic ? "جسر أندرويد المحلي (LAN Bridge)" : "Android LAN Bridge"}
        </h2>
        <p className="text-xs text-slate-400">
          {isArabic ? "بدء الجسر معلق حتى تأهيل المصادقة والربط." : "Bridge startup is held until authentication and binding are qualified."}
        </p>
        <button type="button" disabled className="px-3.5 py-1.5 rounded-xl border border-borderSubtle text-xs font-semibold text-slate-400 disabled:opacity-60">
          {isArabic ? "التشغيل معلق" : "Startup held"}
        </button>
      </section>
    </div>
  </div>
);
