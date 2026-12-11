import {
  MAIN_SITE_ORIGIN,
  clearChildren,
  createSvgIcon,
  el,
  formatCountdown,
  formatSessionRange,
  formatShortTimestamp,
  getRemainingSeconds,
  isIntegratedMode,
  renderFormattedText,
  safeActivityUrl,
} from "./dom.js";

const QUICK_PROMPTS = [
  {
    icon: "compass",
    title: "找近期同城活动",
    desc: "帮我查查最近有哪些热门活动场次还有空位？",
    prompt: "帮我看看最近有哪些活动场次还有空位？",
  },
  {
    icon: "book",
    title: "了解预约与取消规则",
    desc: "预约成功后最晚什么时候能取消？候补怎么转正？",
    prompt: "预约成功后最晚什么时候可以取消？名额满了加入候补后怎么转正？",
  },
  {
    icon: "ticket",
    title: "查看我的预约与候补",
    desc: "帮我查一下我当前已经预约和正在候补的活动。",
    prompt: "帮我查一下我当前有哪些有效预约和候补记录？",
  },
  {
    icon: "calendar",
    title: "按兴趣筛选周末场次",
    desc: "想找个周末的运动、音乐或手工体验活动。",
    prompt: "帮我推荐几个周末适合参加的活动，并列出具体场次和余位。",
  },
];

const ACTION_TYPE_LABELS = {
  RESERVE: "预约场次",
  JOIN_WAITLIST: "加入候补",
  CANCEL_RESERVATION: "取消预约",
  CANCEL_WAITLIST: "取消候补",
};

const ACTION_CONFIRM_LABELS = {
  RESERVE: "确认预约",
  JOIN_WAITLIST: "确认候补",
  CANCEL_RESERVATION: "确认取消预约",
  CANCEL_WAITLIST: "确认取消候补",
};

const ACTION_STATUS_META = {
  PENDING: { label: "待你确认", cls: "pending" },
  SUCCEEDED: { label: "已完成", cls: "succeeded" },
  FAILED: { label: "执行失败", cls: "failed" },
  REJECTED: { label: "已取消", cls: "rejected" },
  EXPIRED: { label: "已过期", cls: "expired" },
  EXECUTING: { label: "处理中", cls: "executing" },
  UNKNOWN: { label: "状态待核实", cls: "unknown" },
};

const STAGE_FALLBACK_TEXT = {
  working: "正在理解你的需求…",
  reading: "正在查询活动与平台规则…",
  preparing: "正在为你准备确认卡…",
};

export function renderConversationList(
  container,
  emptyEl,
  items,
  metaState,
  onSelect,
  onOpenMenu = null
) {
  clearChildren(container);
  if (!items || items.length === 0) {
    container.hidden = true;
    emptyEl.hidden = false;
    return;
  }
  container.hidden = false;
  emptyEl.hidden = true;

  for (const conv of items) {
    const convId = conv.conversationId;
    const isActive = metaState.currentConversationId === convId;
    const isStreaming = Boolean(metaState.streamingIds && metaState.streamingIds.has(convId));
    const hasPending = Boolean(metaState.pendingActionIds && metaState.pendingActionIds.has(convId));
    const isUnreadDone = Boolean(
      metaState.unreadCompletedIds && metaState.unreadCompletedIds.has(convId)
    );
    const isMenuOpen = metaState.openMenuConvId === convId;
    const serverTitle = typeof conv.title === "string" ? conv.title.trim() : "";
    const title = metaState.titles.get(convId) || serverTitle || "新对话";

    let badge = null;
    if (isStreaming) {
      badge = el("span", { className: "lh-conv-badge lh-conv-badge--streaming" }, [
        el("span", { className: "lh-pulse-dot", attrs: { "aria-hidden": "true" } }),
        "生成中",
      ]);
    } else if (hasPending) {
      badge = el("span", { className: "lh-conv-badge lh-conv-badge--pending", text: "待确认" });
    } else if (isUnreadDone) {
      badge = el("span", { className: "lh-conv-badge lh-conv-badge--unread" }, [
        el("span", { className: "lh-status-dot", attrs: { "aria-hidden": "true" } }),
        "已完成",
      ]);
    }

    const itemClasses = [
      "lh-conv-item",
      isActive ? "is-active" : "",
      !isActive && isUnreadDone ? "is-unread-done" : "",
      isMenuOpen ? "is-menu-open" : "",
    ]
      .filter(Boolean)
      .join(" ");

    const mainBtn = el(
      "button",
      {
        type: "button",
        className: "lh-conv-item__main",
        attrs: {
          "aria-current": isActive ? "true" : "false",
        },
        on: { click: () => onSelect(convId) },
      },
      [
        el("span", { className: "lh-conv-item__title", text: title }),
        el("span", { className: "lh-conv-item__meta" }, [
          el("span", { text: formatShortTimestamp(conv.updatedAt) }),
          badge,
        ]),
      ]
    );

    const moreBtn = el(
      "button",
      {
        type: "button",
        className: "lh-conv-item__more",
        attrs: {
          "aria-label": `更多操作：${title}`,
          "aria-haspopup": "menu",
          "aria-expanded": isMenuOpen ? "true" : "false",
          title: "更多操作",
        },
        on: {
          click: (event) => {
            event.stopPropagation();
            if (onOpenMenu) onOpenMenu(convId, event.currentTarget);
          },
        },
      },
      [createSvgIcon("more", 15)]
    );

    const row = el(
      "div",
      {
        className: itemClasses,
        attrs: { role: "listitem" },
      },
      [mainBtn, moreBtn]
    );
    container.appendChild(row);
  }
}

