import {
  ApiError,
  clearAuthMemory,
  confirmAction,
  createConversation,
  deleteConversation,
  fetchMe,
  getAction,
  getConversation,
  listConversations,
  login,
  logout,
  rejectAction,
  revokeMainSiteRefresh,
  streamConversationMessage,
} from "./api.js";
import {
  clearChildren,
  createSvgIcon,
  el,
  formatCountdown,
  formatSessionRange,
  getRemainingSeconds,
  isIntegratedMode,
} from "./dom.js";
import {
  renderConfirmationCard,
  renderConversationList,
  renderMessageTurn,
  renderTurnMinimap,
  renderWelcomeCanvas,
  updateLiveTurnDom,
} from "./render.js";
import {
  addActionId,
  clearAllActionRefs,
  clearConversationActionRefs,
  getActionRefs,
  removeActionId,
} from "./storage.js";
import { StreamHttpError } from "./sse.js";

const dom = {
  skipLink: document.getElementById("skip-link"),
  main: document.getElementById("main-content"),
  sidebarToggleBtn: document.getElementById("sidebar-toggle-btn"),
  sidebarCloseBtn: document.getElementById("sidebar-close-btn"),
  sidebarPanel: document.getElementById("sidebar-panel"),
  sidebarScrim: document.getElementById("sidebar-scrim"),
  accountMenu: document.getElementById("account-menu"),
  accountAvatar: document.getElementById("account-avatar"),
  accountName: document.getElementById("account-name"),
  traceToggleBtn: document.getElementById("trace-toggle-btn"),
  logoutBtn: document.getElementById("logout-btn"),
  logoutAlert: document.getElementById("logout-alert"),
  logoutAlertText: document.getElementById("logout-alert-text"),
  logoutRetryBtn: document.getElementById("logout-retry-btn"),
  viewLoading: document.getElementById("view-loading"),
  bootSpinner: document.getElementById("boot-spinner"),
  bootText: document.getElementById("boot-text"),
  bootActions: document.getElementById("boot-actions"),
  bootRetryLink: document.getElementById("boot-retry-link"),
  bootHomeLink: document.getElementById("boot-home-link"),
  viewLogin: document.getElementById("view-login"),
  viewWorkspace: document.getElementById("view-workspace"),
  loginForm: document.getElementById("login-form"),
  loginEmail: document.getElementById("login-email"),
  loginPassword: document.getElementById("login-password"),
  togglePasswordBtn: document.getElementById("toggle-password-btn"),
  loginSubmitBtn: document.getElementById("login-submit-btn"),
  loginNotice: document.getElementById("login-notice"),
  loginError: document.getElementById("login-error"),
  newChatBtn: document.getElementById("new-chat-btn"),
  conversationList: document.getElementById("conversation-list"),
  conversationListEmpty: document.getElementById("conversation-list-empty"),
  toastRegion: document.getElementById("toast-region"),
  turnMinimap: document.getElementById("turn-minimap"),
  chatScroll: document.getElementById("chat-scroll"),
  welcomeView: document.getElementById("welcome-view"),
  messageList: document.getElementById("message-list"),
  hydratedActions: document.getElementById("hydrated-actions"),
  selectedSessionBar: document.getElementById("selected-session-bar"),
  selectedSessionText: document.getElementById("selected-session-text"),
  clearSessionBtn: document.getElementById("clear-session-btn"),
  composerError: document.getElementById("composer-error"),
  composerErrorText: document.getElementById("composer-error-text"),
  composerErrorClose: document.getElementById("composer-error-close"),
  composerForm: document.getElementById("composer-form"),
  composerInput: document.getElementById("composer-input"),
  clearDraftBtn: document.getElementById("clear-draft-btn"),
  sendBtn: document.getElementById("send-btn"),
  stopBtn: document.getElementById("stop-btn"),
  convContextMenu: document.getElementById("conv-context-menu"),
  convMenuDeleteBtn: document.getElementById("conv-menu-delete-btn"),
  convMenuDeleteLabel: document.getElementById("conv-menu-delete-label"),
  convMenuHint: document.getElementById("conv-menu-hint"),
  deleteConvModal: document.getElementById("delete-conv-modal"),
  deleteModalDesc: document.getElementById("delete-modal-desc"),
  deleteModalPendingNote: document.getElementById("delete-modal-pending-note"),
  deleteModalError: document.getElementById("delete-modal-error"),
  deleteModalCancelBtn: document.getElementById("delete-modal-cancel-btn"),
  deleteModalConfirmBtn: document.getElementById("delete-modal-confirm-btn"),
};

const state = {
  user: null,
  conversations: [],
  currentConversationId: null,
  convCache: new Map(), // conversationId -> { messages, loaded, turnsMeta: Map<msgId, meta>, hydratedIds: string[] }
  titles: new Map(), // conversationId -> derived short title
  streams: new Map(), // conversationId -> StreamRunState (independent per conversation!)
  actions: new Map(), // actionId -> normalized ActionCardState
  actionPollTimers: new Map(), // actionId -> { timerId, remaining, convId }
  expiredProbed: new Set(), // actionIds already probed once upon reaching 00:00
  drafts: new Map(), // key (conversationId | "__draft__") -> string
  selectedSessions: new Map(), // key -> { sessionId, title, startsAt, endsAt, autoPrompt }
  openCitations: new Set(), // turnKey of expanded <details> citation panels
  traceEnabled: false, // 仅 ADMIN 可开启：是否在回复下方显示可折叠执行追踪
  openTraces: new Set(), // requestId/turnKey of expanded <details> trace panels
  unreadCompletedIds: new Set(), // background/hidden completions not yet viewed
  completedTurnKeys: new Set(), // assistant messageIds completed in this session
  revealedActionIds: new Set(), // actionIds whose post-stream reveal animation already ran
  toastTimers: new Set(),
  activeMinimapAnchor: null,
  minimapRafId: null,
  logoutPending: false,
  drawerOpen: false,
  countdownTimerId: null,
  openMenuConvId: null,
  deleteDialogConvId: null,
  deletingConvId: null,
};

const INTEGRATED_MODE = isIntegratedMode();
const WORKSPACE_TITLE = "LocalHub AI 助手 · 发现同城活动与智能预约";
const HOT_ACTION_POLL_INTERVAL_MS = 1500;
const HOT_ACTION_POLL_MAX_ATTEMPTS = 6;

function applyIntegratedLinks() {
  if (!INTEGRATED_MODE) return;
  for (const anchor of document.querySelectorAll("a[data-main-path]")) {
    const mainPath = anchor.getAttribute("data-main-path");
    if (mainPath && mainPath.startsWith("/")) {
      anchor.setAttribute("href", mainPath);
    }
  }
}

function showBootState(
  message,
  {
    isError = false,
    retryHref = "/assistant-entry",
    retryLabel = "重试进入",
    secondaryHref = "/",
    secondaryLabel = "返回首页",
  } = {}
) {
  dom.bootText.textContent = message;
  dom.bootSpinner.hidden = isError;
  dom.bootActions.hidden = !isError;
  dom.viewLoading.setAttribute("aria-busy", String(!isError));
  if (isError) {
    dom.bootRetryLink.href = retryHref;
    dom.bootRetryLink.textContent = retryLabel;
    dom.bootHomeLink.href = secondaryHref;
    dom.bootHomeLink.textContent = secondaryLabel;
  }
  setActiveView("loading");
}

function redirectToMainAssistantEntry() {
  const params = new URLSearchParams(window.location.search);
  if (params.get("from") === "entry") {
    showBootState("未能同步登录状态，请重试或返回重新登录。", {
      isError: true,
      retryHref: "/assistant-entry",
      retryLabel: "重试进入",
      secondaryHref: "/login?redirect=%2Fassistant-entry",
      secondaryLabel: "重新登录",
    });
    return;
  }
  showBootState("正在同步 LocalHub 登录状态…");
  window.location.replace("/assistant-entry");
}

function draftKey(convId = state.currentConversationId) {
  return convId || "__draft__";
}

function isAdminUser() {
  return Boolean(state.user && state.user.systemRole === "ADMIN");
}

function syncTraceToggleUi() {
  if (!dom.traceToggleBtn) return;
  const admin = isAdminUser();
  if (!admin) {
    state.traceEnabled = false;
  }
  dom.traceToggleBtn.hidden = !admin;
  dom.traceToggleBtn.setAttribute("aria-pressed", admin && state.traceEnabled ? "true" : "false");
  dom.traceToggleBtn.classList.toggle("is-active", admin && state.traceEnabled);
}

function getOrCreateConvEntry(convId) {
  let entry = state.convCache.get(convId);
  if (!entry) {
    entry = {
      messages: [],
      loaded: false,
      turnsMeta: new Map(),
      hydratedIds: [],
      serverActionRefs: [],
      tracesByMsgId: new Map(),
      errorTracesByUserMsgId: new Map(),
    };
    state.convCache.set(convId, entry);
  }
  return entry;
}

function getCombinedActionRefs(convId) {
  const byId = new Map();
  const entry = state.convCache.get(convId);
  const serverRefs = entry && Array.isArray(entry.serverActionRefs) ? entry.serverActionRefs : [];
  for (const ref of serverRefs) {
    if (!ref || typeof ref.actionId !== "string" || !ref.actionId.trim()) continue;
    const actionId = ref.actionId.trim().toLowerCase();
    const messageId = typeof ref.messageId === "string" && ref.messageId.trim() ? ref.messageId.trim() : null;
    byId.set(actionId, { actionId, messageId });
  }
  for (const ref of getActionRefs(convId)) {
    if (!ref || !ref.actionId) continue;
    const existing = byId.get(ref.actionId);
    if (!existing) {
      byId.set(ref.actionId, { actionId: ref.actionId, messageId: ref.messageId || null });
    } else if (!existing.messageId && ref.messageId) {
      existing.messageId = ref.messageId;
    }
  }
  return [...byId.values()];
}

