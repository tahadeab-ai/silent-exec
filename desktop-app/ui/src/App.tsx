import React, { useEffect, useState } from "react";
import { Sidebar, type DesktopTab } from "./components/Sidebar";
import { ChatView } from "./views/ChatView";
import { AgentView, type AgentTurn } from "./views/AgentView";
import { ModelsView } from "./views/ModelsView";
import { McpToolsView } from "./views/McpToolsView";
import { SettingsView } from "./views/SettingsView";
import {
  tauriInvoke,
  tauriListen,
  type AppConfigDto,
  type AgentHistoryRecord,
  type BackendTestResult,
  type BridgeStatusResponse,
  type ExecutionReport,
  type McpHubServerEntry,
  type McpHubTool,
  type SystemHealthDto,
  type UpdateInfoDto,
} from "./types/tauri";

const DEFAULT_CONFIG: AppConfigDto = {
  language: "ar",
  mode: "silent",
  active_model_tag: "v0.2.0-model",
  fast_router_enabled: true,
  disable_thinking: true,
  omniparser_url: "",
  disabled_tools: [],
  backend: "ollama",
  ollama_url: "http://127.0.0.1:11434",
  ollama_model: "qwen3.5:4b",
  openai_api_key_saved: null,
  bridge_running: false,
  bridge_url: null,
  bridge_token: null,
};

export type Appearance = "system" | "light" | "dark";

function initialAppearance(): Appearance {
  try {
    const value = localStorage.getItem("silentexec-appearance");
    return value === "light" || value === "dark" ? value : "system";
  } catch {
    return "system";
  }
}