export function renderWelcomeCanvas(container, displayName, onPickPrompt) {
  clearChildren(container);
  const safeName = displayName && displayName.trim() ? displayName.trim() : "朋友";

  const cards = QUICK_PROMPTS.map((item) =>
    el(
      "button",
      {
        type: "button",
        className: "lh-quick-card",
        on: { click: () => onPickPrompt(item.prompt) },
      },
      [
        el("span", { className: "lh-quick-card__head" }, [
          createSvgIcon(item.icon, 16, "lh-quick-card__icon"),
          el("span", { text: item.title }),
        ]),
        el("span", { className: "lh-quick-card__desc", text: item.desc }),
      ]
    )
  );

  container.appendChild(
    el("div", { className: "lh-welcome__badge", attrs: { "aria-hidden": "true" } }, [
      createSvgIcon("sparkles", 24),
    ])
  );
  container.appendChild(
    el("h1", {
      className: "lh-welcome__title",
      text: `你好，${safeName}，想找点什么活动？`,
    })
  );
  container.appendChild(
    el("p", {
      className: "lh-welcome__subtitle",
      text: "告诉我你的时间、城市或兴趣，我来帮你筛选活动场次、解答平台规则，并在你确认后完成预约。",
    })
  );
  container.appendChild(el("div", { className: "lh-quick-grid" }, cards));
}

export function renderActivityCards(cards, selectedSessionId, onSelectCard) {
  const grid = el("div", { className: "lh-cards-grid" });

  for (const card of cards) {
    const cap = card.remainingCapacity;
    let badgeText = "余位待核实";
    let badgeClass = "lh-cap-badge--unknown";
    let actionLabel = "预约此场次";

    if (typeof cap === "number") {
      if (cap <= 0) {
        badgeText = "已满 · 可候补";
        badgeClass = "lh-cap-badge--full";
        actionLabel = "加入候补";
      } else if (cap <= 5) {
        badgeText = `仅剩 ${cap} 个名额`;
        badgeClass = "lh-cap-badge--low";
      } else {
        badgeText = `剩余 ${cap} 个名额`;
        badgeClass = "lh-cap-badge--ok";
      }
    }

    const isSelected = selectedSessionId && String(selectedSessionId) === String(card.sessionId);
    const detailUrl = safeActivityUrl(card.activityId);

    const actions = [
      el("button", {
        type: "button",
        className: `lh-btn lh-btn--sm lh-activity-card__pick ${
          isSelected ? "lh-btn--secondary" : "lh-btn--primary"
        }`,
        text: isSelected ? "取消选择" : actionLabel,
        attrs: { "aria-pressed": isSelected ? "true" : "false" },
        on: { click: () => onSelectCard(card) },
      }),
    ];

    if (detailUrl) {
      actions.push(
        el(
          "a",
          {
            className: "lh-activity-card__ext",
            href: detailUrl,
            target: "_blank",
            rel: "noopener noreferrer",
          },
          ["查看详情", createSvgIcon("arrowUpRight", 14)]
        )
      );
    }

    const cardNode = el(
      "article",
      {
        className: `lh-activity-card${isSelected ? " is-selected" : ""}`,
        dataset: { sessionId: card.sessionId },
      },
      [
        el("div", { className: "lh-activity-card__top" }, [
          el("span", { className: `lh-cap-badge ${badgeClass}`, text: badgeText }),
          el("h3", { className: "lh-activity-card__title", text: card.title }),
          el("div", { className: "lh-activity-card__meta" }, [
            el("span", {
              className: "lh-activity-card__time",
              text: formatSessionRange(card.startsAt, card.endsAt),
            }),
            el("span", {
              className: "lh-activity-card__sid",
              text: `场次编号：${card.sessionId}`,
            }),
          ]),
        ]),
        el("div", { className: "lh-activity-card__actions" }, actions),
      ]
    );
    grid.appendChild(cardNode);
  }
  return grid;
}

