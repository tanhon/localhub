package com.localhub.agentaction.service;

import com.localhub.agentaction.dto.AgentActionResponse;
import com.localhub.agentaction.dto.PrepareAgentActionRequest;

/** 管理用户的 Agent 操作账本 */
public interface AgentActionService {
    /** 预检业务条件并幂等保存待确认操作 */
    AgentActionResponse prepare(long userId, PrepareAgentActionRequest request);

    /** 只读查询本人操作，并按当前时间计算展示状态 */
    AgentActionResponse get(long userId, String actionId);

    /** 确认本人待确认的普通预约或申请候补操作，并返回执行结果快照 */
    AgentActionResponse confirm(long userId, String actionId, String authVersion);

    /** 拒绝本人待确认操作，提交过期状态后向调用方报告冲突 */
    AgentActionResponse reject(long userId, String actionId);
}
