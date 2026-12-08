const SVG_NS = "http://www.w3.org/2000/svg";
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export const MAIN_SITE_ORIGIN = "http://127.0.0.1:5173";

export function isIntegratedMode() {
  return typeof window !== "undefined" && window.location.pathname.startsWith("/assistant");
}

const ICON_PATHS = {
  sparkles:
    "M9 3l1.8 5.2L16 10l-5.2 1.8L9 17l-1.8-5.2L2 10l5.2-1.8L9 3Zm10 9 1 2.5 2.5 1-2.5 1L19 19l-1-2.5-2.5-1 2.5-1 1-2.5ZM19 3v4m-2-2h4",
  calendar:
    "M8 3v4m8-4v4M4 10h16M6 5h12a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2Z",
  clock: "M12 7v5l3 2M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Z",
  book: "M4 5.5A2.5 2.5 0 0 1 6.5 3H20v17H6.5A2.5 2.5 0 0 0 4 22V5.5Zm0 0V19m4-11h7m-7 4h5",
  ticket:
    "M3 9V7a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v2a2 2 0 0 0 0 6v2a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-2a2 2 0 0 0 0-6ZM13 5v2m0 4v2m0 4v2",
  compass:
    "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18Zm3.6-12.6-2.2 5.4-5.4 2.2 2.2-5.4 5.4-2.2Z",
  chevronDown: "m6 9 6 6 6-6",
  arrowUpRight: "M7 17 17 7M9 7h8v8",
  eye: "M2 12s3.8-6 10-6 10 6 10 6-3.8 6-10 6-10-6-10-6Zm10 3a3 3 0 1 0 0-6 3 3 0 0 0 0 6Z",
  eyeOff:
    "M3 3l18 18M10.6 10.6a2 2 0 0 0 2.8 2.8M9.9 5.1A10.4 10.4 0 0 1 12 5c6.2 0 10 7 10 7a17 17 0 0 1-3.2 4.1M6.6 6.6A17.4 17.4 0 0 0 2 12s3.8 7 10 7a10.4 10.4 0 0 0 5.4-1.5",
  refresh:
    "M20 11a8 8 0 0 0-14.9-3M4 4v4h4M4 13a8 8 0 0 0 14.9 3M20 20v-4h-4",
  check: "m5 12 4 4L19 6",
  more: "M6 12a1 1 0 1 1 0-.01ZM12 12a1 1 0 1 1 0-.01ZM18 12a1 1 0 1 1 0-.01Z",
  trash:
    "M3 6h18M8 6V4a1 1 0 0 1 1-1h6a1 1 0 0 1 1 1v2m2 0v13a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V6h12ZM10 11v6M14 11v6",
  activity: "M22 12h-4l-3 9L9 3l-3 9H2",
};

export function isValidUuid(value) {
  return typeof value === "string" && UUID_PATTERN.test(value.trim());
}

export function clearChildren(node) {
  while (node.firstChild) {
    node.removeChild(node.firstChild);
  }
}

export function el(tag, options = {}, children = []) {
  const node = document.createElement(tag);
  if (options.className) node.className = options.className;
  if (options.text !== undefined) node.textContent = String(options.text);
  if (options.type) node.type = options.type;
  if (options.id) node.id = options.id;
  if (options.href) node.href = options.href;
  if (options.target) node.target = options.target;
  if (options.rel) node.rel = options.rel;
  if (options.disabled !== undefined) node.disabled = Boolean(options.disabled);
  if (options.attrs) {
    for (const [key, val] of Object.entries(options.attrs)) {
      if (val !== undefined && val !== null) {
        node.setAttribute(key, String(val));
      }
    }
  }
  if (options.dataset) {
    for (const [key, val] of Object.entries(options.dataset)) {
      if (val !== undefined && val !== null) {
        node.dataset[key] = String(val);
      }
    }
  }
  if (options.on) {
    for (const [evt, handler] of Object.entries(options.on)) {
      node.addEventListener(evt, handler);
    }
  }
  const items = Array.isArray(children) ? children : [children];
  for (const child of items) {
    if (child === null || child === undefined || child === false) continue;
    if (typeof child === "string") {
      node.appendChild(document.createTextNode(child));
    } else {
      node.appendChild(child);
    }
  }
  return node;
}

