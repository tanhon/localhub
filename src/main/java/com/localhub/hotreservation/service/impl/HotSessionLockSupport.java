package com.localhub.hotreservation.service.impl;

import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;

/** 统一管理侧的事务隔离和活动、场次排他锁顺序，控制行由各操作按需加锁。 */
@Component
class HotSessionLockSupport {
    private final ActivityMapper activities;
    private final ActivitySessionMapper sessions;
    private final Clock clock;
    private final TransactionTemplate transaction;

    HotSessionLockSupport(ActivityMapper activities, ActivitySessionMapper sessions,
                          Clock clock, PlatformTransactionManager manager) {
        this.activities = activities;
        this.sessions = sessions;
        this.clock = clock;
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 供管理侧操作使用的 READ_COMMITTED 事务模板。调用方决定控制行锁与事务范围。 */
    TransactionTemplate transaction() {
        return transaction;
    }

    /** 在当前事务里定位活动并依次加活动、场次排他锁。找不到场次时报告不存在。 */
    ActivitySession lock(long id) {
        Long activity = sessions.selectActivityIdBySessionId(id);
        if (activity == null) throw new BusinessException(ErrorCode.NOT_FOUND, "热点场次不存在");
        return lock(id, activity);
    }

    /** 断开旧连接时，场次仍存在才加排他锁；已删除的场次仍可继续检查并断开本机客户端连接。 */
    void lockIfPresent(long id) {
        Long activity = sessions.selectActivityIdBySessionId(id);
        if (activity != null) lock(id, activity);
    }

    /** 活动先加排他锁，随后锁定场次记录，与常规预约写入保持一致的顺序。 */
    private ActivitySession lock(long id, long activity) {
        activities.selectByIdForUpdate(activity);
        ActivitySession session = sessions.selectBySessionIdForUpdate(id);
        if (session == null) throw new BusinessException(ErrorCode.NOT_FOUND, "热点场次不存在");
        return session;
    }

    /** 按应用时钟的时区将场次本地时间转为 Unix 毫秒，供 Redis 窗口和退役判断使用。 */
    long millis(LocalDateTime time) {
        return time.atZone(clock.getZone()).toInstant().toEpochMilli();
    }
}
