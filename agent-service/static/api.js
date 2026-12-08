import { isValidUuid } from "./dom.js";
import { consumeEventStream } from "./sse.js";

let csrfToken = "";

export class ApiError extends Error {
  constructor(status, message) {
    super(message);
    this.name = "ApiError";
    this.status = status;
  }
}

export function clearAuthMemory() {
  csrfToken = "";
}

async function extractErrorMessage(response, fallback) {
  try {
    const text = await response.text();
    if (text) {
      const parsed = JSON.parse(text);
      if (typeof parsed.detail === "string" && parsed.detail.trim()) {
        return parsed.detail.trim();
      }
      if (Array.isArray(parsed.detail) && parsed.detail.length > 0) {
        const first = parsed.detail[0];
        if (first && typeof first.msg === "string") return first.msg;
      }
      if (typeof parsed.message === "string" && parsed.message.trim()) {
        return parsed.message.trim();
      }
    }
  } catch {
    // Use fallback below when response is not JSON.
  }
  return fallback || `请求失败（${response.status}）`;
}

async function requestJson(url, options = {}, fallbackError = "") {
  let response;
  try {
    response = await fetch(url, {
      credentials: "same-origin",
      ...options,
    });
  } catch {
    throw new ApiError(0, "网络连接失败，请检查服务是否可用后重试。");
  }

  if (!response.ok) {
    const message = await extractErrorMessage(response, fallbackError);
    throw new ApiError(response.status, message);
  }

  if (response.status === 204) {
    return null;
  }
  return response.json();
}

export async function fetchMe() {
  let response;
  try {
    const fetchOptions = {
      method: "GET",
      credentials: "same-origin",
    };
    if (typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout === "function") {
      fetchOptions.signal = AbortSignal.timeout(8000);
    }
    response = await fetch("/api/v1/auth/me", fetchOptions);
  } catch {
    throw new ApiError(0, "无法连接到 LocalHub AI 服务，请稍后刷新重试。");
  }

  if (response.status === 401) {
    csrfToken = "";
    return null;
  }

  if (!response.ok) {
    const message = await extractErrorMessage(response, "获取登录状态失败，请稍后重试。");
    throw new ApiError(response.status, message);
  }

  const data = await response.json();
  csrfToken = typeof data.csrfToken === "string" ? data.csrfToken : "";
  return {
    id: data.id,
    email: data.email,
    displayName: data.displayName,
    avatarUrl: data.avatarUrl || null,
    systemRole: data.systemRole || "USER",
  };
}

export async function login(email, password) {
  const data = await requestJson(
    "/api/v1/auth/login",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email, password }),
    },
    "登录失败，请检查邮箱或密码。"
  );

  csrfToken = typeof data.csrfToken === "string" ? data.csrfToken : "";
  return {
    id: data.userId,
    email,
    displayName: data.displayName,
    expiresAt: data.expiresAt,
  };
}

export async function logout() {
  let response;
  try {
    response = await fetch("/api/v1/auth/logout", {
      method: "POST",
      credentials: "same-origin",
      headers: { "X-CSRF-Token": csrfToken },
    });
  } catch {
    throw new ApiError(0, "网络异常，退出登录未完成，请重试。");
  }

  if (response.status === 204 || response.status === 401) {
    csrfToken = "";
    return;
  }

  const message = await extractErrorMessage(response, "退出登录未完成，请重试。");
  throw new ApiError(response.status, message);
}

export async function revokeMainSiteRefresh() {
  let response;
  try {
    response = await fetch("/api/auth/refresh/logout", {
      method: "POST",
      credentials: "same-origin",
    });
  } catch {
    throw new ApiError(0, "网络异常，主站登录态未完全退出，请重试。");
  }

  if (response.ok || response.status === 204 || response.status === 401) {
    return;
  }

  const message = await extractErrorMessage(response, "主站登录态未完全退出，请重试。");
  throw new ApiError(response.status, message);
}

export async function listConversations() {
  const data = await requestJson(
    "/api/v1/conversations",
    { method: "GET" },
    "加载对话列表失败。"
  );
  return Array.isArray(data && data.items) ? data.items : [];
}

export async function createConversation() {
  return requestJson(
    "/api/v1/conversations",
    {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
    },
    "创建新对话失败，请稍后重试。"
  );
}

export async function getConversation(conversationId) {
  return requestJson(
    `/api/v1/conversations/${encodeURIComponent(conversationId)}`,
    { method: "GET" },
    "加载对话详情失败。"
  );
}

export async function deleteConversation(conversationId) {
  return requestJson(
    `/api/v1/conversations/${encodeURIComponent(conversationId)}`,
    {
      method: "DELETE",
      headers: { "X-CSRF-Token": csrfToken },
    },
    "删除对话失败，请稍后重试。"
  );
}

function assertActionUuid(actionId) {
  if (!isValidUuid(actionId)) {
    throw new ApiError(400, "当前操作信息有误，请刷新页面后重试。");
  }
  return actionId.trim().toLowerCase();
}

export async function getAction(actionId) {
  const cleanId = assertActionUuid(actionId);
  return requestJson(
    `/api/v1/actions/${encodeURIComponent(cleanId)}`,
    { method: "GET" },
    "查询操作状态失败。"
  );
}

export async function confirmAction(actionId) {
  const cleanId = assertActionUuid(actionId);
  return requestJson(
    `/api/v1/actions/${encodeURIComponent(cleanId)}/confirm`,
    {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
    },
    "确认操作失败，请查询实际结果。"
  );
}

export async function rejectAction(actionId) {
  const cleanId = assertActionUuid(actionId);
  return requestJson(
    `/api/v1/actions/${encodeURIComponent(cleanId)}/reject`,
    {
      method: "POST",
      headers: { "X-CSRF-Token": csrfToken },
    },
    "取消操作失败，请查询实际结果。"
  );
}

export async function streamConversationMessage(conversationId, content, handlers, signal) {
  const url = `/api/v1/conversations/${encodeURIComponent(conversationId)}/messages/stream`;
  return consumeEventStream(
    url,
    {
      headers: {
        "Content-Type": "application/json",
        "X-CSRF-Token": csrfToken,
      },
      body: JSON.stringify({ content }),
      signal,
    },
    handlers
  );
}
