export class StreamHttpError extends Error {
  constructor(status, message, detail = null) {
    super(message);
    this.name = "StreamHttpError";
    this.status = status;
    this.detail = detail;
  }
}

async function readErrorMessage(response) {
  try {
    const text = await response.text();
    if (!text) return `请求失败（${response.status}）`;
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
  } catch {
    // Fallback to generic status text below.
  }
  if (response.status === 401) return "登录已失效，请重新登录。";
  if (response.status === 409) return "此会话已有消息正在处理，请稍候。";
  if (response.status === 422) return "输入内容未通过校验，请检查后重试。";
  return `请求失败（${response.status}）`;
}

function parseFrame(rawFrame) {
  const lines = rawFrame.split("\n");
  let eventName = "message";
  const dataLines = [];

  for (const line of lines) {
    if (!line || line.startsWith(":")) continue;
    const colonIndex = line.indexOf(":");
    const field = colonIndex === -1 ? line : line.slice(0, colonIndex);
    let value = colonIndex === -1 ? "" : line.slice(colonIndex + 1);
    if (value.startsWith(" ")) {
      value = value.slice(1);
    }
    if (field === "event") {
      eventName = value;
    } else if (field === "data") {
      dataLines.push(value);
    }
  }

  if (dataLines.length === 0) return null;
  const rawData = dataLines.join("\n");
  try {
    return { eventName, payload: JSON.parse(rawData) };
  } catch {
    return { eventName, payload: rawData };
  }
}

export async function consumeEventStream(url, options, handlers) {
  const { headers = {}, body, signal } = options;
  let response;
  try {
    response = await fetch(url, {
      method: "POST",
      credentials: "same-origin",
      headers,
      body,
      signal,
    });
  } catch (error) {
    if ((signal && signal.aborted) || (error && error.name === "AbortError")) {
      if (handlers.onAborted) handlers.onAborted();
      return;
    }
    throw error;
  }

  if (!response.ok) {
    const message = await readErrorMessage(response);
    throw new StreamHttpError(response.status, message);
  }

  if (!response.body) {
    if (handlers.onUnexpectedEof) handlers.onUnexpectedEof();
    return;
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder("utf-8");
  let buffer = "";
  let terminalReceived = false;

  function processFrames(flushRemainder) {
    buffer = buffer.replace(/\r\n/g, "\n");
    if (flushRemainder) {
      buffer = buffer.replace(/\r/g, "\n");
    } else {
      buffer = buffer.replace(/\r(?!$)/g, "\n");
    }
    let separatorIndex;
    while ((separatorIndex = buffer.indexOf("\n\n")) !== -1) {
      const rawFrame = buffer.slice(0, separatorIndex);
      buffer = buffer.slice(separatorIndex + 2);
      const parsed = parseFrame(rawFrame);
      if (!parsed) continue;
      if (parsed.eventName === "done" || parsed.eventName === "error") {
        terminalReceived = true;
      }
      if (handlers.onEvent) {
        handlers.onEvent(parsed.eventName, parsed.payload);
      }
    }
    if (flushRemainder) {
      // Per SSE spec, discard any trailing bytes lacking a blank-line frame terminator.
      buffer = "";
    }
  }

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) {
        buffer += decoder.decode();
        processFrames(true);
        break;
      }
      buffer += decoder.decode(value, { stream: true });
      processFrames(false);
    }
  } catch (error) {
    if ((signal && signal.aborted) || (error && error.name === "AbortError")) {
      if (handlers.onAborted) handlers.onAborted();
      return;
    }
    if (!terminalReceived && handlers.onUnexpectedEof) {
      handlers.onUnexpectedEof();
      return;
    }
    throw error;
  } finally {
    try {
      reader.releaseLock();
    } catch {
      // Reader already released.
    }
  }

  if (!terminalReceived && !(signal && signal.aborted)) {
    if (handlers.onUnexpectedEof) handlers.onUnexpectedEof();
  }
}