function mergeByKey(existing, incoming, keyName) {
  const merged = new Map();
  for (const item of existing || []) {
    if (item && item[keyName] !== undefined && item[keyName] !== null) {
      merged.set(String(item[keyName]), item);
    }
  }
  for (const item of incoming || []) {
    if (item && item[keyName] !== undefined && item[keyName] !== null) {
      merged.set(String(item[keyName]), item);
    }
  }
  return [...merged.values()];
}

function derivePreviewTitle(content) {
  const compact = String(content || "").trim().replace(/\s+/g, " ");
  if (!compact) return null;
  return compact.length > 16 ? `${compact.slice(0, 15)}…` : compact;
}

function deriveTitleFromMessages(messages) {
  const firstUser = (messages || []).find((m) => m.role === "user" && m.content && m.content.trim());
  if (!firstUser) return null;
  return derivePreviewTitle(firstUser.content);
}

function setConversationTitle(convId, title) {
  const normalized = typeof title === "string" ? title.trim() : "";
  if (!convId || !normalized) return;
  state.titles.set(convId, normalized);
  const conv = state.conversations.find((c) => c.conversationId === convId);
  if (conv) {
    conv.title = normalized;
  }
}

function normalizeConfirmationCard(raw) {
  const existing = state.actions.get(raw.actionId) || {};
  return {
    ...existing,
    actionId: raw.actionId,
    actionType: raw.actionType,
    sessionId: raw.sessionId,
    status: existing.status && existing.status !== "PENDING" ? existing.status : "PENDING",
    expiresAt: raw.expiresAt,
    createdAt: raw.createdAt || existing.createdAt || new Date().toISOString(),
    activityTitle: raw.activityTitle || existing.activityTitle || "",
    venueName: existing.venueName || null,
    startsAt: raw.startsAt || existing.startsAt || "",
    endsAt: raw.endsAt || existing.endsAt || "",
    summary: raw.summary || existing.summary || "",
    result: existing.result || null,
    error: existing.error || null,
    busy: existing.busy || null,
    refreshing: Boolean(existing.refreshing),
    networkError: existing.networkError || null,
  };
}

function normalizeActionSnapshot(snap) {
  const existing = state.actions.get(snap.actionId) || {};
  const card = snap.card || {};
  return {
    ...existing,
    actionId: snap.actionId,
    actionType: snap.actionType,
    sessionId: snap.sessionId,
    status: snap.status,
    expiresAt: snap.expiresAt,
    createdAt: snap.createdAt || existing.createdAt || null,
    confirmedAt: snap.confirmedAt || null,
    activityId: card.activityId || existing.activityId || null,
    activityTitle: card.activityTitle || existing.activityTitle || "",
    venueName: card.venueName || existing.venueName || null,
    startsAt: card.startsAt || existing.startsAt || "",
    endsAt: card.endsAt || existing.endsAt || "",
    summary: card.summary || existing.summary || "",
    result: snap.result || null,
    error: snap.error || null,
    busy: null,
    refreshing: false,
    networkError: null,
  };
}

function setActiveView(viewName) {
  dom.viewLoading.hidden = viewName !== "loading";
  dom.viewLogin.hidden = viewName !== "login";
  dom.viewWorkspace.hidden = viewName !== "workspace";
  document.body.classList.toggle("is-workspace", viewName === "workspace");
  dom.sidebarToggleBtn.hidden = viewName !== "workspace";
  dom.accountMenu.hidden = viewName !== "workspace";
  if (viewName === "login") {
    document.title = "请先登录 · LocalHub AI 助手";
    if (window.location.hash !== "#login") {
      window.history.replaceState(null, "", "#login");
    }
  } else if (viewName === "workspace") {
    updateWorkspaceTitle();
    if (window.location.hash === "#login") {
      window.history.replaceState(null, "", `${window.location.pathname}${window.location.search}`);
    }
  }
  if (viewName !== "workspace") {
    closeDrawer();
  }
}

function updateWorkspaceTitle() {
  if (!state.user) return;
  if (document.hidden && state.unreadCompletedIds.size > 0) {
    document.title = `(已完成) ${WORKSPACE_TITLE}`;
  } else {
    document.title = WORKSPACE_TITLE;
  }
}

function clearToasts() {
  for (const timerId of state.toastTimers) {
    window.clearTimeout(timerId);
  }
  state.toastTimers.clear();
  if (dom.toastRegion) {
    clearChildren(dom.toastRegion);
  }
}

function showCompletionToast({ title, detail = "", actionLabel = "", onAction = null, durationMs = 4200 }) {
  if (!dom.toastRegion || !title) return;

  while (dom.toastRegion.children.length >= 3) {
    dom.toastRegion.removeChild(dom.toastRegion.firstElementChild);
  }

  let dismissed = false;
  let timerId = null;

  const toastEl = el("div", { className: "lh-toast" });

  function dismiss() {
    if (dismissed) return;
    dismissed = true;
    if (timerId !== null) {
      window.clearTimeout(timerId);
      state.toastTimers.delete(timerId);
      timerId = null;
    }
    if (toastEl.parentNode) {
      toastEl.parentNode.removeChild(toastEl);
    }
  }

  const bodyChildren = [el("div", { className: "lh-toast__title", text: title })];
  if (detail) {
    bodyChildren.push(el("div", { className: "lh-toast__detail", text: detail }));
  }

  const actionsChildren = [];
  if (actionLabel && typeof onAction === "function") {
    actionsChildren.push(
      el("button", {
        type: "button",
        className: "lh-toast__action",
        text: actionLabel,
        on: {
          click: () => {
            dismiss();
            onAction();
          },
        },
      })
    );
  }
  actionsChildren.push(
    el("button", {
      type: "button",
      className: "lh-toast__close",
      text: "关闭",
      attrs: { "aria-label": "关闭完成提醒" },
      on: { click: dismiss },
    })
  );

  toastEl.appendChild(
    el("span", { className: "lh-toast__icon", attrs: { "aria-hidden": "true" } }, [
      createSvgIcon("check", 14),
    ])
  );
  toastEl.appendChild(el("div", { className: "lh-toast__body" }, bodyChildren));
  toastEl.appendChild(el("div", { className: "lh-toast__actions" }, actionsChildren));

  dom.toastRegion.appendChild(toastEl);

  if (durationMs > 0) {
    timerId = window.setTimeout(dismiss, durationMs);
    state.toastTimers.add(timerId);
  }
}

function setDrawerOpen(open) {
  state.drawerOpen = Boolean(open);
  dom.sidebarPanel.classList.toggle("is-open", state.drawerOpen);
  dom.sidebarScrim.hidden = !state.drawerOpen;
  dom.sidebarToggleBtn.setAttribute("aria-expanded", String(state.drawerOpen));
}

function closeDrawer() {
  if (state.drawerOpen) setDrawerOpen(false);
}

function showLoginNotice(message) {
  if (!message) {
    dom.loginNotice.hidden = true;
    dom.loginNotice.textContent = "";
    return;
  }
  dom.loginNotice.textContent = message;
  dom.loginNotice.hidden = false;
}

function showLoginError(message) {
  if (!message) {
    dom.loginError.hidden = true;
    dom.loginError.textContent = "";
    return;
  }
  showLoginNotice("");
  dom.loginError.textContent = message;
  dom.loginError.hidden = false;
}

function showLogoutAlert(message) {
  if (!message) {
    dom.logoutAlert.hidden = true;
    return;
  }
  dom.logoutAlertText.textContent = message;
  dom.logoutAlert.hidden = false;
}

function showComposerError(message) {
  if (!message) {
    dom.composerError.hidden = true;
    dom.composerErrorText.textContent = "";
    return;
  }
  dom.composerErrorText.textContent = message;
  dom.composerError.hidden = false;
}

function autoResizeComposer() {
  dom.composerInput.style.height = "auto";
  const rawHeight = dom.composerInput.scrollHeight;
  const nextHeight = Math.min(rawHeight, 180);
  dom.composerInput.style.height = `${Math.max(28, nextHeight)}px`;
  dom.composerInput.classList.toggle("is-scrollable", rawHeight > 180);
  dom.clearDraftBtn.hidden = dom.composerInput.value.length === 0;
  updateComposerControls();
}

function updateSelectedSessionBar() {
  const selected = state.selectedSessions.get(draftKey());
  if (!selected) {
    dom.selectedSessionBar.hidden = true;
    dom.selectedSessionText.textContent = "";
    return;
  }
  const timeText = formatSessionRange(selected.startsAt, selected.endsAt);
  dom.selectedSessionText.textContent = `${selected.title} · ${timeText}`;
  dom.selectedSessionBar.hidden = false;
}

function updateComposerControls() {
  const activeRun = state.currentConversationId
    ? state.streams.get(state.currentConversationId)
    : null;
  const isCurrentStreaming = Boolean(activeRun && activeRun.streaming);
  const hasContent = dom.composerInput.value.trim().length > 0;
  dom.stopBtn.hidden = !isCurrentStreaming;
  dom.sendBtn.hidden = isCurrentStreaming;
  dom.sendBtn.disabled = isCurrentStreaming || !hasContent;
}

function isNearBottom() {
  const elScroll = dom.chatScroll;
  return elScroll.scrollHeight - elScroll.scrollTop - elScroll.clientHeight < 120;
}

