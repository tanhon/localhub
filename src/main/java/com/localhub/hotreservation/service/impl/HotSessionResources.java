package com.localhub.hotreservation.service.impl;

import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.HotCommandLog;
import com.localhub.hotreservation.service.HotSessionStateCache;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

import static com.localhub.hotreservation.domain.HotSessionPhase.*;

/** 管理本机日志接入与跨实例退役。锁内注销旧客户端，锁外关闭被注销的对象。 */
@Component
class HotSessionResources {
    private final HotReservationMapper mapper;
    private final HotSessionStateCache stateCache;
    private final HotCommandLog commandLog;
    private final HotSessionLockSupport locks;

    HotSessionResources(HotReservationMapper mapper, HotSessionStateCache stateCache,
                        HotCommandLog commandLog, HotSessionLockSupport locks) {
        this.mapper = mapper;
        this.stateCache = stateCache;
        this.commandLog = commandLog;
        this.locks = locks;
    }

    /** 在管理侧事务内复查控制行，确认失效后注销本机客户端注册；事务结束后只关闭本次注销的客户端。 */
    void detachInactive(long id) {
        Runnable detached = locks.transaction().execute(status -> {
            locks.lockIfPresent(id);
            HotState current = mapper.selectState(id);
            if (current == null || current.phase() == DISABLED || current.phase() == RETIRED)
                return commandLog.detach(id);
            return null;
        });
        if (detached != null) detached.run();
    }

    /** 先在事务内确认 RETIRING，事务外清理 Stream 和 Redis，再加锁提交 RETIRED。清理中断可由下一轮继续。 */
    void retire(long id) {
        // RETIRING 已持久化且不可恢复，attach 在同一把活动锁内会拒绝该状态。
        if (!Boolean.TRUE.equals(locks.transaction().execute(status -> {
            locks.lock(id);
            HotState state = mapper.selectStateForUpdate(id);
            return state != null && state.phase() == RETIRING;
        }))) return;

        commandLog.delete(id);
        stateCache.remove(id);
        locks.transaction().executeWithoutResult(status -> {
            locks.lock(id);
            HotState state = mapper.selectStateForUpdate(id);
            if (state == null || state.phase() != RETIRING) return;
            mapper.finishResultsSync(id, state.generation());
            mapper.completeRetirement(id);
        });
    }

    /** 与退役共用活动锁，按已读到的控制状态接入或重建订阅。退出事务后关闭被替换的旧客户端。 */
    boolean attach(long id) {
        AtomicReference<Runnable> detached = new AtomicReference<>();
        try {
            return Boolean.TRUE.equals(locks.transaction().execute(status -> {
                locks.lock(id);
                HotState state = mapper.selectState(id);
                if (state == null || !state.phase().canAttach()) return false;

                if (commandLog.needsReattach(id, state.generation()))
                    detached.set(commandLog.detach(id));
                commandLog.ensure(id, state.generation());
                return true;
            }));
        } finally {
            if (detached.get() != null) detached.get().run();
        }
    }
}
