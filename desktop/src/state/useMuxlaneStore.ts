import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Events,
  Methods,
  presetChatDriver,
  type AddHostInput,
  type AgentInstance,
  type AgentPreset,
  type ApprovalReply,
  type BotDefinition,
  type BotRunRecord,
  type ChatApprovalNoticeEvent,
  type ChatAttachment,
  type ChatDeltaEvent,
  type ChatListResult,
  type ChatSessionSummary,
  type ChatSubscribeResult,
  type DaemonConnectionStatus,
  type HostsState,
  type PendingApproval,
  type Project,
  type SessionViewMode,
  type Snapshot,
  type StreamingBehavior,
  type TermDataEvent,
  type TermReplayChunkEvent,
  type TermResyncEvent,
  type WorktreeListResult,
} from "../shared/protocol";
import {
  applyChatDelta,
  timelineFromHistory,
  type ChatTimelineState,
} from "../shared/timeline";
import {
  createWebSessionId,
  deriveTitleFromUrl,
  isWebSessionId,
  loadWebSessions,
  normalizeWebUrl,
  saveWebSessions,
  type WebSession,
} from "./webSessions";
import {
  closeTabInWorkspace,
  getVisibleWorkspaceView,
  loadHostWorkspaceTabs,
  openTabInWorkspace,
  reconcileWorkspaceTabsWithSnapshot,
  removeTabEverywhere,
  saveHostWorkspaceTabs,
  selectProjectWorkspace,
  toggleProjectWorkspacesMode,
  type HostWorkspaceTabsState,
} from "./workspaceTabs";

export interface ToastItem {
  id: string;
  message: string;
  level: "info" | "error" | "success";
}

export type TermStreamChunk =
  | { kind: "reset"; bytes: Uint8Array; isReplay?: boolean }
  | { kind: "append"; bytes: Uint8Array; isReplay?: boolean }
  | { kind: "exit" };

type TermListener = (chunk: TermStreamChunk) => void;

