import React from "react";
import { Bot, MessageCircle, Cpu, Wrench, Settings, PanelLeftClose, PanelLeftOpen, Zap } from "lucide-react";

export type DesktopTab = "chat" | "agent" | "models" | "mcp" | "settings";

interface SidebarProps {
  activeTab: DesktopTab;
  onSelectTab: (tab: DesktopTab) => void;
  collapsed: boolean;
  onToggleCollapse: () => void;
  activeModel: string;
  isArabic: boolean;
}

export const Sidebar: React.FC<SidebarProps> = ({
  activeTab, onSelectTab, collapsed, onToggleCollapse, activeModel, isArabic,
}) => {
  const t = (ar: string, en: string) => isArabic ? ar : en;
  const navItems = [
    { id: "chat" as const, label: t("الدردشة", "Chat"), icon: MessageCircle },
    { id: "agent" as const, label: t("الوكيل", "Agent"), icon: Bot },
    { id: "models" as const, label: t("النماذج", "Models"), icon: Cpu },
    { id: "mcp" as const, label: t("الأدوات", "Tools"), icon: Wrench },
    { id: "settings" as const, label: t("الإعدادات", "Settings"), icon: Settings },
  ];
  return (
    <aside data-collapsed={collapsed} className="workspace-nav shrink-0 border-e border-borderSubtle bg-card flex flex-col justify-between">
      <div className="p-3 space-y-5 min-w-0">
        <div className="flex items-center justify-between gap-2">
          <div className="nav-details min-w-0 flex items-center gap-2">
            <div className="w-8 h-8 flex-none rounded-xl bg-sky-500/15 text-sky-400 grid place-items-center">
              <Zap size={17} aria-hidden="true" />
            </div>
            <span className="truncate font-semibold text-sm">SilentExec</span>
          </div>
          <button type="button" onClick={onToggleCollapse}
            aria-label={collapsed ? t("توسيع القائمة", "Expand navigation") : t("طي القائمة", "Collapse navigation")}
            aria-expanded={!collapsed}
            className="nav-collapse-control nav-button flex items-center justify-center rounded-lg text-slate-400 hover:bg-slate-800 min-h-9 min-w-9">
            {collapsed ? <PanelLeftOpen size={17} aria-hidden="true" /> : <PanelLeftClose size={17} aria-hidden="true" />}
          </button>
        </div>
        <nav aria-label={t("مساحات العمل", "Workspaces")} className="space-y-1">
          {navItems.map(({ id, label, icon: Icon }) => (
            <button key={id} type="button" aria-label={label} title={label}
              aria-current={activeTab === id ? "page" : undefined} onClick={() => onSelectTab(id)}
              className={"nav-button w-full flex items-center min-h-10 gap-2.5 rounded-lg px-3 text-sm font-medium border " +
                (activeTab === id ? "bg-sky-500/15 border-sky-500/30 text-sky-400" : "border-transparent text-slate-400 hover:bg-slate-800 hover:text-slate-100")}>
              <Icon size={18} className="shrink-0" aria-hidden="true" />
              <span className="nav-label truncate">{label}</span>
            </button>
          ))}
        </nav>
      </div>
      <div className="nav-details border-t border-borderSubtle p-3">
        <p className="text-xs text-slate-400">{t("نموذج الدردشة المحدد", "Selected chat model")}</p>
        <p dir="ltr" className="mt-1 truncate text-sm font-medium" title={activeModel}>{activeModel || t("غير محدد", "Not selected")}</p>
        <p className="mt-1 text-xs text-slate-400">{t("حالة الاستدلال غير متحققة هنا", "Inference unverified here")}</p>
      </div>
    </aside>
  );
};