export function renderCitations(citations, citationKey = "", isOpen = false, onToggle = null) {
  const details = el("details", { className: "lh-citations" });
  if (isOpen) {
    details.open = true;
  }
  if (citationKey && typeof onToggle === "function") {
    details.addEventListener("toggle", () => {
      onToggle(citationKey, details.open);
      if (details.open) {
        details.scrollIntoView({ block: "nearest", behavior: "smooth" });
      }
    });
  }
  const summary = el("summary", { className: "lh-citations__summary" }, [
    el("span", { className: "lh-citations__summary-left" }, [
      createSvgIcon("book", 15),
      el("span", { text: `依据 ${citations.length} 条平台规则` }),
    ]),
    createSvgIcon("chevronDown", 15, "lh-citations__chevron"),
  ]);

  const list = el("ul", { className: "lh-citations__list" });
  for (const item of citations) {
    list.appendChild(
      el("li", { className: "lh-citation-item" }, [
        el("div", { className: "lh-citation-item__head" }, [
          el("span", { className: "lh-citation-item__title", text: item.title || "平台规则" }),
        ]),
        el("p", { className: "lh-citation-item__excerpt", text: item.excerpt || "" }),
      ])
    );
  }

  details.appendChild(summary);
  details.appendChild(list);
  return details;
}

const TRACE_CATEGORY_META = {
  NONE: { label: "正常", tone: "ok" },
  ARG_ERROR: { label: "参数错", tone: "warn" },
  RETRIEVAL_ERROR: { label: "检索错", tone: "warn" },
  BUSINESS_REJECTED: { label: "业务拒绝", tone: "warn" },
  MODEL_ERROR: { label: "模型错", tone: "danger" },
  UPSTREAM_ERROR: { label: "上游错", tone: "danger" },
};

function formatTraceTokens(usage) {
  if (!usage || usage.source !== "provider" || typeof usage.totalTokens !== "number") {
    return "Token 未返回";
  }
  const inp = typeof usage.inputTokens === "number" ? usage.inputTokens : 0;
  const out = typeof usage.outputTokens === "number" ? usage.outputTokens : 0;
  return `${usage.totalTokens} tok (${inp}↑/${out}↓)`;
}