function scrollToBottom(force = false) {
  if (!force && !isNearBottom()) return;
  dom.chatScroll.scrollTop = dom.chatScroll.scrollHeight;
}

function computeSidebarIndicators() {
  const streamingIds = new Set();
  const pendingActionIds = new Set();

  for (const [convId, run] of state.streams.entries()) {
    if (run.streaming) streamingIds.add(convId);
    if (run.confirmationCard) {
      const live = state.actions.get(run.confirmationCard.actionId) || run.confirmationCard;
      if (live.status === "PENDING") pendingActionIds.add(convId);
    }
  }

  for (const conv of state.conversations) {
    const convId = conv.conversationId;
    if (pendingActionIds.has(convId)) continue;
    const entry = state.convCache.get(convId);
    if (entry) {
      for (const meta of entry.turnsMeta.values()) {
        if (meta.confirmationCard) {
          const live = state.actions.get(meta.confirmationCard.actionId) || meta.confirmationCard;
          if (live.status === "PENDING") pendingActionIds.add(convId);
        }
      }
      for (const actId of entry.hydratedIds) {
        const live = state.actions.get(actId);
        if (live && live.status === "PENDING") pendingActionIds.add(convId);
      }
    }
    const storedRefs = getCombinedActionRefs(convId);
    for (const ref of storedRefs) {
      const live = state.actions.get(ref.actionId);
      if (live && live.status === "PENDING") pendingActionIds.add(convId);
    }
  }

  return { streamingIds, pendingActionIds };
}

function renderSidebar() {
  const { streamingIds, pendingActionIds } = computeSidebarIndicators();
  renderConversationList(
    dom.conversationList,
    dom.conversationListEmpty,
    state.conversations,
    {
      currentConversationId: state.currentConversationId,
      streamingIds,
      pendingActionIds,
      unreadCompletedIds: state.unreadCompletedIds,
      openMenuConvId: state.openMenuConvId,
      titles: state.titles,
    },
    (convId) => {
      void selectConversation(convId);
    },
    (convId, anchorBtn) => {
      openConvContextMenu(convId, anchorBtn);
    }
  );
  syncContextMenuState();
}

function parseIsoMs(iso) {
  if (!iso || typeof iso !== "string") return NaN;
  const ts = Date.parse(iso);
  return Number.isNaN(ts) ? NaN : ts;
}

function resolveAnchorMessageIdForAction(actionState, storedMessageId, assistantMessages) {
  if (!assistantMessages || assistantMessages.length === 0) return null;

  if (storedMessageId) {
    const exact = assistantMessages.find((m) => m.messageId === storedMessageId);
    if (exact) return exact.messageId;
  }

  const actionTs = parseIsoMs(actionState && actionState.createdAt);
  if (Number.isFinite(actionTs)) {
    let bestPost = null;
    let bestPostDelta = Infinity;
    let bestAny = null;
    let bestAnyDelta = Infinity;

    for (const msg of assistantMessages) {
      const msgTs = parseIsoMs(msg.createdAt);
      if (!Number.isFinite(msgTs)) continue;
      const delta = msgTs - actionTs;
      const absDelta = Math.abs(delta);
      if (delta >= -15000 && delta <= 180000 && delta < bestPostDelta) {
        bestPostDelta = delta;
        bestPost = msg;
      }
      if (absDelta < bestAnyDelta) {
        bestAnyDelta = absDelta;
        bestAny = msg;
      }
    }

    if (bestPost) return bestPost.messageId;
    if (bestAny) return bestAny.messageId;
  }

  return null;
}

function compactMinimapLabel(text, fallback) {
  const compact = String(text || "").trim().replace(/\s+/g, " ");
  if (!compact) return fallback;
  return compact.length > 22 ? `${compact.slice(0, 22)}…` : compact;
}

function buildDisplayTurns(convId) {
  const turns = [];
  if (!convId) return turns;

  const entry = state.convCache.get(convId);
  const run = state.streams.get(convId);
  const liveActionId =
    run && run.confirmationCard && run.confirmationCard.actionId
      ? run.confirmationCard.actionId
      : null;

  if (entry) {
    const assistantMessages = entry.messages.filter((m) => m.role === "assistant");
    const cardsByMsgId = new Map();
    const placedActionIds = new Set();

    const attachCard = (msgId, card) => {
      if (!msgId || !card || !card.actionId || placedActionIds.has(card.actionId)) return;
      placedActionIds.add(card.actionId);
      let list = cardsByMsgId.get(msgId);
      if (!list) {
        list = [];
        cardsByMsgId.set(msgId, list);
      }
      list.push(card);
    };

    for (const msg of entry.messages) {
      if (msg.role !== "assistant") continue;
      const meta = entry.turnsMeta.get(msg.messageId) || {};
      if (meta.confirmationCard && meta.confirmationCard.actionId) {
        const live = state.actions.get(meta.confirmationCard.actionId) || meta.confirmationCard;
        attachCard(msg.messageId, live);
      }
    }

    const storedRefs = getCombinedActionRefs(convId);
    const storedMsgByAction = new Map(storedRefs.map((r) => [r.actionId, r.messageId]));
    const candidateIds = [];
    for (const id of entry.hydratedIds) {
      if (!candidateIds.includes(id)) candidateIds.push(id);
    }
    for (const ref of storedRefs) {
      if (!candidateIds.includes(ref.actionId)) candidateIds.push(ref.actionId);
    }

    for (const actId of candidateIds) {
      if (placedActionIds.has(actId) || actId === liveActionId) continue;
      const cardState = state.actions.get(actId);
      if (!cardState) continue;
      const anchorMsgId = resolveAnchorMessageIdForAction(
        cardState,
        storedMsgByAction.get(actId) || null,
        assistantMessages
      );
      if (anchorMsgId) {
        attachCard(anchorMsgId, cardState);
      }
    }

    const showTrace = isAdminUser() && state.traceEnabled;
    for (let idx = 0; idx < entry.messages.length; idx += 1) {
      const msg = entry.messages[idx];
      const meta = entry.turnsMeta.get(msg.messageId) || {};
      const cards = cardsByMsgId.get(msg.messageId) || [];
      const revealActionIds = new Set(
        cards.filter((c) => !state.revealedActionIds.has(c.actionId)).map((c) => c.actionId)
      );
      const turnTrace =
        showTrace && msg.role === "assistant"
          ? meta.trace || entry.tracesByMsgId.get(msg.messageId) || null
          : null;
      turns.push({
        turnKey: msg.messageId,
        role: msg.role,
        content: msg.content,
        activityCards: meta.activityCards || [],
        citations: meta.citations || [],
        confirmationCard: cards.length > 0 ? cards[cards.length - 1] : null,
        confirmationCards: cards,
        streaming: false,
        stoppedByUser: Boolean(meta.stoppedByUser),
        errorMessage: meta.errorMessage || null,
        trace: turnTrace,
        completedBadge: msg.role === "assistant" && state.completedTurnKeys.has(msg.messageId),
        revealCard: revealActionIds.size > 0,
        revealActionIds,
      });
      if (showTrace && msg.role === "user") {
        const nextMsg = entry.messages[idx + 1];
        const errTrace = entry.errorTracesByUserMsgId.get(msg.messageId);
        if (errTrace && (!nextMsg || nextMsg.role === "user")) {
          turns.push({
            turnKey: `err-trace-${errTrace.requestId}`,
            role: "assistant",
            content: "",
            activityCards: [],
            citations: [],
            confirmationCard: null,
            confirmationCards: [],
            streaming: false,
            stoppedByUser: false,
            errorMessage: "该轮请求未完成（管理员追踪记录）",
            trace: errTrace,
            completedBadge: false,
            revealCard: false,
            revealActionIds: new Set(),
          });
        }
      }
    }
  }

  if (run) {
    turns.push({ role: "user", content: run.userContent });
    turns.push({
      turnKey: run.assistantMessageId || `live-${convId}`,
      isLiveStream: Boolean(run.streaming),
      role: "assistant",
      content: run.text,
      streaming: run.streaming,
      statusStage: run.statusStage,
      statusText: run.statusText,
      activityCards: run.activityCards,
      citations: run.citations,
      confirmationCard: run.confirmationCard,
      confirmationCards: run.confirmationCard ? [run.confirmationCard] : [],
      stoppedByUser: run.stoppedByUser,
      errorMessage: run.errorMessage,
    });
  }

  return turns;
}

function assignTurnAnchorsAndBuildMinimap(turns) {
  const items = [];
  let currentItem = null;

  for (const turn of turns) {
    if (turn.role === "user") {
      const anchorId = `turn-group-${items.length + 1}`;
      turn.turnAnchor = anchorId;
      currentItem = {
        anchorId,
        label: compactMinimapLabel(turn.content, `第 ${items.length + 1} 轮对话`),
        hasCard: false,
        isPending: false,
        isStreaming: false,
      };
      items.push(currentItem);
    } else if (turn.role === "assistant") {
      if (!currentItem) {
        const anchorId = `turn-group-${items.length + 1}`;
        turn.turnAnchor = anchorId;
        currentItem = {
          anchorId,
          label: `第 ${items.length + 1} 轮回复`,
          hasCard: false,
          isPending: false,
          isStreaming: false,
        };
        items.push(currentItem);
      }
      const cards = Array.isArray(turn.confirmationCards)
        ? turn.confirmationCards
        : turn.confirmationCard
          ? [turn.confirmationCard]
          : [];
      for (const rawCard of cards) {
        if (!rawCard || !rawCard.actionId) continue;
        const live = state.actions.get(rawCard.actionId) || rawCard;
        currentItem.hasCard = true;
        if (live.status === "PENDING") {
          currentItem.isPending = true;
        }
      }
      if (turn.streaming) {
        currentItem.isStreaming = true;
      }
    }
  }

  return items;
}

