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
export type ModeSaveStatus = { phase: "pending" | "failed"; requested: string } | null;
export type EndpointSaveStatus = { phase: "pending" | "failed"; submitted: string } | null;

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
  const modeSaveRef = React.useRef<ModeSaveStatus>(null);
  const [modeSave, setModeSave] = useState<ModeSaveStatus>(null);
  const endpointSaveRef = React.useRef<EndpointSaveStatus>(null);
  const [endpointSave, setEndpointSave] = useState<EndpointSaveStatus>(null);
  // Keep the endpoint draft across tab navigation and acknowledge only the
  // submitted value. A newer edit stays local even when the old save returns.
  const [endpointDraft, setEndpointDraft] = useState(DEFAULT_CONFIG.ollama_url);
  const endpointEdited = React.useRef(false);
  const [agentModelDraft, setAgentModelDraft] = useState(DEFAULT_CONFIG.ollama_model);
  const agentModelEdited = React.useRef(false);
  const agentModelSaveRef = React.useRef<EndpointSaveStatus>(null);
  const [agentModelSave, setAgentModelSave] = useState<EndpointSaveStatus>(null);
  const changeAgentModelDraft = (value: string) => {
    agentModelEdited.current = true;
    setAgentModelDraft(value);
  };
  const updateAgentModelSave = (status: EndpointSaveStatus) => {
    agentModelSaveRef.current = status;
    setAgentModelSave(status);
  };
  const changeEndpointDraft = (value: string) => {
    endpointEdited.current = true;
    setEndpointDraft(value);
  };
  const updateModeSave = (status: ModeSaveStatus) => {
    modeSaveRef.current = status;
    setModeSave(status);
  };
  const updateEndpointSave = (status: EndpointSaveStatus) => {
    endpointSaveRef.current = status;
    setEndpointSave(status);
  };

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
  const [chatModel, setChatModel] = useState("");
  const [modelDiscovery, setModelDiscovery] = useState<"idle" | "loading" | "ready" | "error">("idle");
  const [modelSelectError, setModelSelectError] = useState(false);
  const [modelSelecting, setModelSelecting] = useState(false);
  const modelOperation = React.useRef(false);
  const chatSelectionEpoch = React.useRef(0);
  const modelTestRequest = React.useRef(0);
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
    if (modelOperation.current) return;
    modelOperation.current = true;
    setModelDiscovery("loading");
    setTestResult(null);
    setModelSelectError(false);
    try {
      setOllamaModels(await tauriInvoke<string[]>("local_chat_model_discover"));
      setModelDiscovery("ready");
    } catch {
      setOllamaModels([]);
      setModelDiscovery("error");
    } finally {
      modelOperation.current = false;
    }
  };
  const selectChatModel = async (model: string) => {
    if (modelOperation.current || modelDiscovery !== "ready") return;
    modelOperation.current = true;
    chatSelectionEpoch.current++;
    setModelSelecting(true);
    setModelSelectError(false);
    setTestResult(null);
    try {
      const acknowledged = await tauriInvoke<string>("local_chat_model_select", { model });
      if (acknowledged !== model) throw new Error("Selection not confirmed.");
      chatSelectionEpoch.current++;
      setChatModel(acknowledged);
    } catch {
      setModelSelectError(true);
    } finally {
      setModelSelecting(false);
      modelOperation.current = false;
    }
  };
  const testChatModel = async () => {
    if (modelOperation.current || !chatModel.trim()) return;
    modelOperation.current = true;
    setIsTesting(true);
    setTestResult(null);
    const requestId = ++modelTestRequest.current;
    const expectedModel = chatModel;
    const selectionEpoch = chatSelectionEpoch.current;
    const stillCurrent = () => modelTestRequest.current === requestId && chatSelectionEpoch.current === selectionEpoch;
    try {
      const result = await tauriInvoke<BackendTestResult>("local_chat_model_test", { expectedModel, requestId });
      if (stillCurrent() && result.model === expectedModel && result.request_id === requestId) setTestResult(result);
      else if (stillCurrent()) throw new Error("Local Chat test response mismatch.");
    } catch {
      if (stillCurrent()) setTestResult({ model: expectedModel, request_id: requestId, success: false, latency_ms: 0, message: isArabic
        ? "تعذر تأكيد اختبار الدردشة المحلية. لم يُحفظ تبادل في سجلك."
        : "Local Chat test was not confirmed. No user history exchange was saved." });
    } finally {
      setIsTesting(false);
      modelOperation.current = false;
    }
  };

  const refreshSystemState = async () => {
    // Capture before any startup IPC can be delayed by an acknowledged selection.
    const selectionEpoch = chatSelectionEpoch.current;
    try {
      const cfg = await tauriInvoke<AppConfigDto>("get_app_config");
      setConfig(cfg);
      if (!endpointEdited.current && !endpointSaveRef.current) setEndpointDraft(cfg.ollama_url);
      if (!agentModelEdited.current && !agentModelSaveRef.current) setAgentModelDraft(cfg.ollama_model);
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
    // Read the process-local Chat selection only. No startup discovery,
    // connection test, or network request to the stored Agent endpoint.
    try {
      const selected = await tauriInvoke<string | null>("local_chat_model_selected");
      if (chatSelectionEpoch.current === selectionEpoch) {
        chatSelectionEpoch.current++;
        setChatModel(selected ?? "");
      }
    } catch { /* no selected Chat model is asserted */ }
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
    // Ref gates admission synchronously, before a pending-state render.
    if (!query || isRunning || approvalToken !== null || selectedHistoryId !== null || modeSaveRef.current) return;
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
    const requestedMode = patch.mode;
    const submittedEndpoint = patch.ollama_url;
    const submittedAgentModel = patch.ollama_model;
    if ((requestedMode !== undefined && modeSaveRef.current?.phase === "pending") ||
        (submittedEndpoint !== undefined && endpointSaveRef.current?.phase === "pending") ||
        (submittedAgentModel !== undefined && agentModelSaveRef.current?.phase === "pending")) return;
    if (requestedMode !== undefined) updateModeSave({ phase: "pending", requested: requestedMode });
    if (submittedEndpoint !== undefined) updateEndpointSave({ phase: "pending", submitted: submittedEndpoint });
    if (submittedAgentModel !== undefined) updateAgentModelSave({ phase: "pending", submitted: submittedAgentModel });
    configWriteQueue.current = configWriteQueue.current.then(async () => {
      try {
        await tauriInvoke("save_app_config", {
          language: patch.language, mode: patch.mode,
          fastRouterEnabled: patch.fast_router_enabled, disableThinking: patch.disable_thinking,
          omniparserUrl: patch.omniparser_url, disabledTools: patch.disabled_tools,
          backend: patch.backend, ollamaUrl: patch.ollama_url, ollamaModel: patch.ollama_model,
        });
        setConfig((previous) => ({ ...previous, ...patch }));
        if (requestedMode !== undefined) updateModeSave(null);
        if (submittedEndpoint !== undefined) {
          setEndpointDraft((draft) => draft.trim() === submittedEndpoint ? submittedEndpoint : draft);
          updateEndpointSave(null);
        }
        if (submittedAgentModel !== undefined) {
          setAgentModelDraft((draft) => draft.trim() === submittedAgentModel ? submittedAgentModel : draft);
          updateAgentModelSave(null);
        }
        setSettingsError(false);
      } catch {
        if (requestedMode !== undefined) updateModeSave({ phase: "failed", requested: requestedMode });
        if (submittedEndpoint !== undefined) updateEndpointSave({ phase: "failed", submitted: submittedEndpoint });
        if (submittedAgentModel !== undefined) updateAgentModelSave({ phase: "failed", submitted: submittedAgentModel });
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
        activeModel={chatModel}
        isArabic={isArabic}
      />
      <main className="flex-1 min-w-0 h-full overflow-hidden flex flex-col">
        {settingsError && <p role="alert" className="shrink-0 text-sm text-rose-400 px-4 py-2 border-b border-borderSubtle">{isArabic ? "تعذر تحميل أو حفظ الإعدادات. لم يتم تأكيد التغيير." : "Settings could not be loaded or saved. The change was not confirmed."}</p>}
        <div className="flex-1 min-h-0 overflow-hidden">
        <div className={activeTab === "chat" ? "h-full" : "hidden"}>
          <ChatView model={chatModel} isArabic={isArabic} />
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
              if (composerText.length > 0 && !window.confirm(isArabic
                ? "هل تريد تجاهل مسودة المهمة الحالية وبدء مهمة جديدة؟"
                : "Discard the current task draft and start a new task?")) return;
              setComposerText("");
              setSelectedHistoryId(null);
              setTurns([]);
              setTakeoverReason(null);
            }}
            isRunning={isRunning}
            mode={config.mode}
            modeSave={modeSave}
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
            activeModel={chatModel}
            discovery={modelDiscovery}
            selectError={modelSelectError}
            isSelecting={modelSelecting}
            onSelectModel={(m) => void selectChatModel(m)}
            onRefreshModels={() => void refreshModels()}
            onTestBackend={() => void testChatModel()}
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
            modeSave={modeSave}
            endpointSave={endpointSave}
            endpoint={endpointDraft}
            onEndpointChange={changeEndpointDraft}
            agentModel={agentModelDraft}
            agentModelSave={agentModelSave}
            onAgentModelChange={changeAgentModelDraft}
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
