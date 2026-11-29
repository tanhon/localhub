package com.localhub.hotreservation.service;

import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.dto.HotCommandResponse;

/** 热点异步申请与本人结果查询。 */
public interface HotReservationService {
    /**
     * 按会话身份和申请号登记异步命令，已有终态直接返回。
     * ACCEPTED 表示日志确认，UNKNOWN 表示发布结果待查证，客户端继续使用原申请号。
     */
    HotCommandResponse submit(long sessionId, long userId, long authVersion, HotCommandRequest request);

    /** 优先查询本人持久结果，其次读取 Redis 临时状态。命中他人申请时报告不存在。 */
    HotCommandResponse query(long sessionId, long userId, String requestId);
}