function setActiveMinimapDot(anchorId) {
  if (!dom.turnMinimap || dom.turnMinimap.hidden || !anchorId) return;
  state.activeMinimapAnchor = anchorId;
  for (const btn of dom.turnMinimap.querySelectorAll("[data-jump-anchor]")) {
    const isActive = btn.dataset.jumpAnchor === anchorId;
    btn.classList.toggle("is-active", isActive);
    btn.setAttribute("aria-current", isActive ? "true" : "false");
  }
}

function syncActiveMinimapDotFromScroll() {
  if (!dom.turnMinimap || dom.turnMinimap.hidden) return;
  const anchors = [...dom.messageList.querySelectorAll("[data-turn-anchor]")];
  if (anchors.length === 0) return;

  const scroller = dom.chatScroll;
  if (scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight < 28) {
    setActiveMinimapDot(anchors[anchors.length - 1].dataset.turnAnchor);
    return;
  }

  const scrollerRect = scroller.getBoundingClientRect();
  const pivotY = scrollerRect.top + Math.min(180, scrollerRect.height * 0.28);
  let active = anchors[0].dataset.turnAnchor;

  for (const node of anchors) {
    const top = node.getBoundingClientRect().top;
    if (top <= pivotY) {
      active = node.dataset.turnAnchor;
    } else {
      break;
    }
  }
  setActiveMinimapDot(active);
}

function scheduleMinimapScrollSync() {
  if (state.minimapRafId !== null) return;
  state.minimapRafId = window.requestAnimationFrame(() => {
    state.minimapRafId = null;
    syncActiveMinimapDotFromScroll();
  });
}

function jumpToTurnAnchor(anchorId) {
  if (!anchorId) return;
  const target = dom.messageList.querySelector(`[data-turn-anchor="${anchorId}"]`);
  if (!target) return;
  const reducedMotion =
    typeof window.matchMedia === "function" &&
    window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  target.scrollIntoView({ behavior: reducedMotion ? "auto" : "smooth", block: "start" });
  setActiveMinimapDot(anchorId);
  target.classList.remove("is-jump-target");
  void target.offsetWidth;
  target.classList.add("is-jump-target");
  window.setTimeout(() => {
    target.classList.remove("is-jump-target");
  }, 950);
}

function renderChatArea(scrollPolicy = "auto") {
  const convId = state.currentConversationId;
  const turns = buildDisplayTurns(convId);
  const minimapItems = assignTurnAnchorsAndBuildMinimap(turns);
  const inlineActionIds = new Set();

  for (const t of turns) {
    const cards = Array.isArray(t.confirmationCards)
      ? t.confirmationCards
      : t.confirmationCard
        ? [t.confirmationCard]
        : [];
    for (const card of cards) {
      if (card && card.actionId) inlineActionIds.add(card.actionId);
    }
  }

  clearChildren(dom.messageList);
  clearChildren(dom.hydratedActions);

  const selected = state.selectedSessions.get(draftKey(convId));
  const selectedSessionId = selected ? selected.sessionId : null;

  const actionHandlers = {
    onConfirm: (actionId) => void handleActionDecision(actionId, "confirm"),
    onReject: (actionId) => void handleActionDecision(actionId, "reject"),
    onRefresh: (actionId) => void handleRefreshAction(actionId),
  };

  if (turns.length === 0) {
    dom.welcomeView.hidden = false;
    renderWelcomeCanvas(
      dom.welcomeView,
      state.user ? state.user.displayName : "",
      (promptText) => {
        setDraft(promptText);
        dom.composerInput.focus();
      }
    );
  } else {
    dom.welcomeView.hidden = true;
    const context = {
      selectedSessionId,
      onSelectCard: (card) => handlePickActivityCard(card),
      resolveAction: (actionId) => state.actions.get(actionId) || null,
      actionHandlers,
      openCitations: state.openCitations,
      onToggleCitations: (turnKey, isOpen) => {
        if (isOpen) {
          state.openCitations.add(turnKey);
        } else {
          state.openCitations.delete(turnKey);
        }
      },
      openTraces: state.openTraces,
      onToggleTrace: (traceKey, isOpen) => {
        if (isOpen) {
          state.openTraces.add(traceKey);
        } else {
          state.openTraces.delete(traceKey);
        }
      },
    };
    for (const turn of turns) {
      dom.messageList.appendChild(renderMessageTurn(turn, context));
      if (!turn.streaming) {
        const cards = Array.isArray(turn.confirmationCards)
          ? turn.confirmationCards
          : turn.confirmationCard
            ? [turn.confirmationCard]
            : [];
        for (const card of cards) {
          if (card && card.actionId) {
            state.revealedActionIds.add(card.actionId);
          }
        }
      }
    }
  }

  if (convId) {
    const entry = state.convCache.get(convId);
    const recoveredIds = (entry ? entry.hydratedIds : []).filter(
      (id) => !inlineActionIds.has(id) && state.actions.has(id)
    );
    if (recoveredIds.length > 0) {
      dom.hydratedActions.appendChild(
        el("div", {
          className: "lh-hydrated-actions__label",
          text: "未关联到具体回复的历史操作卡",
        })
      );
      for (const actId of recoveredIds) {
        const cardState = state.actions.get(actId);
        if (cardState) {
          dom.hydratedActions.appendChild(renderConfirmationCard(cardState, actionHandlers));
        }
      }
    }
  }

  const validAnchor = minimapItems.some((i) => i.anchorId === state.activeMinimapAnchor)
    ? state.activeMinimapAnchor
    : minimapItems.length > 0
      ? minimapItems[minimapItems.length - 1].anchorId
      : null;
  renderTurnMinimap(dom.turnMinimap, minimapItems, validAnchor, jumpToTurnAnchor);

  updateSelectedSessionBar();
  updateComposerControls();

  if (scrollPolicy === "force") {
    scrollToBottom(true);
  } else if (scrollPolicy === "auto") {
    scrollToBottom(false);
  }
  scheduleMinimapScrollSync();
}

function setDraft(text) {
  dom.composerInput.value = text;
  state.drafts.set(draftKey(), text);
  autoResizeComposer();
}

function handlePickActivityCard(card) {
  const key = draftKey();
  const existing = state.selectedSessions.get(key);
  if (existing && String(existing.sessionId) === String(card.sessionId)) {
    handleClearSelectedSession();
    return;
  }

  const isWaitlist = typeof card.remainingCapacity === "number" && card.remainingCapacity <= 0;
  const timeText = formatSessionRange(card.startsAt, card.endsAt);
  const autoPrompt = isWaitlist
    ? `请帮我加入「${card.title}」（${timeText}，场次编号 ${card.sessionId}）的候补。`
    : `请帮我预约「${card.title}」（${timeText}，场次编号 ${card.sessionId}）。`;

  state.selectedSessions.set(key, {
    sessionId: card.sessionId,
    title: card.title,
    startsAt: card.startsAt,
    endsAt: card.endsAt,
    autoPrompt,
  });

  setDraft(autoPrompt);
  showComposerError("");
  renderChatArea("none");
  dom.composerInput.focus();
}

function handleClearSelectedSession() {
  const key = draftKey();
  const existing = state.selectedSessions.get(key);
  state.selectedSessions.delete(key);
  if (existing && dom.composerInput.value === existing.autoPrompt) {
    setDraft("");
  }
  renderChatArea("none");
}

function handleSessionExpired(message = "登录已失效，请重新登录。") {
  abortAllStreams();
  clearAuthMemory();
  clearAllActionRefs();
  state.user = null;
  state.conversations = [];
  state.currentConversationId = null;
  state.convCache.clear();
  state.titles.clear();
  state.streams.clear();
  state.actions.clear();
  state.expiredProbed.clear();
  state.drafts.clear();
  state.selectedSessions.clear();
  state.openCitations.clear();
  state.traceEnabled = false;
  state.openTraces.clear();
  syncTraceToggleUi();
  state.unreadCompletedIds.clear();
  state.completedTurnKeys.clear();
  state.revealedActionIds.clear();
  state.activeMinimapAnchor = null;
  state.openMenuConvId = null;
  state.deletingConvId = null;
  if (dom.convContextMenu) dom.convContextMenu.hidden = true;
  closeDeleteConvDialog({ force: true });
  clearToasts();
  showLogoutAlert("");
  showComposerError("");
  if (INTEGRATED_MODE) {
    redirectToMainAssistantEntry();
    return;
  }
  showLoginError(message);
  setActiveView("login");
}

function stopActionPoll(actionId) {
  const existing = state.actionPollTimers.get(actionId);
  if (!existing) return;
  window.clearTimeout(existing.timerId);
  state.actionPollTimers.delete(actionId);
}

function clearAllActionPolls() {
  for (const entry of state.actionPollTimers.values()) {
    window.clearTimeout(entry.timerId);
  }
  state.actionPollTimers.clear();
}

function scheduleActionPoll(
  actionId,
  targetConvId = state.currentConversationId,
  remaining = HOT_ACTION_POLL_MAX_ATTEMPTS
) {
  stopActionPoll(actionId);
  if (!state.user || !targetConvId || remaining <= 0) return;
  if (targetConvId !== state.currentConversationId) return;

  const timerId = window.setTimeout(() => {
    state.actionPollTimers.delete(actionId);
    if (!state.user || targetConvId !== state.currentConversationId) return;
    const current = state.actions.get(actionId);
    if (!current || current.status !== "EXECUTING" || current.busy || current.refreshing) {
      return;
    }
    void handleRefreshAction(actionId, targetConvId, { pollRemaining: remaining - 1 });
  }, HOT_ACTION_POLL_INTERVAL_MS);

  state.actionPollTimers.set(actionId, { timerId, remaining, convId: targetConvId });
}