export function renderTracePanel(trace, traceKey = "", isOpen = false, onToggle = null) {
  const details = el("details", { className: "lh-trace" });
  if (isOpen) details.open = true;
  if (traceKey && typeof onToggle === "function") {
    details.addEventListener("toggle", () => onToggle(traceKey, details.open));
  }

  const cat = TRACE_CATEGORY_META[trace.errorCategory] || { label: trace.errorCategory || "未知", tone: "neutral" };
  const tone = trace.degraded && cat.tone === "ok" ? "warn" : cat.tone;
  const badgeText = trace.degraded ? `${cat.label} · 已降级` : cat.label;
  const toolCount = Array.isArray(trace.tools) ? trace.tools.length : 0;

  const summaryMeta = [
    el("span", { className: `lh-trace__badge lh-trace__badge--${tone}`, text: badgeText }),
    el("span", { className: "lh-trace__metric", text: `${trace.totalDurationMs ?? 0} ms` }),
    el("span", { className: "lh-trace__metric", text: formatTraceTokens(trace.tokenUsage) }),
    el("span", { className: "lh-trace__metric", text: `${toolCount} 工具` }),
  ];
  if (trace.selfCorrections > 0) {
    summaryMeta.push(
      el("span", { className: "lh-trace__badge lh-trace__badge--info", text: `自纠错 ×${trace.selfCorrections}` })
    );
  }
  if (trace.modelRetries > 0) {
    summaryMeta.push(
      el("span", { className: "lh-trace__badge lh-trace__badge--warn", text: `重试 ×${trace.modelRetries}` })
    );
  }

  const summary = el("summary", { className: "lh-trace__summary" }, [
    el("span", { className: "lh-trace__summary-left" }, [
      createSvgIcon("activity", 14),
      el("span", { className: "lh-trace__title", text: "执行追踪" }),
      ...summaryMeta,
    ]),
    createSvgIcon("chevronDown", 14, "lh-trace__chevron"),
  ]);

  const body = el("div", { className: "lh-trace__body" });
  const shortReq = typeof trace.requestId === "string" ? trace.requestId.slice(0, 12) : "-";
  const infoRow = el("div", { className: "lh-trace__kv-grid" }, [
    el("div", { className: "lh-trace__kv" }, [
      el("span", { className: "lh-trace__k", text: "Request ID" }),
      el("code", { className: "lh-trace__v", text: shortReq, attrs: { title: trace.requestId || "" } }),
    ]),
    el("div", { className: "lh-trace__kv" }, [
      el("span", { className: "lh-trace__k", text: "终态 / 错误码" }),
      el("code", {
        className: "lh-trace__v",
        text: trace.errorCode ? `${trace.status} (${trace.errorCode})` : String(trace.status || "-"),
      }),
    ]),
    el("div", { className: "lh-trace__kv" }, [
      el("span", { className: "lh-trace__k", text: "模型调用" }),
      el("code", {
        className: "lh-trace__v",
        text: `${trace.modelAttempts ?? 0} 次（重试 ${trace.modelRetries ?? 0} 次）`,
      }),
    ]),
  ]);
  body.appendChild(infoRow);

  if (Array.isArray(trace.nodes) && trace.nodes.length > 0) {
    const nodesWrap = el("div", { className: "lh-trace__section" }, [
      el("div", { className: "lh-trace__label", text: "节点耗时" }),
      el(
        "div",
        { className: "lh-trace__chips" },
        trace.nodes.map((node) =>
          el("span", {
            className: `lh-trace__chip lh-trace__chip--${node.status || "ok"}`,
            text: `${node.name} · ${node.durationMs}ms`,
          })
        )
      ),
    ]);
    body.appendChild(nodesWrap);
  }

  if (Array.isArray(trace.tools) && trace.tools.length > 0) {
    const toolList = el(
      "ul",
      { className: "lh-trace__tools" },
      trace.tools.map((tool) => {
        const argText = tool.sanitizedArgs ? JSON.stringify(tool.sanitizedArgs) : "{}";
        const tags = [
          el("code", { className: "lh-trace__tool-name", text: tool.name || "unknown" }),
          el("span", {
            className: `lh-trace__badge lh-trace__badge--${tool.status === "success" ? "ok" : "danger"}`,
            text: tool.status === "success" ? "成功" : tool.errorCode || "失败",
          }),
          el("span", { className: "lh-trace__metric", text: `${tool.durationMs ?? 0} ms` }),
        ];
        if (tool.isRetry) {
          tags.push(el("span", { className: "lh-trace__badge lh-trace__badge--info", text: "纠错重试" }));
        }
        return el("li", { className: "lh-trace__tool-item" }, [
          el("div", { className: "lh-trace__tool-head" }, tags),
          el("code", { className: "lh-trace__tool-args", text: argText }),
        ]);
      })
    );
    body.appendChild(
      el("div", { className: "lh-trace__section" }, [
        el("div", { className: "lh-trace__label", text: "工具调用（已脱敏）" }),
        toolList,
      ])
    );
  }

  if (Array.isArray(trace.citationIds) && trace.citationIds.length > 0) {
    body.appendChild(
      el("div", { className: "lh-trace__section" }, [
        el("div", { className: "lh-trace__label", text: "命中规则引用 ID" }),
        el(
          "div",
          { className: "lh-trace__chips" },
          trace.citationIds.map((cid) => el("code", { className: "lh-trace__chip", text: cid }))
        ),
      ])
    );
  }

  details.appendChild(summary);
  details.appendChild(body);
  return details;
}