export function createSvgIcon(name, size = 18, className = "") {
  const svg = document.createElementNS(SVG_NS, "svg");
  svg.setAttribute("width", String(size));
  svg.setAttribute("height", String(size));
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("fill", "none");
  svg.setAttribute("stroke", "currentColor");
  svg.setAttribute("stroke-width", "2");
  svg.setAttribute("stroke-linecap", "round");
  svg.setAttribute("stroke-linejoin", "round");
  svg.setAttribute("aria-hidden", "true");
  svg.setAttribute("focusable", "false");
  if (className) svg.setAttribute("class", className);

  const path = document.createElementNS(SVG_NS, "path");
  path.setAttribute("d", ICON_PATHS[name] || ICON_PATHS.sparkles);
  svg.appendChild(path);
  return svg;
}

export function safeActivityUrl(activityId) {
  if (activityId === null || activityId === undefined) return null;
  const raw = String(activityId).trim();
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(raw)) return null;
  const base = isIntegratedMode() ? "" : MAIN_SITE_ORIGIN;
  return `${base}/activities/${encodeURIComponent(raw)}`;
}

function appendInlineFormatted(parent, text) {
  const pattern = /(\*\*[^*\n]+?\*\*|`[^`\n]+?`)/g;
  let lastIndex = 0;
  let match;
  while ((match = pattern.exec(text)) !== null) {
    if (match.index > lastIndex) {
      parent.appendChild(document.createTextNode(text.slice(lastIndex, match.index)));
    }
    const seg = match[0];
    if (seg.startsWith("**") && seg.endsWith("**")) {
      parent.appendChild(el("strong", { text: seg.slice(2, -2) }));
    } else if (seg.startsWith("`") && seg.endsWith("`")) {
      parent.appendChild(el("code", { text: seg.slice(1, -1) }));
    } else {
      parent.appendChild(document.createTextNode(seg));
    }
    lastIndex = pattern.lastIndex;
  }
  if (lastIndex < text.length) {
    parent.appendChild(document.createTextNode(text.slice(lastIndex)));
  }
}

export function renderFormattedText(text) {
  const container = el("div", { className: "lh-prose" });
  const normalized = String(text || "").replace(/\r\n/g, "\n").trim();
  if (!normalized) return container;

  const lines = normalized.split("\n");
  let listNode = null;
  let listTag = null;
  let lastOlItem = null;
  let subUl = null;
  let hadBlankLine = false;
  let paraLines = [];

  function flushParagraph() {
    if (paraLines.length === 0) return;
    const p = el("p");
    paraLines.forEach((line, idx) => {
      if (idx > 0) p.appendChild(document.createElement("br"));
      appendInlineFormatted(p, line);
    });
    container.appendChild(p);
    paraLines = [];
  }

  function flushList() {
    if (listNode) {
      container.appendChild(listNode);
      listNode = null;
      listTag = null;
      lastOlItem = null;
      subUl = null;
    }
  }

  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed) {
      flushParagraph();
      if (listTag === "ul") {
        flushList();
      } else {
        subUl = null;
      }
      hadBlankLine = true;
      continue;
    }

    const indentedUlMatch = line.match(/^(?: {2,}|\t)[-*•]\s+(.+)$/);
    if (indentedUlMatch && listTag === "ol" && lastOlItem) {
      flushParagraph();
      if (!subUl) {
        subUl = document.createElement("ul");
        subUl.className = "lh-prose__sublist";
        lastOlItem.appendChild(subUl);
      }
      const subLi = document.createElement("li");
      appendInlineFormatted(subLi, indentedUlMatch[1].trim());
      subUl.appendChild(subLi);
      hadBlankLine = false;
      continue;
    }

    const olMatch = trimmed.match(/^(\d+)[.)、]\s+(.+)$/);
    if (olMatch) {
      flushParagraph();
      const num = Number.parseInt(olMatch[1], 10);
      const shouldStartNewOl =
        !listNode ||
        listTag !== "ol" ||
        (hadBlankLine && num === 1 && listNode.children.length > 0);
      if (shouldStartNewOl) {
        flushList();
        listNode = document.createElement("ol");
        if (Number.isFinite(num) && num >= 0) {
          listNode.start = num;
        }
        listTag = "ol";
      }
      const li = document.createElement("li");
      if (Number.isFinite(num) && num >= 0) {
        li.value = num;
      }
      appendInlineFormatted(li, olMatch[2]);
      listNode.appendChild(li);
      lastOlItem = li;
      subUl = null;
      hadBlankLine = false;
      continue;
    }

    const ulMatch = trimmed.match(/^[-*•]\s+(.+)$/);
    if (ulMatch) {
      flushParagraph();
      if (!hadBlankLine && listTag === "ol" && lastOlItem) {
        if (!subUl) {
          subUl = document.createElement("ul");
          subUl.className = "lh-prose__sublist";
          lastOlItem.appendChild(subUl);
        }
        const subLi = document.createElement("li");
        appendInlineFormatted(subLi, ulMatch[1]);
        subUl.appendChild(subLi);
        continue;
      }
      if (!listNode || listTag !== "ul") {
        flushList();
        listNode = document.createElement("ul");
        listTag = "ul";
      }
      const li = document.createElement("li");
      appendInlineFormatted(li, ulMatch[1]);
      listNode.appendChild(li);
      hadBlankLine = false;
      continue;
    }

    flushList();
    hadBlankLine = false;
    paraLines.push(trimmed);
  }

  flushParagraph();
  flushList();
  return container;
}

function pad2(n) {
  return String(n).padStart(2, "0");
}

function parseDateSafe(iso) {
  if (!iso || typeof iso !== "string") return null;
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? null : date;
}

export function formatSessionRange(startsAt, endsAt) {
  const start = parseDateSafe(startsAt);
  const end = parseDateSafe(endsAt);
  if (!start) return startsAt || "时间待定";
  const month = pad2(start.getMonth() + 1);
  const day = pad2(start.getDate());
  const startHm = `${pad2(start.getHours())}:${pad2(start.getMinutes())}`;
  if (!end) return `${start.getFullYear()}-${month}-${day} ${startHm}`;
  const sameDay =
    start.getFullYear() === end.getFullYear() &&
    start.getMonth() === end.getMonth() &&
    start.getDate() === end.getDate();
  const endHm = `${pad2(end.getHours())}:${pad2(end.getMinutes())}`;
  if (sameDay) {
    return `${month}/${day} ${startHm} - ${endHm}`;
  }
  return `${month}/${day} ${startHm} - ${pad2(end.getMonth() + 1)}/${pad2(end.getDate())} ${endHm}`;
}

export function formatShortTimestamp(iso) {
  const d = parseDateSafe(iso);
  if (!d) return "";
  const now = new Date();
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate();
  if (sameDay) {
    return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }
  return `${pad2(d.getMonth() + 1)}/${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

export function getRemainingSeconds(expiresAt) {
  const exp = parseDateSafe(expiresAt);
  if (!exp) return 0;
  return Math.max(0, Math.ceil((exp.getTime() - Date.now()) / 1000));
}

export function formatCountdown(seconds) {
  const safe = Math.max(0, Math.floor(seconds));
  const mins = Math.floor(safe / 60);
  const secs = safe % 60;
  return `${pad2(mins)}:${pad2(secs)}`;
}