async function handleActionDecision(actionId, kind) {
  const current = state.actions.get(actionId);
  const canSubmit =
    current &&
    !current.busy &&
    (current.status === "PENDING" || (kind === "confirm" && current.status === "UNKNOWN"));
  if (!canSubmit) return;

  const targetConvId = state.currentConversationId;
  stopActionPoll(actionId);
  current.busy = kind;
  current.networkError = null;
  state.actions.set(actionId, current);
  renderChatArea("none");

  try {
    const snapshot =
      kind === "confirm" ? await confirmAction(actionId) : await rejectAction(actionId);
    const updated = normalizeActionSnapshot(snapshot);
    state.actions.set(actionId, updated);
    if (updated.status === "EXECUTING") {
      scheduleActionPoll(actionId, targetConvId);
    } else {
      stopActionPoll(actionId);
    }
    renderSidebar();
    renderChatArea("none");
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      handleSessionExpired();
      return;
    }
    if (error instanceof ApiError && error.status === 404) {
      if (state.currentConversationId) {
        removeActionId(state.currentConversationId, actionId);
      }
      current.busy = null;
      current.networkError = "未找到该操作记录，请刷新对话或重新发起。";
      state.actions.set(actionId, current);
      renderChatArea("none");
      return;
    }
    current.busy = null;
    current.networkError =
      error instanceof ApiError && (error.status === 0 || error.status >= 500)
        ? `${error.message} 系统可能已收到本次请求，请点击「查询实际结果」核实。`
        : (error && error.message) || "提交状态未明，请点击「查询实际结果」核实。";
    state.actions.set(actionId, current);
    renderChatArea("none");
  }
}

async function handleRefreshAction(actionId, targetConvId = state.currentConversationId, options = {}) {
  stopActionPoll(actionId);
  const existing = state.actions.get(actionId);
  if (existing) {
    existing.refreshing = true;
    state.actions.set(actionId, existing);
    if (targetConvId === state.currentConversationId) {
      renderChatArea("none");
    }
  }

  try {
    const snapshot = await getAction(actionId);
    const updated = normalizeActionSnapshot(snapshot);
    state.actions.set(actionId, updated);
    if (updated.status === "EXECUTING" && targetConvId === state.currentConversationId) {
      const nextRemaining =
        typeof options.pollRemaining === "number"
          ? options.pollRemaining
          : HOT_ACTION_POLL_MAX_ATTEMPTS;
      if (nextRemaining > 0) {
        scheduleActionPoll(actionId, targetConvId, nextRemaining);
      }
    } else {
      stopActionPoll(actionId);
    }
    renderSidebar();
    if (targetConvId === state.currentConversationId) {
      renderChatArea("none");
    }
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      handleSessionExpired();
      return;
    }
    if (error instanceof ApiError && error.status === 404) {
      if (targetConvId) {
        removeActionId(targetConvId, actionId);
        const entry = state.convCache.get(targetConvId);
        if (entry) {
          entry.hydratedIds = entry.hydratedIds.filter((id) => id !== actionId);
        }
      }
      state.actions.delete(actionId);
      renderSidebar();
      if (targetConvId === state.currentConversationId) {
        renderChatArea("none");
      }
      return;
    }
    if (existing) {
      existing.refreshing = false;
      existing.networkError = (error && error.message) || "暂时无法查询状态，请稍后重试。";
      state.actions.set(actionId, existing);
      if (targetConvId === state.currentConversationId) {
        renderChatArea("none");
      }
    }
  }
}

async function hydrateConversationActions(convId) {
  if (!isConversationAlive(convId)) return;
  const combinedRefs = getCombinedActionRefs(convId);
  if (combinedRefs.length === 0) return;
  const entry = getOrCreateConvEntry(convId);

  await Promise.all(
    combinedRefs.map(async (ref) => {
      const actId = ref.actionId;
      try {
        const snapshot = await getAction(actId);
        if (!state.user || !isConversationAlive(convId)) return;
        const normalized = normalizeActionSnapshot(snapshot);
        state.actions.set(actId, normalized);
        state.revealedActionIds.add(actId);
        if (!entry.hydratedIds.includes(actId)) {
          entry.hydratedIds.push(actId);
        }
      } catch (error) {
        if (!state.user || !isConversationAlive(convId)) return;
        if (error instanceof ApiError && error.status === 401) {
          handleSessionExpired();
        } else if (error instanceof ApiError && error.status === 404) {
          removeActionId(convId, actId);
          entry.hydratedIds = entry.hydratedIds.filter((id) => id !== actId);
          entry.serverActionRefs = (entry.serverActionRefs || []).filter((r) => r.actionId !== actId);
        }
      }
    })
  );

  if (!state.user || !isConversationAlive(convId)) return;
  renderSidebar();
  if (state.currentConversationId === convId) {
    renderChatArea("none");
    for (const ref of combinedRefs) {
      const card = state.actions.get(ref.actionId);
      if (card && card.status === "EXECUTING") {
        scheduleActionPoll(ref.actionId, convId);
      }
    }
  }
}

function tickCountdowns() {
  const nodes = document.querySelectorAll("[data-countdown-action-id]");
  const toProbe = [];

  for (const node of nodes) {
    const actionId = node.dataset.countdownActionId;
    const expiresAt = node.dataset.expiresAt;
    const cardState = state.actions.get(actionId);
    if (!cardState || cardState.status !== "PENDING") continue;

    const remaining = getRemainingSeconds(expiresAt);
    const valEl = node.querySelector(".lh-countdown__value");
    if (valEl) {
      valEl.textContent = `剩余 ${formatCountdown(remaining)}`;
    }

    if (remaining <= 0 && !state.expiredProbed.has(actionId)) {
      state.expiredProbed.add(actionId);
      toProbe.push(actionId);
    }
  }

  if (toProbe.length > 0) {
    renderChatArea("none");
    for (const actionId of toProbe) {
      void handleRefreshAction(actionId);
    }
  }
}

function abortAllStreams() {
  clearAllActionPolls();
  for (const run of state.streams.values()) {
    if (run.streaming && run.controller) {
      try {
        run.controller.abort();
      } catch {
        // Ignore already aborted controller.
      }
    }
  }
}

function stopCurrentStream() {
  if (!state.currentConversationId) return;
  const run = state.streams.get(state.currentConversationId);
  if (!run || !run.streaming) return;
  run.stoppedByUser = true;
  run.controller.abort();
}

function touchConversationTimestamp(convId) {
  const nowIso = new Date().toISOString();
  const idx = state.conversations.findIndex((c) => c.conversationId === convId);
  if (idx >= 0) {
    const item = { ...state.conversations[idx], updatedAt: nowIso };
    state.conversations.splice(idx, 1);
    state.conversations.unshift(item);
  }
}

function commitRunToCache(convId, run) {
  const entry = getOrCreateConvEntry(convId);
  const userMsgId = run.userMessageId || `local-user-${Date.now()}`;
  const assistantMsgId = run.assistantMessageId || `local-assistant-${Date.now()}`;

  entry.messages.push({
    messageId: userMsgId,
    role: "user",
    content: run.userContent,
    createdAt: run.startedAt,
  });

  let committedAssistantId = null;
  if (run.text || run.activityCards.length || run.citations.length || run.confirmationCard || run.stoppedByUser || run.errorMessage || run.trace) {
    committedAssistantId = assistantMsgId;
    entry.messages.push({
      messageId: assistantMsgId,
      role: "assistant",
      content: run.text,
      createdAt: new Date().toISOString(),
    });
    entry.turnsMeta.set(assistantMsgId, {
      activityCards: run.activityCards,
      citations: run.citations,
      confirmationCard: run.confirmationCard,
      stoppedByUser: run.stoppedByUser,
      errorMessage: run.errorMessage,
      trace: run.trace || null,
    });
    if (run.trace) {
      entry.tracesByMsgId.set(assistantMsgId, run.trace);
    }
  }

  if (run.confirmationCard && committedAssistantId) {
    addActionId(convId, run.confirmationCard.actionId, committedAssistantId);
  }

  if (!state.titles.has(convId)) {
    const title = deriveTitleFromMessages(entry.messages);
    if (title) state.titles.set(convId, title);
  }

  state.streams.delete(convId);
  touchConversationTimestamp(convId);
  return committedAssistantId;
}

