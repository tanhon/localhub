package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.dto.HotCommandRequest;

/** 原子登记用户申请、预占容量并查询暂存命令。 */
public interface HotAdmissionCache {
    /**
     * 校验预期代次，优先复用原申请号。仅在允许新登记且 Redis 准入开放时新增申请，并设置首次发送独占期（防止维护任务立即重复发送）。
     * 缓存未就绪或处理中申请已满时抛出服务不可用异常，其他拒绝原因以业务冲突返回。
     */
    Admission admit(long sessionId, long userId, long authVersion, HotCommandRequest request,
                    boolean allowNew, long expectedGeneration);

    /** 查找尚未结算的原命令。申请缺失或已经结算时返回 null。 */
    HotCommand command(long sessionId, String requestId);

    /** 检查 Redis 是否仍保存该申请的发布确认标记。 */
    boolean accepted(long sessionId, String requestId);

    /** 新登记或已有的申请带命令。已结算或代次变化时，由调用方重新查证。 */
    record Admission(AdmissionStatus status, HotCommand command) {}

    /** 准入脚本返回的登记或重查分支。 */
    enum AdmissionStatus {
        /** 原子登记成功，由提交方进行首次发布。 */
        NEW,
        /** 已有原命令，继续使用原申请号并查询确认状态。 */
        EXISTING,
        /** 原申请已结算，重新查证 MySQL 终态。 */
        SETTLED,
        /** Redis 代次与读取的控制行不同，调用方重读状态和结果。 */
        GENERATION_CHANGED
    }
}