export function renderConfirmationCard(cardState, handlers) {
  const status = cardState.status || "PENDING";
  const meta = ACTION_STATUS_META[status] || ACTION_STATUS_META.UNKNOWN;
  const typeLabel = ACTION_TYPE_LABELS[cardState.actionType] || cardState.actionType || "待确认操作";
  const remaining = status === "PENDING" ? getRemainingSeconds(cardState.expiresAt) : 0;
  const locallyExpired = status === "PENDING" && remaining <= 0;

  const headerChildren = [
    el("div", { className: "lh-confirm-card__badges" }, [
      el("span", { className: "lh-action-type-tag", text: typeLabel }),
      el("span", {
        className: `lh-action-status-badge lh-action-status-badge--${meta.cls}`,
        text: locallyExpired ? "倒计时已结束 · 校验中" : meta.label,
      }),
    ]),
  ];

  if (status === "PENDING") {
    headerChildren.push(
      el(
        "span",
        {
          className: "lh-countdown",
          dataset: {
            countdownActionId: cardState.actionId,
            expiresAt: cardState.expiresAt || "",
          },
        },
        [
          createSvgIcon("clock", 14),
          el("span", {
            className: "lh-countdown__value",
            text: `剩余 ${formatCountdown(remaining)}`,
          }),
        ]
      )
    );
  }

  const detailLines = [];
  if (cardState.venueName) {
    detailLines.push(el("div", { text: `场馆：${cardState.venueName}` }));
  }
  if (cardState.startsAt) {
    detailLines.push(
      el("div", {
        className: "tabular-nums",
        text: `场次时间：${formatSessionRange(cardState.startsAt, cardState.endsAt)}`,
      })
    );
  }

  const bodyNodes = [
    el("div", { className: "lh-confirm-card__header" }, headerChildren),
    el("h3", {
      className: "lh-confirm-card__title",
      text: cardState.activityTitle || "活动操作确认",
    }),
    detailLines.length > 0 ? el("div", { className: "lh-confirm-card__details" }, detailLines) : null,
    cardState.summary ? el("p", { className: "lh-confirm-card__summary", text: cardState.summary }) : null,
    el("div", {
      className: "lh-confirm-card__id",
      text: `操作编号：${cardState.actionId}`,
    }),
  ];

  if (cardState.networkError) {
    bodyNodes.push(
      el("div", { className: "lh-confirm-card__recovery", attrs: { role: "alert" } }, [
        el("span", { text: cardState.networkError }),
        el("button", {
          type: "button",
          className: "lh-btn lh-btn--secondary lh-btn--sm",
          text: cardState.refreshing ? "正在查询…" : "查询实际结果",
          disabled: Boolean(cardState.refreshing),
          on: { click: () => handlers.onRefresh(cardState.actionId) },
        }),
      ])
    );
  }

  if (status === "PENDING") {
    const confirmLabel = ACTION_CONFIRM_LABELS[cardState.actionType] || "确认操作";
    const disabled = Boolean(cardState.busy) || locallyExpired;
    const footerButtons = [
      el("button", {
        type: "button",
        className: `lh-btn lh-btn--primary lh-btn--sm${cardState.busy ? " is-loading" : ""}`,
        text: cardState.busy === "confirm" ? "正在提交确认…" : confirmLabel,
        disabled,
        attrs: { "aria-busy": cardState.busy === "confirm" ? "true" : "false" },
        on: { click: () => handlers.onConfirm(cardState.actionId) },
      }),
      el("button", {
        type: "button",
        className: `lh-btn lh-btn--secondary lh-btn--sm${cardState.busy ? " is-loading" : ""}`,
        text: cardState.busy === "reject" ? "正在取消…" : "取消 / 拒绝本次操作",
        disabled,
        attrs: { "aria-busy": cardState.busy === "reject" ? "true" : "false" },
        on: { click: () => handlers.onReject(cardState.actionId) },
      }),
    ];
    if (locallyExpired) {
      footerButtons.push(
        el(
          "button",
          {
            type: "button",
            className: "lh-btn lh-btn--secondary lh-btn--sm",
            disabled: Boolean(cardState.refreshing),
            on: { click: () => handlers.onRefresh(cardState.actionId) },
          },
          [createSvgIcon("refresh", 14), cardState.refreshing ? "正在校验…" : "刷新状态"]
        )
      );
    }
    bodyNodes.push(el("div", { className: "lh-confirm-card__footer" }, footerButtons));
  } else if (status === "SUCCEEDED") {
    const successHeadline =
      cardState.actionType === "CANCEL_RESERVATION"
        ? "预约已成功取消，名额已释放。"
        : cardState.actionType === "CANCEL_WAITLIST"
          ? "候补排队已成功取消。"
          : cardState.actionType === "JOIN_WAITLIST"
            ? "已成功加入候补队列。"
            : "预约已成功完成。";
    const resultParts = [el("strong", { text: successHeadline })];
    const res = cardState.result || {};
    if (res.reservationOrderId) {
      resultParts.push(
        el("div", {
          className: "mono",
          text: `预约单号：${res.reservationOrderId}`,
        })
      );
    }
    if (res.waitlistEntryId) {
      resultParts.push(
        el("div", {
          className: "mono",
          text: `候补单号：${res.waitlistEntryId}`,
        })
      );
    }
    resultParts.push(
      el(
        "div",
        {},
        el(
          "a",
          {
            href: isIntegratedMode() ? "/me" : `${MAIN_SITE_ORIGIN}/me`,
            target: "_blank",
            rel: "noopener noreferrer",
          },
          ["前往「我的预约」查看", createSvgIcon("arrowUpRight", 14)]
        )
      )
    );
    bodyNodes.push(el("div", { className: "lh-confirm-card__outcome lh-confirm-card__outcome--success" }, resultParts));
  } else if (status === "FAILED") {
    const errMsg =
      (cardState.error && cardState.error.message) || "操作执行失败，请检查活动名额或规则后重试。";
    bodyNodes.push(
      el("div", {
        className: "lh-confirm-card__outcome lh-confirm-card__outcome--danger",
        text: errMsg,
      })
    );
  } else if (status === "REJECTED") {
    bodyNodes.push(
      el("div", {
        className: "lh-confirm-card__outcome lh-confirm-card__outcome--neutral",
        text: "你已放弃本次操作，未对预约或候补做任何变更。",
      })
    );
  } else if (status === "EXPIRED") {
    bodyNodes.push(
      el("div", {
        className: "lh-confirm-card__outcome lh-confirm-card__outcome--neutral",
        text: "确认卡已超过有效确认时间，如需办理请重新向助手发起。",
      })
    );
  } else {
    const isExecuting = status === "EXECUTING";
    const actionPending = Boolean(cardState.busy || cardState.refreshing);
    bodyNodes.push(
      el("div", { className: "lh-confirm-card__outcome lh-confirm-card__outcome--warning" }, [
        el("span", {
          text: isExecuting
            ? "正在为你处理，系统会自动刷新结果，也可点击刷新查看最新状态。"
            : "当前结果暂未明确，可点击「刷新状态」核实，或点击「重试确认」继续提交原申请。",
        }),
      ])
    );
    const footerButtons = [];
    if (!isExecuting) {
      footerButtons.push(
        el("button", {
          type: "button",
          className: `lh-btn lh-btn--primary lh-btn--sm${cardState.busy === "confirm" ? " is-loading" : ""}`,
          text: cardState.busy === "confirm" ? "正在重试确认…" : "重试确认",
          disabled: actionPending,
          attrs: { "aria-busy": cardState.busy === "confirm" ? "true" : "false" },
          on: { click: () => handlers.onConfirm(cardState.actionId) },
        })
      );
    }
    footerButtons.push(
      el(
        "button",
        {
          type: "button",
          className: "lh-btn lh-btn--secondary lh-btn--sm",
          disabled: actionPending,
          on: { click: () => handlers.onRefresh(cardState.actionId) },
        },
        [createSvgIcon("refresh", 14), cardState.refreshing ? "正在刷新…" : "刷新状态"]
      )
    );
    bodyNodes.push(el("div", { className: "lh-confirm-card__footer" }, footerButtons));
  }

  return el(
    "section",
    {
      className: `lh-confirm-card lh-confirm-card--${meta.cls}`,
      dataset: { actionId: cardState.actionId },
      attrs: { "aria-label": `${typeLabel}确认卡` },
    },
    bodyNodes
  );
}

