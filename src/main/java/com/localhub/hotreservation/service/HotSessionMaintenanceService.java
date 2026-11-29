package com.localhub.hotreservation.service;

/** 推进一轮热点场次维护。 */
public interface HotSessionMaintenanceService {
    /** 开关启用后巡检场次状态和本机日志连接。单场次失败留待下一轮处理。 */
    void tick();
}
