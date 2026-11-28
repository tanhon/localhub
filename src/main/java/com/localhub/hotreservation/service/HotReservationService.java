package com.localhub.hotreservation.service;

import com.localhub.hotreservation.dto.*;

/** 热点异步申请与本人结果查询 */
public interface HotReservationService {
    HotCommandResponse submit(long sessionId, long userId, long authVersion, HotCommandRequest request);

    HotCommandResponse query(long sessionId, long userId, String requestId);
}