function formatCardPendingHintText(card) {
  if (!card) return "";
  const typeLabel = ACTION_TYPE_LABELS[card.actionType] || "操作";
  return `${typeLabel}确认卡已就绪，回复完成后立即展示`;
}

function getTurnConfirmationCards(turn, resolveAction) {
  const rawList = Array.isArray(turn.confirmationCards)
    ? turn.confirmationCards
    : turn.confirmationCard
      ? [turn.confirmationCard]
      : [];
  const resolved = [];
  const seen = new Set();
  for (const card of rawList) {
    if (!card || !card.actionId || seen.has(card.actionId)) continue;
    seen.add(card.actionId);
    resolved.push(resolveAction(card.actionId) || card);
  }
  return resolved;
}

export function renderMessageTurn(turn, context) {
  const anchorDataset = turn.turnAnchor ? { turnAnchor: turn.turnAnchor } : {};

  if (turn.role === "user") {
    return el("div", { className: "lh-msg lh-msg--user", dataset: anchorDataset }, [
      el("div", { className: "lh-msg__bubble", text: turn.content }),
    ]);
  }

  const headChildren = [
    el("span", { className: "lh-ai-avatar", attrs: { "aria-hidden": "true" } }, [
      createSvgIcon("sparkles", 17),
    ]),
    el("span", { className: "lh-ai-name", text: "LocalHub AI" }),
  ];

  const resolvedCards = getTurnConfirmationCards(turn, context.resolveAction);
  const primaryCard = resolvedCards.length > 0 ? resolvedCards[resolvedCards.length - 1] : null;
  const hasPendingCard = resolvedCards.some((c) => c.status === "PENDING");

  if (!turn.streaming && !turn.stoppedByUser && !turn.errorMessage && turn.completedBadge) {
    if (hasPendingCard) {
      headChildren.push(
        el("span", { className: "lh-turn-badge lh-turn-badge--pending", text: "回复完成 · 待确认" })
      );
    } else {
      headChildren.push(
        el("span", { className: "lh-turn-badge lh-turn-badge--done" }, [
          createSvgIcon("check", 12),
          "已完成",
        ])
      );
    }
  }

  const head = el("div", { className: "lh-assistant-head" }, headChildren);

  const bodyNodes = [];

  if (turn.streaming) {
    const stageClass = turn.statusStage === "preparing" ? " lh-status-pill--preparing" : "";
    const statusLabel = turn.statusText || STAGE_FALLBACK_TEXT[turn.statusStage] || "正在处理…";
    bodyNodes.push(
      el(
        "div",
        {
          className: `lh-status-pill${stageClass}`,
          dataset: turn.isLiveStream ? { liveStatus: "true" } : undefined,
          attrs: { "aria-live": "polite" },
        },
        [
          el("span", { className: "lh-pulse-dot", attrs: { "aria-hidden": "true" } }),
          el("span", { className: "lh-status-pill__text", text: statusLabel }),
        ]
      )
    );
  } else if (turn.stoppedByUser) {
    bodyNodes.push(
      el("div", { className: "lh-status-pill lh-status-pill--stopped", text: "已停止生成" })
    );
  }

  if (turn.isLiveStream) {
    const proseHost = el("div", { className: "lh-live-prose", dataset: { liveProse: "true" } });
    if (turn.content && turn.content.trim()) {
      proseHost.appendChild(renderFormattedText(turn.content));
    }
    bodyNodes.push(proseHost);
  } else if (turn.content && turn.content.trim()) {
    bodyNodes.push(renderFormattedText(turn.content));
  } else if (turn.stoppedByUser) {
    bodyNodes.push(
      el("p", {
        className: "lh-prose",
        text: "本次回复在输出完成前已停止，你可以直接继续追问或重新发送。",
      })
    );
  }

  if (turn.activityCards && turn.activityCards.length > 0) {
    bodyNodes.push(
      renderActivityCards(turn.activityCards, context.selectedSessionId, context.onSelectCard)
    );
  }

  if (turn.citations && turn.citations.length > 0) {
    const cKey = turn.turnKey || "";
    const isOpen = Boolean(cKey && context.openCitations && context.openCitations.has(cKey));
    bodyNodes.push(renderCitations(turn.citations, cKey, isOpen, context.onToggleCitations));
  }

  if (turn.streaming) {
    const hintNode = el(
      "div",
      {
        className: "lh-card-pending-hint",
        dataset: turn.isLiveStream ? { liveCardHint: "true" } : undefined,
        attrs: { "aria-live": "polite" },
      },
      [
        el("span", { className: "lh-card-pending-hint__dot", attrs: { "aria-hidden": "true" } }),
        el("span", {
          className: "lh-card-pending-hint__text",
          text: formatCardPendingHintText(primaryCard),
        }),
      ]
    );
    hintNode.hidden = !primaryCard;
    bodyNodes.push(hintNode);
  } else if (resolvedCards.length > 0) {
    const revealIds = turn.revealActionIds instanceof Set ? turn.revealActionIds : null;
    for (const card of resolvedCards) {
      const cardEl = renderConfirmationCard(card, context.actionHandlers);
      if (turn.revealCard || (revealIds && revealIds.has(card.actionId))) {
        cardEl.classList.add("lh-confirm-card--reveal");
      }
      bodyNodes.push(cardEl);
    }
  }

  if (turn.errorMessage) {
    bodyNodes.push(
      el("div", {
        className: "lh-stream-error",
        attrs: { role: "alert" },
        text: turn.errorMessage,
      })
    );
  }

  if (!turn.streaming && turn.trace) {
    const tKey = turn.trace.requestId || turn.turnKey || "";
    const isTraceOpen = Boolean(tKey && context.openTraces && context.openTraces.has(tKey));
    bodyNodes.push(renderTracePanel(turn.trace, tKey, isTraceOpen, context.onToggleTrace));
  }

  const msgDataset = { ...anchorDataset };
  if (turn.isLiveStream) {
    msgDataset.liveTurn = "true";
  }

  return el(
    "div",
    {
      className: "lh-msg lh-msg--assistant",
      dataset: Object.keys(msgDataset).length > 0 ? msgDataset : undefined,
    },
    [head, el("div", { className: "lh-assistant-body" }, bodyNodes)]
  );
}