async function selectConversation(convId) {
  if (!convId || !isConversationAlive(convId)) return;
  clearAllActionPolls();
  closeConvContextMenu();
  state.currentConversationId = convId;
  state.unreadCompletedIds.delete(convId);
  updateWorkspaceTitle();
  closeDrawer();
  showComposerError("");

  const savedDraft = state.drafts.get(draftKey(convId)) || "";
  dom.composerInput.value = savedDraft;
  autoResizeComposer();

  renderSidebar();
  renderChatArea("force");

  const entry = getOrCreateConvEntry(convId);
  const activeRun = state.streams.get(convId);

  if (!entry.loaded && !(activeRun && activeRun.streaming)) {
    try {
      const detail = await getConversation(convId);
      if (!state.user || !isConversationAlive(convId)) return;
      entry.messages = Array.isArray(detail.messages) ? detail.messages : [];
      entry.serverActionRefs = Array.isArray(detail.actionRefs)
        ? detail.actionRefs
            .filter((ref) => ref && typeof ref.actionId === "string" && ref.actionId.trim())
            .map((ref) => ({
              actionId: ref.actionId.trim().toLowerCase(),
              messageId: typeof ref.messageId === "string" && ref.messageId.trim() ? ref.messageId.trim() : null,
            }))
        : [];
      for (const ref of entry.serverActionRefs) {
        addActionId(convId, ref.actionId, ref.messageId);
      }
      entry.tracesByMsgId.clear();
      entry.errorTracesByUserMsgId.clear();
      if (Array.isArray(detail.traces)) {
        for (const tr of detail.traces) {
          if (!tr || typeof tr !== "object") continue;
          if (typeof tr.messageId === "string" && tr.messageId) {
            entry.tracesByMsgId.set(tr.messageId, tr);
          } else if (typeof tr.userMessageId === "string" && tr.userMessageId) {
            entry.errorTracesByUserMsgId.set(tr.userMessageId, tr);
          }
        }
      }
      entry.loaded = true;
      if (typeof detail.title === "string" && detail.title.trim()) {
        setConversationTitle(convId, detail.title);
      } else if (!state.titles.has(convId)) {
        const derived = deriveTitleFromMessages(entry.messages);
        if (derived) state.titles.set(convId, derived);
      }
      renderSidebar();
      if (state.currentConversationId === convId) {
        renderChatArea("force");
      }
    } catch (error) {
      if (!state.user || !isConversationAlive(convId)) return;
      if (error instanceof ApiError && error.status === 401) {
        handleSessionExpired();
        return;
      }
      if (state.currentConversationId === convId) {
        showComposerError((error && error.message) || "加载对话历史失败。");
      }
    }
  }

  if (isConversationAlive(convId)) {
    void hydrateConversationActions(convId);
  }
}

function isConversationAlive(convId) {
  return Boolean(convId && state.conversations.some((c) => c.conversationId === convId));
}

function getConversationTitle(convId) {
  const conv = state.conversations.find((c) => c.conversationId === convId);
  const serverTitle = conv && typeof conv.title === "string" ? conv.title.trim() : "";
  return state.titles.get(convId) || serverTitle || "新对话";
}

function isConversationStreaming(convId) {
  const run = state.streams.get(convId);
  return Boolean(run && run.streaming);
}

function conversationHasPendingAction(convId) {
  const { pendingActionIds } = computeSidebarIndicators();
  return pendingActionIds.has(convId);
}

function syncContextMenuState() {
  if (!dom.convContextMenu) return;
  const convId = state.openMenuConvId;
  if (!convId || !isConversationAlive(convId)) {
    if (state.openMenuConvId !== null || !dom.convContextMenu.hidden) {
      state.openMenuConvId = null;
      dom.convContextMenu.hidden = true;
    }
    return;
  }
  const streaming = isConversationStreaming(convId);
  const busy = state.deletingConvId === convId;
  dom.convMenuDeleteBtn.disabled = streaming || busy;
  dom.convMenuDeleteLabel.textContent = busy ? "正在删除…" : "删除对话";
  dom.convMenuHint.hidden = !streaming;
  dom.convMenuHint.textContent = streaming ? "生成中暂不可删除，请先停止生成。" : "";
}

function openConvContextMenu(convId, anchorBtn) {
  if (!dom.convContextMenu || !isConversationAlive(convId)) return;
  if (state.openMenuConvId === convId && !dom.convContextMenu.hidden) {
    closeConvContextMenu();
    return;
  }
  state.openMenuConvId = convId;
  dom.convContextMenu.hidden = false;
  syncContextMenuState();

  const rect = anchorBtn.getBoundingClientRect();
  const menuRect = dom.convContextMenu.getBoundingClientRect();
  const menuWidth = menuRect.width || 176;
  const menuHeight = menuRect.height || 48;
  let left = rect.right - menuWidth;
  if (left < 8) left = 8;
  if (left + menuWidth > window.innerWidth - 8) {
    left = Math.max(8, window.innerWidth - menuWidth - 8);
  }
  let top = rect.bottom + 6;
  if (top + menuHeight > window.innerHeight - 12) {
    top = Math.max(8, rect.top - menuHeight - 6);
  }
  dom.convContextMenu.style.left = `${Math.round(left)}px`;
  dom.convContextMenu.style.top = `${Math.round(top)}px`;

  renderSidebar();
  if (!dom.convMenuDeleteBtn.disabled) {
    dom.convMenuDeleteBtn.focus();
  }
}

function closeConvContextMenu() {
  if (state.openMenuConvId === null && (!dom.convContextMenu || dom.convContextMenu.hidden)) {
    return;
  }
  state.openMenuConvId = null;
  if (dom.convContextMenu) {
    dom.convContextMenu.hidden = true;
  }
  renderSidebar();
}

function openDeleteConvDialog(convId) {
  closeConvContextMenu();
  if (!dom.deleteConvModal || !isConversationAlive(convId) || isConversationStreaming(convId)) {
    return;
  }
  state.deleteDialogConvId = convId;
  const title = getConversationTitle(convId);
  dom.deleteModalDesc.textContent = `确定删除「${title}」吗？删除后该对话将从你的会话列表中移除，无法再查看。`;
  dom.deleteModalPendingNote.hidden = !conversationHasPendingAction(convId);
  dom.deleteModalError.hidden = true;
  dom.deleteModalError.textContent = "";
  dom.deleteModalCancelBtn.disabled = false;
  dom.deleteModalConfirmBtn.disabled = false;
  dom.deleteModalConfirmBtn.textContent = "确认删除";
  dom.deleteConvModal.hidden = false;
  dom.deleteModalCancelBtn.focus();
}

function closeDeleteConvDialog({ force = false } = {}) {
  if (state.deletingConvId && !force) return;
  state.deleteDialogConvId = null;
  if (dom.deleteConvModal) {
    dom.deleteConvModal.hidden = true;
  }
  if (dom.deleteModalError) {
    dom.deleteModalError.hidden = true;
    dom.deleteModalError.textContent = "";
  }
}

function purgeDeletedConversationState(convId) {
  const entry = state.convCache.get(convId);
  const ownedActionIds = new Set();
  const ownedMessageIds = new Set();
  const ownedTraceKeys = new Set();
  if (entry) {
    for (const msg of entry.messages || []) {
      if (msg && msg.messageId) ownedMessageIds.add(msg.messageId);
    }
    for (const tr of (entry.tracesByMsgId && entry.tracesByMsgId.values()) || []) {
      if (tr && tr.requestId) ownedTraceKeys.add(tr.requestId);
    }
    for (const tr of (entry.errorTracesByUserMsgId && entry.errorTracesByUserMsgId.values()) || []) {
      if (tr && tr.requestId) ownedTraceKeys.add(tr.requestId);
    }
    for (const meta of entry.turnsMeta.values()) {
      if (meta && meta.confirmationCard && meta.confirmationCard.actionId) {
        ownedActionIds.add(meta.confirmationCard.actionId);
      }
      if (meta && meta.trace && meta.trace.requestId) {
        ownedTraceKeys.add(meta.trace.requestId);
      }
    }
    for (const actId of entry.hydratedIds || []) ownedActionIds.add(actId);
    for (const ref of entry.serverActionRefs || []) {
      if (ref && ref.actionId) ownedActionIds.add(ref.actionId);
    }
  }
  for (const ref of getActionRefs(convId)) {
    if (ref && ref.actionId) ownedActionIds.add(ref.actionId);
  }

  state.convCache.delete(convId);
  state.titles.delete(convId);
  state.drafts.delete(draftKey(convId));
  state.selectedSessions.delete(draftKey(convId));
  state.unreadCompletedIds.delete(convId);
  state.streams.delete(convId);
  clearConversationActionRefs(convId);

  for (const actId of ownedActionIds) {
    state.actions.delete(actId);
    state.expiredProbed.delete(actId);
    state.revealedActionIds.delete(actId);
  }
  for (const msgId of ownedMessageIds) {
    state.completedTurnKeys.delete(msgId);
    state.openCitations.delete(msgId);
    state.openTraces.delete(msgId);
  }
  for (const traceKey of ownedTraceKeys) {
    state.openTraces.delete(traceKey);
  }
}

async function confirmDeleteConversation() {
  const convId = state.deleteDialogConvId;
  if (!convId || state.deletingConvId) return;
  if (isConversationStreaming(convId)) {
    dom.deleteModalError.textContent = "此会话正在生成回复，请先停止后再删除。";
    dom.deleteModalError.hidden = false;
    return;
  }

  state.deletingConvId = convId;
  dom.deleteModalConfirmBtn.disabled = true;
  dom.deleteModalCancelBtn.disabled = true;
  dom.deleteModalConfirmBtn.textContent = "正在删除…";
  dom.deleteModalError.hidden = true;
  dom.deleteModalError.textContent = "";

  let alreadyGone = false;
  try {
    await deleteConversation(convId);
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      state.deletingConvId = null;
      closeDeleteConvDialog({ force: true });
      handleSessionExpired();
      return;
    }
    if (error instanceof ApiError && error.status === 404) {
      alreadyGone = true;
    } else {
      state.deletingConvId = null;
      dom.deleteModalConfirmBtn.disabled = false;
      dom.deleteModalCancelBtn.disabled = false;
      dom.deleteModalConfirmBtn.textContent = "确认删除";
      dom.deleteModalError.textContent = (error && error.message) || "删除对话失败，请稍后重试。";
      dom.deleteModalError.hidden = false;
      return;
    }
  }

  if (!state.user) {
    state.deletingConvId = null;
    closeDeleteConvDialog({ force: true });
    return;
  }

  const removedIdx = state.conversations.findIndex((c) => c.conversationId === convId);
  const wasActive = state.currentConversationId === convId;
  if (removedIdx >= 0) {
    state.conversations.splice(removedIdx, 1);
  }
  purgeDeletedConversationState(convId);
  state.deletingConvId = null;
  closeDeleteConvDialog({ force: true });
  updateWorkspaceTitle();

  if (!wasActive) {
    renderSidebar();
    if (alreadyGone) {
      showCompletionToast({ title: "该对话已被移除", durationMs: 2600 });
    }
    return;
  }

  if (state.conversations.length > 0) {
    const nextIdx = Math.min(Math.max(removedIdx, 0), state.conversations.length - 1);
    await selectConversation(state.conversations[nextIdx].conversationId);
    return;
  }

  state.currentConversationId = null;
  dom.composerInput.value = "";
  autoResizeComposer();
  renderSidebar();
  renderChatArea("force");

  try {
    const created = await createConversation();
    if (!state.user) return;
    state.conversations.unshift(created);
    const newEntry = getOrCreateConvEntry(created.conversationId);
    newEntry.loaded = true;
    state.currentConversationId = created.conversationId;
    dom.composerInput.value = "";
    autoResizeComposer();
    renderSidebar();
    renderChatArea("force");
    dom.composerInput.focus();
  } catch (createError) {
    if (createError instanceof ApiError && createError.status === 401) {
      handleSessionExpired();
      return;
    }
    showComposerError(
      (createError && createError.message) || "对话已删除，但自动创建新对话失败，直接发送消息即可开始。"
    );
  }
}

