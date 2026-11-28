package com.localhub.notification.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.mapper.NotificationMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 重复事件不覆盖已读状态，去重标识冲突不能被当成正常成功 */
class NotificationOutboxDedupTest {
    private final NotificationMapper mapper = mock(NotificationMapper.class);
    private final NotificationServiceImpl service = new NotificationServiceImpl(mapper, Clock.systemUTC());

    @Test
    void existingOwnedNotification_shouldNotInsertOrResetReadTime() {
        var existing = existing();
        existing.setIsRead(1);
        LocalDateTime readAt = LocalDateTime.of(2026, 10, 31, 1, 0);
        existing.setReadAt(readAt);
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(existing);
        service.createWaitlistSuccess(7L, 300L, 9001L, "活动名称已变更");
        assertEquals(1, existing.getIsRead());
        assertEquals(readAt, existing.getReadAt());
        verify(mapper).selectOne(any(Wrapper.class));
        verifyNoMoreInteractions(mapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "order", "bizType", "type"})
    void sameKeyWithDifferentBusiness_shouldFailWithoutWriting(String bad) {
        var existing = existing();
        switch (bad) {
            case "user" -> existing.setUserId(8L);
            case "order" -> existing.setBizId(9002L);
            case "bizType" -> existing.setBizType("ACTIVITY");
            case "type" -> existing.setType("OTHER");
        }
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(existing);
        assertThrows(BusinessException.class, () -> service.createWaitlistSuccess(7L, 300L, 9001L, "活动"));
        verify(mapper, never()).insert(any(Notification.class));
    }

    private Notification existing() {
        var row = new Notification();
        row.setUserId(7L);
        row.setBizId(9001L);
        row.setBizType("RESERVATION_ORDER");
        row.setType("WAITLIST_SUCCESS");
        row.setDedupKey("WAITLIST_SUCCESS:300");
        return row;
    }
}