function decodeBase64ToBytes(b64: string): Uint8Array {
  if (!b64) return new Uint8Array(0);
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

export function encodeStringToBase64(str: string): string {
  const bytes = new TextEncoder().encode(str);
  let bin = "";
  for (let i = 0; i < bytes.length; i++) {
    bin += String.fromCharCode(bytes[i]);
  }
  return btoa(bin);
}

export interface MuxlaneStoreOptions {
  notificationsEnabled?: boolean;
  projectWorkspacesEnabled?: boolean;
}

export function isChatOnlySession(agent: AgentInstance | undefined): boolean {
  return Boolean(agent && !agent.tmux_session);
}

export function useMuxlaneStore(options: MuxlaneStoreOptions = {}) {
  const notificationsEnabledRef = useRef(options.notificationsEnabled ?? true);
  notificationsEnabledRef.current = options.notificationsEnabled ?? true;
  const projectWorkspacesEnabled = options.projectWorkspacesEnabled ?? true;
  const projectWorkspacesEnabledRef = useRef(projectWorkspacesEnabled);
  projectWorkspacesEnabledRef.current = projectWorkspacesEnabled;

  const [status, setStatus] = useState<DaemonConnectionStatus>({
    connected: false,
    connecting: true,
    socketPath: "",
    error: null,
  });
  const [hostsState, setHostsState] = useState<HostsState>({
    activeHostId: "local",
    hosts: [],
    tunnelStatus: null,
  });
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [chatSummaries, setChatSummaries] = useState<Record<string, ChatSessionSummary>>({});
  const [timelines, setTimelines] = useState<Record<string, ChatTimelineState>>({});
  const [workspaceTabs, setWorkspaceTabs] = useState<HostWorkspaceTabsState>(() =>
    loadHostWorkspaceTabs("local"),
  );
  const [webSessions, setWebSessions] = useState<WebSession[]>(() => loadWebSessions("local"));
  const [activeSection, setActiveSection] = useState<"workspace" | "dsh" | "bots">("workspace");
  const [globalApprovals, setGlobalApprovals] = useState<PendingApproval[]>([]);
  const [bots, setBots] = useState<BotDefinition[]>([]);
  const [botRuns, setBotRuns] = useState<BotRunRecord[]>([]);
  const [presetsByProject, setPresetsByProject] = useState<Record<string, AgentPreset[]>>({});
  const [worktreesByProject, setWorktreesByProject] = useState<Record<string, WorktreeListResult>>(
    {},
  );
  const [toasts, setToasts] = useState<ToastItem[]>([]);
  const [outdatedDaemon, setOutdatedDaemon] = useState(false);

  const chatSubsRef = useRef<Map<string, string>>(new Map());
  const pendingChatSubsRef = useRef<Set<string>>(new Set());
  const termListenersRef = useRef<Map<string, Set<TermListener>>>(new Map());
  const activeHostIdRef = useRef<string>(hostsState.activeHostId);
  const activeAgentRef = useRef<string | null>(null);
  const snapshotRef = useRef<Snapshot | null>(null);
  const webSessionsRef = useRef<WebSession[]>(webSessions);
  const prevProjectWorkspacesRef = useRef<boolean>(projectWorkspacesEnabled);

  const visibleView = useMemo(
    () =>
      getVisibleWorkspaceView(
        workspaceTabs,
        projectWorkspacesEnabled,
        snapshot?.agents ?? [],
        webSessions,
      ),
    [projectWorkspacesEnabled, snapshot?.agents, webSessions, workspaceTabs],
  );

  const activeProjectId = visibleView.activeProjectId;
  const openTabs = visibleView.openTabs;
  const activeTabId = visibleView.activeTabId;
  const activeAgentId = activeTabId && !isWebSessionId(activeTabId) ? activeTabId : null;
  const activeWebSessionId = activeTabId && isWebSessionId(activeTabId) ? activeTabId : null;

  // All open web session IDs across projects (kept mounted in background for instant switching)
  const mountedWebSessionIds = useMemo(() => {
    const ids = new Set<string>();
    const valid = new Set(webSessions.map((w) => w.id));
    for (const id of workspaceTabs.shared.tabs) {
      if (isWebSessionId(id) && valid.has(id)) ids.add(id);
    }
    for (const group of Object.values(workspaceTabs.byProject)) {
      for (const id of group.tabs) {
        if (isWebSessionId(id) && valid.has(id)) ids.add(id);
      }
    }
    if (activeWebSessionId && valid.has(activeWebSessionId)) {
      ids.add(activeWebSessionId);
    }
    return Array.from(ids);
  }, [activeWebSessionId, webSessions, workspaceTabs]);

  activeHostIdRef.current = hostsState.activeHostId;
  activeAgentRef.current = activeAgentId;
  snapshotRef.current = snapshot;
  webSessionsRef.current = webSessions;

  const updateWorkspaceTabs = useCallback(
    (updater: (prev: HostWorkspaceTabsState) => HostWorkspaceTabsState) => {
      setWorkspaceTabs((prev) => {
        const next = updater(prev);
        saveHostWorkspaceTabs(activeHostIdRef.current, next);
        return next;
      });
    },
    [],
  );

  const updateWebSessions = useCallback((updater: (prev: WebSession[]) => WebSession[]) => {
    setWebSessions((prev) => {
      const next = updater(prev);
      saveWebSessions(activeHostIdRef.current, next);
      return next;
    });
  }, []);

  // Switch loaded per-host workspace tabs & web sessions whenever activeHostId changes
  const lastLoadedHostRef = useRef<string>(hostsState.activeHostId);
  useEffect(() => {
    if (lastLoadedHostRef.current !== hostsState.activeHostId) {
      lastLoadedHostRef.current = hostsState.activeHostId;
      setWorkspaceTabs(loadHostWorkspaceTabs(hostsState.activeHostId));
      setWebSessions(loadWebSessions(hostsState.activeHostId));
    }
  }, [hostsState.activeHostId]);

  // Project/merge tabs cleanly when toggling project-scoped workspaces setting
  useEffect(() => {
    if (prevProjectWorkspacesRef.current !== projectWorkspacesEnabled) {
      prevProjectWorkspacesRef.current = projectWorkspacesEnabled;
      updateWorkspaceTabs((prev) =>
        toggleProjectWorkspacesMode(
          prev,
          projectWorkspacesEnabled,
          snapshotRef.current?.agents ?? [],
          webSessionsRef.current,
        ),
      );
    }
  }, [projectWorkspacesEnabled, updateWorkspaceTabs]);

  const pushToast = useCallback((message: string, level: ToastItem["level"] = "info") => {
    const id = `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
    setToasts((prev) => [...prev.slice(-4), { id, message, level }]);
    setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, 4500);
  }, []);

  const dismissToast = useCallback((id: string) => {
    setToasts((prev) => prev.filter((t) => t.id !== id));
  }, []);

  const refreshState = useCallback(async () => {
    try {
      let chatUnsupported = false;
      const [snap, chatList, botList, runsRes] = await Promise.all([
        window.muxlane.rpc<Snapshot>(Methods.STATE_LIST),
        window.muxlane.rpc<ChatListResult>(Methods.CHAT_LIST).catch((err) => {
          const msg = err instanceof Error ? err.message : String(err);
          if (msg.includes("unknown method") || msg.includes("unknown_method")) {
            chatUnsupported = true;
          }
          return { sessions: [] };
        }),
        window.muxlane.rpc<{ bots: BotDefinition[] }>(Methods.BOT_LIST).catch(() => ({ bots: [] })),
        window.muxlane
          .rpc<{ runs: BotRunRecord[] }>(Methods.BOT_RUNS, { limit: 60 })
          .catch(() => ({ runs: [] })),
      ]);

      setOutdatedDaemon(chatUnsupported);
      setSnapshot(snap);
      const summaryMap: Record<string, ChatSessionSummary> = {};
      for (const s of chatList.sessions ?? []) {
        summaryMap[s.agent] = s;
      }
      setChatSummaries(summaryMap);
      setBots(botList.bots ?? []);
      setBotRuns(runsRes.runs ?? []);

      const validProjectIds = new Set(snap.projects.map((p) => p.id));
      const filteredWeb = webSessionsRef.current.filter((w) => validProjectIds.has(w.projectId));
      if (filteredWeb.length !== webSessionsRef.current.length) {
        updateWebSessions(() => filteredWeb);
      }
      updateWorkspaceTabs((prev) =>
        reconcileWorkspaceTabsWithSnapshot(
          prev,
          snap.projects,
          snap.agents,
          projectWorkspacesEnabledRef.current,
          filteredWeb,
        ),
      );
    } catch (err) {
      pushToast(`刷新状态失败: ${(err as Error).message}`, "error");
    }
  }, [pushToast, updateWebSessions, updateWorkspaceTabs]);

  const ensureChatSubscribed = useCallback(async (agentId: string) => {
    if (chatSubsRef.current.has(agentId) || pendingChatSubsRef.current.has(agentId)) return;
    pendingChatSubsRef.current.add(agentId);
    try {
      const res = await window.muxlane.rpc<ChatSubscribeResult>(Methods.CHAT_SUBSCRIBE, {
        agent: agentId,
      });
      chatSubsRef.current.set(agentId, res.sub_id);
      const tl = timelineFromHistory(res.history);
      setTimelines((prev) => ({ ...prev, [agentId]: tl }));
      if (tl.pending_approvals.length > 0) {
        setGlobalApprovals((prev) => {
          const rest = prev.filter((a) => a.agent !== agentId);
          return [...rest, ...tl.pending_approvals];
        });
      }
    } catch {
      // Pure Shell or unavailable chat session; Terminal view handles it cleanly.
    } finally {
      pendingChatSubsRef.current.delete(agentId);
    }
  }, []);

  const unsubscribeChat = useCallback(async (agentId: string) => {
    const subId = chatSubsRef.current.get(agentId);
    if (!subId) return;
    chatSubsRef.current.delete(agentId);
    await window.muxlane.rpc(Methods.CHAT_UNSUBSCRIBE, { sub_id: subId }).catch(() => {});
  }, []);

  // Wire daemon status + hosts + real-time push event listeners
  useEffect(() => {
    let mounted = true;
    void window.muxlane.listHosts().then((hs) => {
      if (mounted) setHostsState(hs);
    }).catch(() => {});

    void window.muxlane.getStatus().then((st) => {
      if (!mounted) return;
      setStatus(st);
      if (st.connected) void refreshState();
    });

    const offHosts = window.muxlane.onHostsChanged((hs) => {
      if (!mounted) return;
      setHostsState(hs);
    });

    const offStatus = window.muxlane.onStatus((next) => {
      if (!mounted) return;
      setStatus(next);
      if (next.connected) {
        // Re-sync state and clear stale subscription ids after reconnect or host switch.
        chatSubsRef.current.clear();
        pendingChatSubsRef.current.clear();
        void refreshState().then(() => {
          if (activeAgentRef.current) {
            void ensureChatSubscribed(activeAgentRef.current);
          }
        });
      }
    });

    const offEvent = window.muxlane.onEvent((msg) => {
      if (!mounted) return;
      switch (msg.event) {
        case Events.STATE_CHANGED:
        case Events.AGENT_STATUS:
          void refreshState();
          break;
        case Events.BOT_UPDATED:
        case Events.BOT_RUN_UPDATED:
          void refreshState();
          break;
        case Events.CHAT_DELTA: {
          const ev = msg.params as ChatDeltaEvent;
          setTimelines((prev) => {
            const cur = prev[ev.agent] ?? {
              agent: ev.agent,
              seq: 0,
              meta: {
                driver: "terminal_pty",
                supports_chat_input: true,
                supports_terminal_switch: true,
                has_pty: true,
                available_models: [],
                available_thinking_levels: [],
                available_commands: [],
                queued_messages: [],
                tasks: [],
                subagents: [],
                background_jobs: [],
                is_streaming: false,
              },
              entries: [],
              pending_approvals: [],
            };
            const next = applyChatDelta(cur, ev);
            if (next === cur) return prev;
            return { ...prev, [ev.agent]: next };
          });
          if (ev.delta.op === "meta_updated") {
            const updatedMeta = ev.delta.meta;
            setChatSummaries((prev) => ({
              ...prev,
              [ev.agent]: {
                agent: ev.agent,
                meta: updatedMeta,
                pending_approvals: prev[ev.agent]?.pending_approvals ?? 0,
                seq: ev.seq,
              },
            }));
          } else if (ev.delta.op === "approval_requested") {
            const approval = ev.delta.approval;
            setGlobalApprovals((prev) => [
              ...prev.filter((a) => a.id !== approval.id),
              approval,
            ]);
            if (
              notificationsEnabledRef.current &&
              typeof Notification !== "undefined" &&
              Notification.permission === "granted" &&
              (document.hidden || activeAgentRef.current !== approval.agent)
            ) {
              new Notification(`Muxlane · ${approval.title}`, {
                body: approval.message || "有会话等待你的审批确认",
              });
            }
          } else if (ev.delta.op === "approval_resolved") {
            const resolvedId = ev.delta.approval_id;
            setGlobalApprovals((prev) => prev.filter((a) => a.id !== resolvedId));
          }
          break;
        }
        case Events.CHAT_APPROVAL: {
          const notice = msg.params as ChatApprovalNoticeEvent;
          if (notice.approval) {
            const ap = notice.approval;
            setGlobalApprovals((prev) => [...prev.filter((a) => a.id !== ap.id), ap]);
            if (
              notificationsEnabledRef.current &&
              typeof Notification !== "undefined" &&
              Notification.permission === "granted" &&
              (document.hidden || activeAgentRef.current !== ap.agent)
            ) {
              new Notification(`Muxlane · ${ap.title}`, {
                body: ap.message || "有会话等待你的审批确认",
              });
            }
          }
          if (notice.resolved_id) {
            setGlobalApprovals((prev) => prev.filter((a) => a.id !== notice.resolved_id));
          }
          break;
        }
        case Events.TERM_DATA: {
          const td = msg.params as TermDataEvent;
          const listeners = termListenersRef.current.get(td.agent);
          if (listeners && listeners.size > 0) {
            const bytes = decodeBase64ToBytes(td.data_b64);
            for (const fn of listeners) fn({ kind: "append", bytes, isReplay: false });
          }
          break;
        }
        case Events.TERM_RESYNC: {
          const tr = msg.params as TermResyncEvent;
          const listeners = termListenersRef.current.get(tr.agent);
          if (listeners && listeners.size > 0) {
            const bytes = decodeBase64ToBytes(tr.replay_b64);
            for (const fn of listeners) fn({ kind: "reset", bytes, isReplay: true });
          }
          break;
        }
        case Events.TERM_REPLAY_CHUNK: {
          const rc = msg.params as TermReplayChunkEvent;
          const listeners = termListenersRef.current.get(rc.agent);
          if (listeners && listeners.size > 0) {
            const bytes = decodeBase64ToBytes(rc.data_b64);
            const kind = rc.chunk_index === 0 ? "reset" : "append";
            for (const fn of listeners) fn({ kind, bytes, isReplay: true });
          }
          break;
        }
        case Events.TERM_EXIT: {
          const te = msg.params as { agent: string };
          const listeners = termListenersRef.current.get(te.agent);
          if (listeners && listeners.size > 0) {
            for (const fn of listeners) fn({ kind: "exit" });
          }
          break;
        }
      }
    });

    return () => {
      mounted = false;
      offHosts();
      offStatus();
      offEvent();
    };
  }, [ensureChatSubscribed, refreshState]);

  const selectProject = useCallback(
    (projectId: string) => {
      setActiveSection("workspace");
      updateWorkspaceTabs((prev) => selectProjectWorkspace(prev, projectId));
    },
    [updateWorkspaceTabs],
  );

  const openTab = useCallback(
    (tabId: string) => {
      setActiveSection("workspace");
      if (isWebSessionId(tabId)) {
        const ws = webSessionsRef.current.find((w) => w.id === tabId);
        updateWorkspaceTabs((prev) =>
          openTabInWorkspace(
            prev,
            tabId,
            ws?.projectId ?? null,
            projectWorkspacesEnabledRef.current,
          ),
        );
        return;
      }
      const agent = snapshotRef.current?.agents.find((a) => a.id === tabId);
      updateWorkspaceTabs((prev) =>
        openTabInWorkspace(
          prev,
          tabId,
          agent?.project ?? null,
          projectWorkspacesEnabledRef.current,
        ),
      );
      if (isChatOnlySession(agent)) {
        void ensureChatSubscribed(tabId);
      }
      if (agent && (!agent.seen || agent.status === "done" || agent.status === "failed")) {
        void window.muxlane.rpc(Methods.AGENT_MARK_SEEN, { agent: tabId }).catch(() => {});
      }
    },
    [ensureChatSubscribed, updateWorkspaceTabs],
  );

  const openAgent = openTab;

  const closeTab = useCallback(
    (tabId: string) => {
      if (!isWebSessionId(tabId)) {
        void unsubscribeChat(tabId);
      }
      const ownerProjectId = isWebSessionId(tabId)
        ? (webSessionsRef.current.find((w) => w.id === tabId)?.projectId ?? null)
        : (snapshotRef.current?.agents.find((a) => a.id === tabId)?.project ?? null);
      updateWorkspaceTabs((prev) =>
        closeTabInWorkspace(prev, tabId, ownerProjectId, projectWorkspacesEnabledRef.current),
      );
    },
    [unsubscribeChat, updateWorkspaceTabs],
  );

  const createWebSession = useCallback(
    (opts: { projectId: string; url: string; title?: string }): WebSession => {
      const normalizedUrl = normalizeWebUrl(opts.url);
      if (!normalizedUrl) {
        throw new Error("请输入要访问的网页地址");
      }
      const customTitle = opts.title?.trim() || "";
      const session: WebSession = {
        id: createWebSessionId(),
        projectId: opts.projectId,
        title: customTitle || deriveTitleFromUrl(normalizedUrl),
        titleIsCustom: Boolean(customTitle),
        url: normalizedUrl,
        createdAt: Date.now(),
      };
      updateWebSessions((prev) => [...prev, session]);
      setActiveSection("workspace");
      updateWorkspaceTabs((prev) =>
        openTabInWorkspace(prev, session.id, opts.projectId, projectWorkspacesEnabledRef.current),
      );
      return session;
    },
    [updateWebSessions, updateWorkspaceTabs],
  );

  const updateWebSession = useCallback(
    (id: string, patch: Partial<Pick<WebSession, "url" | "title" | "titleIsCustom">>) => {
      updateWebSessions((prev) =>
        prev.map((s) => (s.id === id ? { ...s, ...patch } : s)),
      );
    },
    [updateWebSessions],
  );

  const renameWebSession = useCallback(
    (id: string, nextTitle: string) => {
      const trimmed = nextTitle.trim();
      if (!trimmed) return;
      updateWebSessions((prev) =>
        prev.map((s) => (s.id === id ? { ...s, title: trimmed, titleIsCustom: true } : s)),
      );
    },
    [updateWebSessions],
  );

  const deleteWebSession = useCallback(
    (id: string) => {
      updateWebSessions((prev) => prev.filter((s) => s.id !== id));
      updateWorkspaceTabs((prev) => removeTabEverywhere(prev, id));
    },
    [updateWebSessions, updateWorkspaceTabs],
  );

  const registerTermListener = useCallback((agentId: string, fn: TermListener) => {
    let set = termListenersRef.current.get(agentId);
    if (!set) {
      set = new Set();
      termListenersRef.current.set(agentId, set);
    }
    set.add(fn);
    return () => {
      set?.delete(fn);
      if (set && set.size === 0) {
        termListenersRef.current.delete(agentId);
      }
    };
  }, []);

  const loadPresets = useCallback(async (projectId: string): Promise<AgentPreset[]> => {
    try {
      const presets = await window.muxlane.rpc<AgentPreset[]>(Methods.PRESET_LIST, {
        project: projectId,
      });
      setPresetsByProject((prev) => ({ ...prev, [projectId]: presets }));
      return presets;
    } catch (err) {
      pushToast(`加载预设失败: ${(err as Error).message}`, "error");
      return [];
    }
  }, [pushToast]);

  const loadWorktrees = useCallback(async (projectId: string): Promise<WorktreeListResult> => {
    try {
      const result = await window.muxlane.rpc<WorktreeListResult>(Methods.WORKTREE_LIST, {
        project: projectId,
      });
      setWorktreesByProject((prev) => ({ ...prev, [projectId]: result }));
      return result;
    } catch {
      const fallback: WorktreeListResult = { is_git_repo: false, worktrees: [] };
      setWorktreesByProject((prev) => ({ ...prev, [projectId]: fallback }));
      return fallback;
    }
  }, []);

  const addProject = useCallback(
    async (projectPath: string, createIfMissing = false): Promise<Project | null> => {
      try {
        const proj = await window.muxlane.rpc<Project>(Methods.PROJECT_ADD, {
          path: projectPath,
          create_if_missing: createIfMissing,
        });
        await refreshState();
        pushToast(`已添加项目 ${proj.name}`, "success");
        return proj;
      } catch (err) {
        pushToast(`添加项目失败: ${(err as Error).message}`, "error");
        return null;
      }
    },
    [pushToast, refreshState],
  );

  const deleteProject = useCallback(
    async (projectId: string) => {
      try {
        await window.muxlane.rpc(Methods.PROJECT_DELETE, { project: projectId });
        await refreshState();
        pushToast("已移除项目", "info");
      } catch (err) {
        pushToast(`删除项目失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast, refreshState],
  );

  const spawnSession = useCallback(
    async (opts: {
      projectId: string;
      preset: AgentPreset;
      surface: SessionViewMode;
      initialPrompt?: string;
      worktree?: string;
    }) => {
      try {
        const driverKind = presetChatDriver(opts.preset.agent_type);
        const worktree = opts.worktree?.trim() || undefined;
        let inst: AgentInstance;
        if (opts.surface === "chat" && driverKind) {
          inst = await window.muxlane.rpc<AgentInstance>(Methods.CHAT_SPAWN, {
            project: opts.projectId,
            agent_type: opts.preset.agent_type,
            program: opts.preset.program,
            preset_name: opts.preset.label,
            driver: driverKind,
            initial_prompt: opts.initialPrompt?.trim() || undefined,
            worktree,
          });
        } else {
          inst = await window.muxlane.rpc<AgentInstance>(Methods.AGENT_SPAWN, {
            project: opts.projectId,
            agent_type: opts.preset.agent_type,
            program: opts.preset.agent_type === "shell" ? undefined : opts.preset.program,
            args: opts.preset.args,
            preset_name: opts.preset.label,
            worktree,
          });
        }
        await refreshState();
        openAgent(inst.id);
        return inst;
      } catch (err) {
        pushToast(`启动会话失败: ${(err as Error).message}`, "error");
        throw err;
      }
    },
    [openAgent, pushToast, refreshState],
  );

  const renameAgent = useCallback(
    async (agentId: string, title: string) => {
      try {
        await window.muxlane.rpc(Methods.AGENT_RENAME, { agent: agentId, title });
        await refreshState();
      } catch (err) {
        pushToast(`重命名失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast, refreshState],
  );

  const deleteAgent = useCallback(
    async (agentId: string) => {
      try {
        await unsubscribeChat(agentId);
        await window.muxlane.rpc(Methods.AGENT_DELETE, { agent: agentId });
        closeTab(agentId);
        await refreshState();
      } catch (err) {
        pushToast(`删除会话失败: ${(err as Error).message}`, "error");
      }
    },
    [closeTab, pushToast, refreshState, unsubscribeChat],
  );

  const sendChatPrompt = useCallback(
    async (
      agentId: string,
      text: string,
      attachments: ChatAttachment[] = [],
      streamingBehavior?: StreamingBehavior,
    ) => {
      try {
        await window.muxlane.rpc(Methods.CHAT_SEND, {
          agent: agentId,
          text,
          attachments,
          streaming_behavior: streamingBehavior,
        });
      } catch (err) {
        pushToast(`发送失败: ${(err as Error).message}`, "error");
        throw err;
      }
    },
    [pushToast],
  );

  const abortChat = useCallback(
    async (agentId: string) => {
      try {
        await window.muxlane.rpc(Methods.CHAT_ABORT, { agent: agentId });
      } catch (err) {
        pushToast(`停止失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast],
  );

  const deleteQueuedMessage = useCallback(
    async (agentId: string, messageId?: string) => {
      try {
        await window.muxlane.rpc(Methods.CHAT_QUEUE_DELETE, {
          agent: agentId,
          message_id: messageId ?? null,
        });
      } catch (err) {
        pushToast(`删除排队消息失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast],
  );

  const approveChat = useCallback(
    async (agentId: string, approvalId: string, reply: ApprovalReply) => {
      try {
        await window.muxlane.rpc(Methods.CHAT_APPROVE, {
          agent: agentId,
          approval_id: approvalId,
          reply,
        });
        setGlobalApprovals((prev) => prev.filter((a) => a.id !== approvalId));
      } catch (err) {
        pushToast(`审批提交失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast],
  );

  const configureChat = useCallback(
    async (
      agentId: string,
      opts: { provider?: string; model_id?: string; thinking_level?: string },
    ) => {
      try {
        await window.muxlane.rpc(Methods.CHAT_CONFIGURE, {
          agent: agentId,
          provider: opts.provider,
          model_id: opts.model_id,
          thinking_level: opts.thinking_level,
        });
      } catch (err) {
        pushToast(`配置切换失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast],
  );

  const saveBot = useCallback(
    async (bot: BotDefinition) => {
      try {
        await window.muxlane.rpc(Methods.BOT_SAVE, { bot });
        await refreshState();
        pushToast(`已保存 Bot: ${bot.name}`, "success");
      } catch (err) {
        pushToast(`保存 Bot 失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast, refreshState],
  );

  const deleteBot = useCallback(
    async (botId: string) => {
      try {
        await window.muxlane.rpc(Methods.BOT_DELETE, { bot_id: botId });
        await refreshState();
        pushToast("已删除 Bot", "info");
      } catch (err) {
        pushToast(`删除 Bot 失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast, refreshState],
  );

  const triggerBot = useCallback(
    async (botId: string, payload?: string) => {
      try {
        await window.muxlane.rpc(Methods.BOT_TRIGGER, {
          bot_id: botId,
          source: "manual",
          payload: payload?.trim() || undefined,
        });
        await refreshState();
        pushToast("已触发 Bot 运行", "success");
      } catch (err) {
        pushToast(`触发 Bot 失败: ${(err as Error).message}`, "error");
      }
    },
    [pushToast, refreshState],
  );

  const resetHostWorkspaceState = useCallback(() => {
    chatSubsRef.current.clear();
    pendingChatSubsRef.current.clear();
    setSnapshot(null);
    setChatSummaries({});
    setTimelines({});
    setGlobalApprovals([]);
    setBots([]);
    setBotRuns([]);
    setPresetsByProject({});
    setWorktreesByProject({});
    setOutdatedDaemon(false);
  }, []);

  const addHost = useCallback(
    async (input: AddHostInput) => {
      resetHostWorkspaceState();
      const next = await window.muxlane.addHost(input);
      setHostsState(next);
      pushToast(`已添加并连接到远程主机 ${input.name?.trim() || input.target}`, "success");
      return next;
    },
    [pushToast, resetHostWorkspaceState],
  );

  const removeHost = useCallback(
    async (hostId: string) => {
      const wasActive = hostsState.activeHostId === hostId;
      if (wasActive) resetHostWorkspaceState();
      const next = await window.muxlane.removeHost(hostId);
      setHostsState(next);
      pushToast("已移除远程主机", "info");
      return next;
    },
    [hostsState.activeHostId, pushToast, resetHostWorkspaceState],
  );

  const selectHost = useCallback(
    async (hostId: string) => {
      if (hostsState.activeHostId === hostId && status.connected) return hostsState;
      resetHostWorkspaceState();
      const next = await window.muxlane.selectHost(hostId);
      setHostsState(next);
      return next;
    },
    [hostsState, resetHostWorkspaceState, status.connected],
  );

  // Auto-subscribe only for pure chat sessions (native pi_rpc / acp without tmux PTY).
  const activeAgentObj = snapshot?.agents.find((a) => a.id === activeAgentId);
  const activeIsChat = isChatOnlySession(activeAgentObj);
  useEffect(() => {
    if (!status.connected || !activeAgentId || !activeIsChat) return;
    void ensureChatSubscribed(activeAgentId);
  }, [activeAgentId, activeIsChat, ensureChatSubscribed, status.connected]);

  return {
    status,
    hostsState,
    outdatedDaemon,
    snapshot,
    chatSummaries,
    timelines,
    webSessions,
    mountedWebSessionIds,
    activeProjectId,
    openTabs,
    activeTabId,
    activeAgentId,
    activeWebSessionId,
    activeSection,
    setActiveSection,
    globalApprovals,
    bots,
    botRuns,
    presetsByProject,
    worktreesByProject,
    toasts,
    dismissToast,
    pushToast,
    refreshState,
    selectProject,
    openTab,
    openAgent,
    closeTab,
    createWebSession,
    updateWebSession,
    renameWebSession,
    deleteWebSession,
    registerTermListener,
    loadPresets,
    loadWorktrees,
    addProject,
    deleteProject,
    spawnSession,
    renameAgent,
    deleteAgent,
    sendChatPrompt,
    abortChat,
    deleteQueuedMessage,
    approveChat,
    configureChat,
    saveBot,
    deleteBot,
    triggerBot,
    addHost,
    removeHost,
    selectHost,
  };
}

export type MuxlaneStore = ReturnType<typeof useMuxlaneStore>;