async function createNewConversation() {
  showComposerError("");
  closeDrawer();
  const currentId = state.currentConversationId;
  if (currentId) {
    const currentEntry = state.convCache.get(currentId);
    const currentRun = state.streams.get(currentId);
    const currentConv = state.conversations.find((c) => c.conversationId === currentId);
    const hasTitle = Boolean(
      state.titles.has(currentId) || (currentConv && typeof currentConv.title === "string" && currentConv.title.trim())
    );
    if (currentEntry && currentEntry.loaded && currentEntry.messages.length === 0 && !currentRun && !hasTitle) {
      dom.composerInput.focus();
      return;
    }
  }
  try {
    const created = await createConversation();
    state.conversations.unshift(created);
    const entry = getOrCreateConvEntry(created.conversationId);
    entry.loaded = true;
    state.currentConversationId = created.conversationId;
    dom.composerInput.value = "";
    autoResizeComposer();
    renderSidebar();
    renderChatArea("force");
    dom.composerInput.focus();
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      handleSessionExpired();
      return;
    }
    showComposerError((error && error.message) || "创建新对话失败，请稍后重试。");
  }
}

async function handleSendMessage(event) {
  event.preventDefault();
  const content = dom.composerInput.value.trim();
  if (!content) return;

  showComposerError("");

  let convId = state.currentConversationId;
  if (!convId) {
    try {
      const created = await createConversation();
      state.conversations.unshift(created);
      const entry = getOrCreateConvEntry(created.conversationId);
      entry.loaded = true;
      convId = created.conversationId;
      state.currentConversationId = convId;
      state.drafts.delete("__draft__");
      renderSidebar();
    } catch (error) {
      if (error instanceof ApiError && error.status === 401) {
        handleSessionExpired();
        return;
      }
      showComposerError((error && error.message) || "创建对话失败，请重试。");
      return;
    }
  }

  const existingRun = state.streams.get(convId);
  if (existingRun && existingRun.streaming) {
    showComposerError("此会话已有消息正在处理，请等待完成或停止后再发送。");
    return;
  }

  const prevDraft = dom.composerInput.value;
  const prevSelected = state.selectedSessions.get(draftKey(convId)) || null;

  const run = {
    conversationId: convId,
    controller: new AbortController(),
    streaming: true,
    accepted: false,
    stoppedByUser: false,
    startedAt: new Date().toISOString(),
    userContent: content,
    assistantMessageId: null,
    statusStage: "working",
    statusText: "正在发送消息…",
    text: "",
    activityCards: [],
    citations: [],
    confirmationCard: null,
    errorMessage: null,
    finishReason: null,
    trace: null,
  };

  state.unreadCompletedIds.delete(convId);
  updateWorkspaceTitle();
  state.streams.set(convId, run);
  const convEntry = getOrCreateConvEntry(convId);
  const isInitialTitleTurn = !state.titles.has(convId) && convEntry.messages.length === 0;
  if (isInitialTitleTurn) {
    const preview = derivePreviewTitle(content);
    if (preview) state.titles.set(convId, preview);
  }

  state.drafts.set(draftKey(convId), "");
  state.selectedSessions.delete(draftKey(convId));
  dom.composerInput.value = "";
  autoResizeComposer();
  touchConversationTimestamp(convId);
  renderSidebar();
  renderChatArea("force");

  try {
    await streamConversationMessage(
      convId,
      content,
      {
        onEvent(eventName, payload) {
          if (!state.user || state.streams.get(convId) !== run) return;
          run.accepted = true;
          if (eventName === "meta" && payload) {
            run.assistantMessageId = payload.messageId || null;
          } else if (eventName === "status" && payload) {
            run.statusStage = payload.stage || "working";
            run.statusText = payload.message || "";
          } else if (eventName === "activity_cards" && payload && Array.isArray(payload.items)) {
            run.activityCards = mergeByKey(run.activityCards, payload.items, "sessionId");
          } else if (eventName === "citations" && payload && Array.isArray(payload.items)) {
            run.citations = mergeByKey(run.citations, payload.items, "citationId");
          } else if (eventName === "confirmation_card" && payload && payload.actionId) {
            const normalized = normalizeConfirmationCard(payload);
            state.actions.set(normalized.actionId, normalized);
            run.confirmationCard = normalized;
            addActionId(convId, normalized.actionId, run.assistantMessageId);
            const entry = getOrCreateConvEntry(convId);
            if (!entry.hydratedIds.includes(normalized.actionId)) {
              entry.hydratedIds.push(normalized.actionId);
            }
            renderSidebar();
          } else if (eventName === "text_delta" && payload && typeof payload.delta === "string") {
            run.text += payload.delta;
          } else if (eventName === "title" && payload && typeof payload.title === "string") {
            const targetId = payload.conversationId || convId;
            setConversationTitle(targetId, payload.title);
            renderSidebar();
          } else if (eventName === "trace" && payload && typeof payload === "object") {
            run.trace = payload;
          } else if (eventName === "done") {
            run.streaming = false;
            run.finishReason = (payload && payload.finishReason) || "completed";
            const liveCard = run.confirmationCard
              ? state.actions.get(run.confirmationCard.actionId) || run.confirmationCard
              : null;
            const hasPendingCard = Boolean(liveCard && liveCard.status === "PENDING");
            const committedAssistantId = commitRunToCache(convId, run);
            if (committedAssistantId) {
              state.completedTurnKeys.add(committedAssistantId);
            }
            const isBackgroundConv = state.currentConversationId !== convId;
            if (isBackgroundConv || document.hidden) {
              state.unreadCompletedIds.add(convId);
              updateWorkspaceTitle();
            }
            if (isBackgroundConv) {
              const convTitle = state.titles.get(convId) || "新对话";
              showCompletionToast({
                title: "后台对话已完成",
                detail: hasPendingCard
                  ? `「${convTitle}」已生成确认卡，点击查看`
                  : `「${convTitle}」已完成回复`,
                actionLabel: "立即查看",
                onAction: () => void selectConversation(convId),
                durationMs: 6500,
              });
            } else {
              showCompletionToast({
                title: hasPendingCard ? "回复已完成 · 请核对确认卡" : "助手已完成本轮回复",
                detail: hasPendingCard ? "确认卡已在回复下方展开，确认后才会执行。" : "",
                durationMs: 3600,
              });
            }
            renderSidebar();
          } else if (eventName === "error") {
            run.streaming = false;
            const code = payload && payload.code;
            const msg = (payload && payload.message) || "本轮执行失败，请稍后重试。";
            if (code === "SESSION_EXPIRED") {
              handleSessionExpired(msg);
              return;
            }
            run.errorMessage = msg;
            commitRunToCache(convId, run);
            renderSidebar();
          }

          if (state.currentConversationId === convId) {
            if (
              (eventName === "text_delta" ||
                eventName === "status" ||
                eventName === "confirmation_card") &&
              updateLiveTurnDom(dom.messageList, run)
            ) {
              scrollToBottom(false);
            } else {
              renderChatArea("auto");
            }
          }
        },
        onAborted() {
          if (!state.user || state.streams.get(convId) !== run) return;
          run.streaming = false;
          run.stoppedByUser = true;
          commitRunToCache(convId, run);
          renderSidebar();
          if (state.currentConversationId === convId) {
            renderChatArea("auto");
          }
        },
        onUnexpectedEof() {
          if (!state.user || state.streams.get(convId) !== run) return;
          run.streaming = false;
          run.errorMessage = "连接意外中断，请重试。";
          commitRunToCache(convId, run);
          renderSidebar();
          if (state.currentConversationId === convId) {
            renderChatArea("auto");
          }
        },
      },
      run.controller.signal
    );
  } catch (error) {
    if (!state.user || state.streams.get(convId) !== run) return;
    if (error instanceof StreamHttpError && error.status === 401) {
      handleSessionExpired(error.message);
      return;
    }

    if (!run.accepted) {
      state.streams.delete(convId);
      if (isInitialTitleTurn && convEntry.messages.length === 0) {
        state.titles.delete(convId);
      }
      state.drafts.set(draftKey(convId), prevDraft);
      if (prevSelected) {
        state.selectedSessions.set(draftKey(convId), prevSelected);
      }
      if (state.currentConversationId === convId) {
        dom.composerInput.value = prevDraft;
        autoResizeComposer();
        showComposerError(
          (error && error.message) || "发送失败，请检查内容或网络连接后重试。"
        );
        renderChatArea("none");
      }
      renderSidebar();
      return;
    }

    run.streaming = false;
    run.errorMessage = (error && error.message) || "连接意外中断，请重试。";
    commitRunToCache(convId, run);
    renderSidebar();
    if (state.currentConversationId === convId) {
      renderChatArea("auto");
    }
  }
}