export function App() {
  const [activeTab, setActiveTab] = useState<DesktopTab>("chat");
  const [sidebarCollapsed, setSidebarCollapsed] = useState(false);
  const [config, setConfig] = useState<AppConfigDto>(DEFAULT_CONFIG);
  const [safeMode, setSafeMode] = useState<boolean | null>(null);
  const [appearance, setAppearance] = useState<Appearance>(initialAppearance);
  const [settingsError, setSettingsError] = useState(false);
  const configWriteQueue = React.useRef<Promise<void>>(Promise.resolve());

  const [turns, setTurns] = useState<AgentTurn[]>([]);
  const [composerText, setComposerText] = useState("");
  const [isRunning, setIsRunning] = useState(false);
  const [takeoverReason, setTakeoverReason] = useState<string | null>(null);
  const [approvalToken, setApprovalToken] = useState<number | null>(null);
  const stopRequested = React.useRef(false);
  const [agentHistory, setAgentHistory] = useState<AgentHistoryRecord[]>([]);
  const [historyError, setHistoryError] = useState(false);
  const [selectedHistoryId, setSelectedHistoryId] = useState<number | null>(null);
  const historyRequest = React.useRef(0);

  const [ollamaModels, setOllamaModels] = useState<string[]>([]);
  const [modelDiscovery, setModelDiscovery] = useState<"loading" | "ready" | "error">("loading");
  const [testResult, setTestResult] = useState<BackendTestResult | null>(null);
  const [isTesting, setIsTesting] = useState(false);

  const [mcpServers, setMcpServers] = useState<McpHubServerEntry[]>([]);
  const [mcpTools, setMcpTools] = useState<McpHubTool[]>([]);
  const [bridgeStatus, setBridgeStatus] = useState<BridgeStatusResponse>({ is_running: false });
  const [updateInfo, setUpdateInfo] = useState<UpdateInfoDto | null>(null);

  const isArabic = config.language !== "en";

  useEffect(() => {
    document.documentElement.lang = isArabic ? "ar" : "en";
    document.documentElement.dir = isArabic ? "rtl" : "ltr";
  }, [isArabic]);

  useEffect(() => {
    const media = window.matchMedia("(prefers-color-scheme: dark)");
    const apply = () => {
      document.documentElement.dataset.theme = appearance === "system" ? (media.matches ? "dark" : "light") : appearance;
    };
    apply();
    media.addEventListener("change", apply);
    try { localStorage.setItem("silentexec-appearance", appearance); } catch {}
    return () => media.removeEventListener("change", apply);
  }, [appearance]);

  const refreshModels = async () => {
    setModelDiscovery("loading");
    try {
      setOllamaModels(await tauriInvoke<string[]>("list_ollama_models"));
      setModelDiscovery("ready");
    } catch {
      setModelDiscovery("error");
    }
  };

  const refreshSystemState = async () => {
    try {
      const cfg = await tauriInvoke<AppConfigDto>("get_app_config");
      setConfig(cfg);
      setSettingsError(false);
      setBridgeStatus({
        is_running: cfg.bridge_running,
        address: cfg.bridge_url,
        token: cfg.bridge_token,
      });
    } catch {
      setSettingsError(true);
    }
    try {
      const health = await tauriInvoke<SystemHealthDto>("check_system_health");
      setSafeMode(health.safe_mode);
      setMcpServers(health.mcp_servers);
    } catch {}
    await refreshModels();
  };

  useEffect(() => {
    void refreshSystemState();
    let unlistenTakeover: (() => void) | undefined;
    void tauriListen<string>("agent://human-takeover", (payload) => {
      setTakeoverReason(payload);
      setIsRunning(false);
    }).then((fn) => {
      unlistenTakeover = fn;
    });
    return () => {
      unlistenTakeover?.();
    };
  }, []);

  const refreshAgentHistory = async () => {
    const request = ++historyRequest.current;
    try {
      const records = await tauriInvoke<AgentHistoryRecord[]>("list_agent_history");
      if (request === historyRequest.current) {
        setAgentHistory(records);
        setHistoryError(false);
      }
    } catch {
      // Keep the last readable history; never silently clear it.
      if (request === historyRequest.current) setHistoryError(true);
    }
  };

  useEffect(() => {
    if (activeTab === "agent") void refreshAgentHistory();
  }, [activeTab]);

  const handleSendGoal = async (overrideQuery?: string) => {
    const query = (overrideQuery ?? composerText).trim();
    if (!query || isRunning || approvalToken !== null || selectedHistoryId !== null) return;
    stopRequested.current = false;
    if (!overrideQuery) setComposerText("");
    setTakeoverReason(null);
    setIsRunning(true);
    setTurns((prev) => [...prev, { id: `u-${Date.now()}`, role: "user", text: query }]);

    try {
      const report = await tauriInvoke<ExecutionReport>("run_agent_task", { query });
      setTurns((prev) => [
        ...prev,
        { id: `a-${Date.now()}`, role: "assistant", text: report.message, report },
      ]);
      if (report.requires_confirm && !stopRequested.current) {
        setTakeoverReason(report.message);
        setApprovalToken(report.pending_step_index ?? null);
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      setTurns((prev) => [
        ...prev,
        { id: `e-${Date.now()}`, role: "assistant", text: msg },
      ]);
    } finally {
      setIsRunning(false);
      void refreshAgentHistory();
    }
  };

  const handleStop = async () => {
    stopRequested.current = true;
    try {
      await tauriInvoke("cancel_agent_task");
      setApprovalToken(null);
      setTakeoverReason(null);
    } catch (err) {
      stopRequested.current = false;
      setTurns((prev) => [...prev, { id: `e-${Date.now()}`, role: "assistant", text: String(err) }]);
    }
    void refreshAgentHistory();
    // Keep the running indicator until the native operation returns.
  };

  const handleApproval = async (approved: boolean) => {
    if (approvalToken === null || isRunning || selectedHistoryId !== null) return;
    const token = approvalToken;
    stopRequested.current = false;
    setTakeoverReason(null);
    setApprovalToken(null);
    setIsRunning(true);
    try {
      const report = await tauriInvoke<ExecutionReport>("approve_tool_call", { approved, approvalToken: token });
      setTurns((prev) => [
        ...prev,
        { id: `c-${Date.now()}`, role: "assistant", text: report.message, report },
      ]);
    } catch (err) {
      setTurns((prev) => [...prev, { id: `e-${Date.now()}`, role: "assistant", text: String(err) }]);
    } finally {
      setIsRunning(false);
      void refreshAgentHistory();
    }
  };

  const handleUpdateConfig = (patch: Partial<AppConfigDto>) => {
    configWriteQueue.current = configWriteQueue.current.then(async () => {
      try {
        await tauriInvoke("save_app_config", {
          language: patch.language, mode: patch.mode,
          fastRouterEnabled: patch.fast_router_enabled, disableThinking: patch.disable_thinking,
          omniparserUrl: patch.omniparser_url, disabledTools: patch.disabled_tools,
          backend: patch.backend, ollamaUrl: patch.ollama_url, ollamaModel: patch.ollama_model,
        });
        setConfig((previous) => ({ ...previous, ...patch }));
        setSettingsError(false);
        setTestResult(null);
      } catch {
        setSettingsError(true);
      }
    });
  };

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-canvas text-slate-100">
      <Sidebar
        activeTab={activeTab}
        onSelectTab={setActiveTab}
        collapsed={sidebarCollapsed}
        onToggleCollapse={() => setSidebarCollapsed((v) => !v)}
        activeModel={config.ollama_model}
        isArabic={isArabic}
      />
      <main className="flex-1 min-w-0 h-full overflow-hidden flex flex-col">
        {settingsError && <p role="alert" className="shrink-0 text-sm text-rose-400 px-4 py-2 border-b border-borderSubtle">{isArabic ? "تعذر تحميل أو حفظ الإعدادات. لم يتم تأكيد التغيير." : "Settings could not be loaded or saved. The change was not confirmed."}</p>}
        <div className="flex-1 min-h-0 overflow-hidden">
        <div className={activeTab === "chat" ? "h-full" : "hidden"}>
          <ChatView model={config.ollama_model} isArabic={isArabic} />
        </div>
        {activeTab === "agent" && (
          <AgentView
            turns={turns}
            composerText={composerText}
            onComposerChange={setComposerText}
            onSend={handleSendGoal}
            onStop={handleStop}
            history={agentHistory}
            historyError={historyError}
            selectedHistoryId={selectedHistoryId}
            historyLocked={isRunning || approvalToken !== null}
            onSelectHistory={(id) => {
              if (!isRunning && approvalToken === null) setSelectedHistoryId(id);
            }}
            onClear={() => {
              if (isRunning || approvalToken !== null) {
                void handleStop();
                return;
              }
              setSelectedHistoryId(null);
              setTurns([]);
              setTakeoverReason(null);
            }}
            isRunning={isRunning}
            mode={config.mode}
            takeoverReason={takeoverReason}
            onAllowOnce={() => void handleApproval(true)}
            onDeny={() => void handleApproval(false)}
            onTakeOver={() => void handleStop()}
            isArabic={isArabic}
          />
        )}
        {activeTab === "models" && (
          <ModelsView
            ollamaModels={ollamaModels}
            activeModel={config.ollama_model}
            discovery={modelDiscovery}
            backend={config.backend}
            onSelectModel={(m) => handleUpdateConfig({ ollama_model: m, backend: "ollama" })}
            onRefreshModels={() => void refreshModels()}
            onTestBackend={() => {
              setIsTesting(true);
              void tauriInvoke<BackendTestResult>("test_ai_backend")
                .then(setTestResult)
                .catch((e) =>
                  setTestResult({ success: false, latency_ms: 0, message: String(e) })
                )
                .finally(() => setIsTesting(false));
            }}
            testResult={testResult}
            isTesting={isTesting}
            isArabic={isArabic}
          />
        )}
        {activeTab === "mcp" && (
          <McpToolsView
            servers={mcpServers}
            tools={mcpTools}
            bridgeStatus={bridgeStatus}
            onToggleServer={(name, enabled) =>
              void tauriInvoke<McpHubServerEntry[]>("toggle_mcp_server", { name, enabled })
                .then(setMcpServers)
                .catch(() => {})
            }
            onToggleBridge={(start) =>
              void tauriInvoke<BridgeStatusResponse>("toggle_lan_bridge", { enable: start })
                .then(setBridgeStatus)
                .catch(() => {})
            }
            onRefreshTools={() =>
              void tauriInvoke<McpHubTool[]>("list_available_tools").then(setMcpTools).catch(() => {})
            }
            isArabic={isArabic}
          />
        )}
        {activeTab === "settings" && (
          <SettingsView
            config={config}
            safeMode={safeMode}
            appearance={appearance}
            onAppearanceChange={setAppearance}
            settingsError={settingsError}
            updateInfo={updateInfo}
            onUpdateConfig={(patch) => void handleUpdateConfig(patch)}
            onCheckUpdates={() =>
              void tauriInvoke<UpdateInfoDto>("check_app_update").then(setUpdateInfo).catch(() => {})
            }
            isArabic={isArabic}
          />
        )}
        </div>
      </main>
    </div>
  );
}

export default App;
