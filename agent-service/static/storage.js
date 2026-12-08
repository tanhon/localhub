const STORAGE_KEY = "localhub_agent_action_refs_v1";
const MAX_REFS_PER_CONVERSATION = 16;
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function normalizeUuid(value) {
  if (typeof value !== "string") return null;
  const trimmed = value.trim().toLowerCase();
  return UUID_PATTERN.test(trimmed) ? trimmed : null;
}

function normalizeRefItem(item) {
  if (typeof item === "string") {
    const actionId = normalizeUuid(item);
    return actionId ? { actionId, messageId: null } : null;
  }
  if (item && typeof item === "object" && !Array.isArray(item)) {
    const actionId = normalizeUuid(item.actionId);
    if (!actionId) return null;
    return {
      actionId,
      messageId: normalizeUuid(item.messageId),
    };
  }
  return null;
}

function readMap() {
  try {
    const raw = window.sessionStorage.getItem(STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return {};
    }
    const clean = {};
    for (const [convKey, list] of Object.entries(parsed)) {
      const convId = normalizeUuid(convKey);
      if (!convId || !Array.isArray(list)) continue;
      const byActionId = new Map();
      for (const item of list) {
        const ref = normalizeRefItem(item);
        if (!ref) continue;
        const prev = byActionId.get(ref.actionId);
        byActionId.set(ref.actionId, {
          actionId: ref.actionId,
          messageId: ref.messageId || (prev ? prev.messageId : null),
        });
      }
      const validRefs = [...byActionId.values()];
      if (validRefs.length > 0) {
        clean[convId] = validRefs.slice(-MAX_REFS_PER_CONVERSATION);
      }
    }
    return clean;
  } catch {
    return {};
  }
}

function writeMap(map) {
  try {
    if (Object.keys(map).length === 0) {
      window.sessionStorage.removeItem(STORAGE_KEY);
      return;
    }
    window.sessionStorage.setItem(STORAGE_KEY, JSON.stringify(map));
  } catch {
    // Ignore quota or privacy-mode storage failures without disrupting chat.
  }
}

export function getActionRefs(conversationId) {
  const convId = normalizeUuid(conversationId);
  if (!convId) return [];
  const map = readMap();
  return Array.isArray(map[convId]) ? map[convId].map((r) => ({ ...r })) : [];
}

export function getActionIds(conversationId) {
  return getActionRefs(conversationId).map((r) => r.actionId);
}

export function addActionId(conversationId, actionId, messageId = null) {
  const convId = normalizeUuid(conversationId);
  const actId = normalizeUuid(actionId);
  if (!convId || !actId) return;
  const msgId = normalizeUuid(messageId);
  const map = readMap();
  const current = Array.isArray(map[convId]) ? map[convId] : [];
  const existing = current.find((r) => r.actionId === actId);
  const next = current.filter((r) => r.actionId !== actId);
  next.push({
    actionId: actId,
    messageId: msgId || (existing ? existing.messageId : null),
  });
  map[convId] = next.slice(-MAX_REFS_PER_CONVERSATION);
  writeMap(map);
}

export function removeActionId(conversationId, actionId) {
  const convId = normalizeUuid(conversationId);
  const actId = normalizeUuid(actionId);
  if (!convId || !actId) return;
  const map = readMap();
  const current = Array.isArray(map[convId]) ? map[convId] : [];
  const next = current.filter((r) => r.actionId !== actId);
  if (next.length === 0) {
    delete map[convId];
  } else {
    map[convId] = next;
  }
  writeMap(map);
}

export function clearConversationActionRefs(conversationId) {
  const convId = normalizeUuid(conversationId);
  if (!convId) return;
  const map = readMap();
  if (!(convId in map)) return;
  delete map[convId];
  writeMap(map);
}

export function clearAllActionRefs() {
  try {
    window.sessionStorage.removeItem(STORAGE_KEY);
  } catch {
    // Ignore unavailable storage.
  }
}