function updateAccountHeader() {
  if (!state.user) return;
  const name = state.user.displayName || state.user.email || "LocalHub 用户";
  dom.accountName.textContent = name;
  dom.accountAvatar.textContent = name.trim().charAt(0).toUpperCase() || "U";
  syncTraceToggleUi();
}

async function enterWorkspace(user) {
  state.user = user;
  if (INTEGRATED_MODE && new URLSearchParams(window.location.search).has("from")) {
    window.history.replaceState(null, "", window.location.pathname);
  }
  showLoginNotice("");
  showLoginError("");
  showLogoutAlert("");
  updateAccountHeader();
  setActiveView("workspace");

  try {
    state.conversations = await listConversations();
    for (const conv of state.conversations) {
      if (conv && typeof conv.title === "string" && conv.title.trim()) {
        state.titles.set(conv.conversationId, conv.title.trim());
      }
    }
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      handleSessionExpired();
      return;
    }
    state.conversations = [];
    showComposerError((error && error.message) || "加载对话列表失败。");
  }

  if (state.conversations.length > 0) {
    await selectConversation(state.conversations[0].conversationId);
  } else {
    state.currentConversationId = null;
    renderSidebar();
    renderChatArea("force");
  }
}

async function handleLoginSubmit(event) {
  event.preventDefault();
  const email = dom.loginEmail.value.trim();
  const password = dom.loginPassword.value;

  if (!email || !password) {
    showLoginError("请输入邮箱和密码。");
    return;
  }

  showLoginError("");
  dom.loginSubmitBtn.disabled = true;
  dom.loginSubmitBtn.classList.add("is-loading");
  dom.loginSubmitBtn.textContent = "正在登录…";

  try {
    const loginUser = await login(email, password);
    dom.loginPassword.value = "";
    let fullUser = loginUser;
    try {
      fullUser = await fetchMe();
    } catch {
      fullUser = loginUser;
    }
    await enterWorkspace(fullUser);
  } catch (error) {
    showLoginError((error && error.message) || "登录失败，请检查账号和密码。");
  } finally {
    dom.loginSubmitBtn.disabled = false;
    dom.loginSubmitBtn.classList.remove("is-loading");
    dom.loginSubmitBtn.textContent = "登录并进入助手";
  }
}

async function handleLogout() {
  if (state.logoutPending) return;
  state.logoutPending = true;
  dom.logoutBtn.disabled = true;
  dom.logoutBtn.textContent = "正在退出…";
  dom.logoutRetryBtn.disabled = true;
  showLogoutAlert("");

  try {
    await logout();
    if (INTEGRATED_MODE) {
      await revokeMainSiteRefresh();
      dom.accountMenu.open = false;
      abortAllStreams();
      clearAuthMemory();
      clearAllActionRefs();
      window.location.replace("/login?loggedOut=1");
      return;
    }
    dom.accountMenu.open = false;
    handleSessionExpired("");
    showLoginNotice("你已安全退出，重新登录后可继续使用 AI 助手。");
  } catch (error) {
    dom.accountMenu.open = false;
    showLogoutAlert((error && error.message) || "退出登录未完成，请重试。");
  } finally {
    state.logoutPending = false;
    dom.logoutBtn.disabled = false;
    dom.logoutBtn.textContent = "退出登录";
    dom.logoutRetryBtn.disabled = false;
  }
}

function togglePasswordVisibility() {
  const showing = dom.loginPassword.type === "text";
  dom.loginPassword.type = showing ? "password" : "text";
  dom.togglePasswordBtn.setAttribute("aria-pressed", String(!showing));
  dom.togglePasswordBtn.setAttribute("aria-label", showing ? "显示密码" : "隐藏密码");
  clearChildren(dom.togglePasswordBtn);
  dom.togglePasswordBtn.appendChild(createSvgIcon(showing ? "eye" : "eyeOff", 18));
}

function bindEvents() {
  dom.skipLink.addEventListener("click", (event) => {
    event.preventDefault();
    dom.main.focus({ preventScroll: true });
    dom.main.scrollIntoView();
  });

  dom.loginForm.addEventListener("submit", (event) => void handleLoginSubmit(event));
  dom.togglePasswordBtn.addEventListener("click", togglePasswordVisibility);
  dom.logoutBtn.addEventListener("click", () => void handleLogout());
  dom.logoutRetryBtn.addEventListener("click", () => void handleLogout());
  if (dom.traceToggleBtn) {
    dom.traceToggleBtn.addEventListener("click", () => {
      if (!isAdminUser()) return;
      state.traceEnabled = !state.traceEnabled;
      syncTraceToggleUi();
      renderChatArea("none");
    });
  }

  dom.sidebarToggleBtn.addEventListener("click", () => setDrawerOpen(!state.drawerOpen));
  dom.sidebarCloseBtn.addEventListener("click", closeDrawer);
  dom.sidebarScrim.addEventListener("click", closeDrawer);

  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape") {
      if (state.deleteDialogConvId) {
        closeDeleteConvDialog();
        return;
      }
      if (state.openMenuConvId) {
        closeConvContextMenu();
        return;
      }
      if (state.drawerOpen) closeDrawer();
      if (dom.accountMenu.open) dom.accountMenu.open = false;
    }
  });

  document.addEventListener("click", (event) => {
    if (dom.accountMenu.open && !dom.accountMenu.contains(event.target)) {
      dom.accountMenu.open = false;
    }
    if (
      state.openMenuConvId &&
      dom.convContextMenu &&
      !dom.convContextMenu.contains(event.target) &&
      !(event.target instanceof Element && event.target.closest(".lh-conv-item__more"))
    ) {
      closeConvContextMenu();
    }
  });

  if (dom.convMenuDeleteBtn) {
    dom.convMenuDeleteBtn.addEventListener("click", () => {
      if (state.openMenuConvId) {
        openDeleteConvDialog(state.openMenuConvId);
      }
    });
  }
  if (dom.deleteModalCancelBtn) {
    dom.deleteModalCancelBtn.addEventListener("click", () => closeDeleteConvDialog());
  }
  if (dom.deleteModalConfirmBtn) {
    dom.deleteModalConfirmBtn.addEventListener("click", () => void confirmDeleteConversation());
  }
  if (dom.deleteConvModal) {
    dom.deleteConvModal.addEventListener("click", (event) => {
      if (event.target === dom.deleteConvModal) {
        closeDeleteConvDialog();
      }
    });
  }
  dom.conversationList.addEventListener(
    "scroll",
    () => {
      if (state.openMenuConvId) closeConvContextMenu();
    },
    { passive: true }
  );
  window.addEventListener("resize", () => {
    if (state.openMenuConvId) closeConvContextMenu();
  });

  dom.newChatBtn.addEventListener("click", () => void createNewConversation());
  dom.clearSessionBtn.addEventListener("click", handleClearSelectedSession);
  dom.composerErrorClose.addEventListener("click", () => showComposerError(""));

  dom.composerInput.addEventListener("input", () => {
    state.drafts.set(draftKey(), dom.composerInput.value);
    autoResizeComposer();
  });

  dom.composerInput.addEventListener("keydown", (event) => {
    if (event.key === "Enter" && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      dom.composerForm.requestSubmit();
    }
  });

  dom.clearDraftBtn.addEventListener("click", () => {
    setDraft("");
    state.selectedSessions.delete(draftKey());
    renderChatArea("none");
    dom.composerInput.focus();
  });

  dom.composerForm.addEventListener("submit", (event) => void handleSendMessage(event));
  dom.stopBtn.addEventListener("click", stopCurrentStream);
  dom.chatScroll.addEventListener("scroll", scheduleMinimapScrollSync, { passive: true });

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && state.user) {
      if (state.currentConversationId && state.unreadCompletedIds.has(state.currentConversationId)) {
        state.unreadCompletedIds.delete(state.currentConversationId);
        renderSidebar();
      }
      updateWorkspaceTitle();
    }
  });
}

async function bootstrap() {
  applyIntegratedLinks();
  bindEvents();
  showBootState("正在连接 LocalHub AI 助手…");

  if (!state.countdownTimerId) {
    state.countdownTimerId = window.setInterval(tickCountdowns, 1000);
  }

  try {
    const user = await fetchMe();
    if (user) {
      await enterWorkspace(user);
    } else if (INTEGRATED_MODE) {
      redirectToMainAssistantEntry();
    } else {
      showLoginNotice("请先登录你的 LocalHub 账号，再使用 AI 活动助手。");
      setActiveView("login");
      dom.loginEmail.focus();
    }
  } catch (error) {
    if (INTEGRATED_MODE) {
      showBootState((error && error.message) || "AI 助手服务暂时不可用，请稍后重试。", {
        isError: true,
        retryHref: "/assistant-entry",
        retryLabel: "重试连接",
        secondaryHref: "/",
        secondaryLabel: "返回主站首页",
      });
      return;
    }
    showLoginError((error && error.message) || "服务暂时不可用，请稍后重试。");
    setActiveView("login");
  }
}

void bootstrap();