export function renderTurnMinimap(container, items, activeAnchor, onJump) {
  if (!container) return;
  clearChildren(container);
  if (!items || items.length < 2) {
    container.hidden = true;
    return;
  }
  container.hidden = false;

  const track = el("div", { className: "lh-turn-minimap__track", attrs: { role: "list" } });

  items.forEach((item, idx) => {
    const isActive = activeAnchor ? item.anchorId === activeAnchor : idx === items.length - 1;
    const dotClasses = [
      "lh-minimap-dot",
      isActive ? "is-active" : "",
      item.isPending ? "is-pending" : "",
      !item.isPending && item.hasCard ? "has-card" : "",
      item.isStreaming ? "is-streaming" : "",
    ]
      .filter(Boolean)
      .join(" ");

    let statusTag = null;
    if (item.isStreaming) {
      statusTag = el("span", { className: "lh-minimap-dot__tag lh-minimap-dot__tag--streaming", text: "生成中" });
    } else if (item.isPending) {
      statusTag = el("span", { className: "lh-minimap-dot__tag lh-minimap-dot__tag--pending", text: "待确认" });
    } else if (item.hasCard) {
      statusTag = el("span", { className: "lh-minimap-dot__tag lh-minimap-dot__tag--card", text: "含操作卡" });
    }

    const shortLabel = item.label || `第 ${idx + 1} 轮对话`;
    const ariaSuffix = item.isPending ? "（含待确认卡片）" : item.hasCard ? "（含操作卡片）" : "";

    const btn = el(
      "button",
      {
        type: "button",
        className: dotClasses,
        dataset: { jumpAnchor: item.anchorId },
        attrs: {
          role: "listitem",
          "aria-label": `跳转到第 ${idx + 1} 轮：${shortLabel}${ariaSuffix}`,
          "aria-current": isActive ? "true" : "false",
        },
        on: { click: () => onJump(item.anchorId) },
      },
      [
        el("span", { className: "lh-minimap-dot__pip", attrs: { "aria-hidden": "true" } }),
        el("span", { className: "lh-minimap-dot__tip", attrs: { "aria-hidden": "true" } }, [
          el("span", { className: "lh-minimap-dot__num", text: `#${idx + 1}` }),
          el("span", { className: "lh-minimap-dot__text", text: shortLabel }),
          statusTag,
        ]),
      ]
    );
    track.appendChild(btn);
  });

  container.appendChild(track);
}

export function updateLiveTurnDom(messageListEl, run) {
  const liveTurn = messageListEl.querySelector('[data-live-turn="true"]');
  if (!liveTurn) return false;

  const statusEl = liveTurn.querySelector('[data-live-status="true"]');
  if (statusEl) {
    statusEl.classList.toggle("lh-status-pill--preparing", run.statusStage === "preparing");
    const textEl = statusEl.querySelector(".lh-status-pill__text");
    if (textEl) {
      textEl.textContent = run.statusText || STAGE_FALLBACK_TEXT[run.statusStage] || "正在处理…";
    }
  }

  const proseHost = liveTurn.querySelector('[data-live-prose="true"]');
  if (proseHost) {
    clearChildren(proseHost);
    if (run.text && run.text.trim()) {
      proseHost.appendChild(renderFormattedText(run.text));
    }
  }

  const cardHintEl = liveTurn.querySelector('[data-live-card-hint="true"]');
  if (cardHintEl) {
    cardHintEl.hidden = !run.confirmationCard;
    const hintTextEl = cardHintEl.querySelector(".lh-card-pending-hint__text");
    if (hintTextEl) {
      hintTextEl.textContent = formatCardPendingHintText(run.confirmationCard);
    }
  }
  return true;
}
