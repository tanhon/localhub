package com.localhub.notification.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.dto.NotificationListItemResponse;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.mapper.NotificationMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 验证通知生成、列表、未读计数和标记已读的业务分支，真实事务与SQL另由集成测试验证 */
@ExtendWith(MockitoExtension.class)
class NotificationServiceImplTest {
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-10-24T10:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    @Mock
    private NotificationMapper notificationMapper;
    private NotificationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new NotificationServiceImpl(notificationMapper, CLOCK);
    }

    @Test
    void createWaitlistSuccess_shouldSaveUnreadNotificationWithBusinessReference() {
        when(notificationMapper.insert(any(Notification.class))).thenReturn(1);

        service.createWaitlistSuccess(7L, 501L, 901L, "周末摄影活动");

        var captor = ArgumentCaptor.forClass(Notification.class);
        verify(notificationMapper).insert(captor.capture());
        var saved = captor.getValue();
        assertAll(
                () -> assertEquals(7L, saved.getUserId()),
                () -> assertEquals("WAITLIST_SUCCESS", saved.getType()),
                () -> assertEquals("候补成功", saved.getTitle()),
                () -> assertTrue(saved.getContent().contains("周末摄影活动")),
                () -> assertEquals("RESERVATION_ORDER", saved.getBizType()),
                () -> assertEquals(901L, saved.getBizId()),
                () -> assertEquals("WAITLIST_SUCCESS:501", saved.getDedupKey()),
                () -> assertEquals(0, saved.getIsRead()),
                () -> assertNull(saved.getReadAt()),
                () -> assertEquals(NOW, saved.getCreatedAt()),
                () -> assertEquals(NOW, saved.getUpdatedAt()));
    }

    @Test
    void createWaitlistSuccess_shouldRejectZeroInsertedRows() {
        var failure = assertThrows(BusinessException.class,
                () -> service.createWaitlistSuccess(7L, 501L, 901L, "周末摄影活动"));

        assertEquals(ErrorCode.INTERNAL_SERVER_ERROR, failure.getErrorCode());
        verify(notificationMapper).insert(any(Notification.class));
    }

    @Test
    void createWaitlistSuccess_shouldPropagateDatabaseFailure() {
        var failure = new DataIntegrityViolationException("测试注入的写入异常");
        when(notificationMapper.insert(any(Notification.class))).thenThrow(failure);

        var thrown = assertThrows(DataIntegrityViolationException.class,
                () -> service.createWaitlistSuccess(7L, 501L, 901L, "周末摄影活动"));

        assertSame(failure, thrown);
    }

    @Test
    void createWaitlistSuccess_shouldUseStableKeyForSameEventAndNewKeyForNewEntry() {
        when(notificationMapper.insert(any(Notification.class))).thenReturn(1);

        service.createWaitlistSuccess(7L, 501L, 901L, "周末摄影活动");
        service.createWaitlistSuccess(7L, 501L, 901L, "周末摄影活动");
        service.createWaitlistSuccess(7L, 502L, 902L, "周末摄影活动");

        var captor = ArgumentCaptor.forClass(Notification.class);
        verify(notificationMapper, times(3)).insert(captor.capture());
        var saved = captor.getAllValues();
        assertEquals(saved.get(0).getDedupKey(), saved.get(1).getDedupKey());
        assertNotEquals(saved.get(0).getDedupKey(), saved.get(2).getDedupKey());
        // 这里只验证标识生成规则，不把Mock的三次成功当成真实唯一索引行为
    }

    @Test
    void listNotifications_shouldMapPublicFieldsAndPaginate() {
        var query = new NotificationQuery(1, 2, 10);
        var notification = storedNotification();
        when(notificationMapper.countForUser(7L, query)).thenReturn(11L);
        when(notificationMapper.selectPageForUser(7L, query, 10L))
                .thenReturn(List.of(notification));

        var response = service.listNotifications(7L, query);

        assertAll(
                () -> assertEquals(11, response.total()),
                () -> assertEquals(2, response.totalPages()),
                () -> assertEquals(2, response.pageNum()),
                () -> assertEquals(10, response.pageSize()),
                () -> assertEquals(new NotificationListItemResponse(
                        1001L, "WAITLIST_SUCCESS", "候补成功", "周末摄影活动已预约成功",
                        "RESERVATION_ORDER", 901L, 1, NOW.minusHours(1), NOW.minusDays(1)),
                        response.records().getFirst()));
        // 查询只允许调用统计和列表方法，不能插入通知或更新已读状态
        verify(notificationMapper).countForUser(7L, query);
        verify(notificationMapper).selectPageForUser(7L, query, 10L);
        verifyNoMoreInteractions(notificationMapper);
        assertEquals(1, notification.getIsRead());
        assertEquals(NOW.minusHours(1), notification.getReadAt());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void listNotifications_shouldRequireIdentity(Long userId) {
        var failure = assertThrows(BusinessException.class,
                () -> service.listNotifications(userId, new NotificationQuery(null, 1, 10)));

        assertEquals(ErrorCode.UNAUTHORIZED, failure.getErrorCode());
        verifyNoInteractions(notificationMapper);
    }

    @ParameterizedTest
    @NullSource
    @MethodSource("invalidQueries")
    void listNotifications_shouldRejectInvalidQuery(NotificationQuery query) {
        var failure = assertThrows(BusinessException.class,
                () -> service.listNotifications(7L, query));

        assertEquals(ErrorCode.BAD_REQUEST, failure.getErrorCode());
        verifyNoInteractions(notificationMapper);
    }

    private static Stream<Arguments> invalidQueries() {
        return Stream.of(
                Arguments.of(new NotificationQuery(null, 0, 10)),
                Arguments.of(new NotificationQuery(null, -1, 10)),
                Arguments.of(new NotificationQuery(null, 1, 0)),
                Arguments.of(new NotificationQuery(null, 1, -1)),
                Arguments.of(new NotificationQuery(null, 1, 101)),
                Arguments.of(new NotificationQuery(-1, 1, 10)),
                Arguments.of(new NotificationQuery(2, 1, 10)));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5, 10})
    void listNotifications_shouldSkipListQueryForEmptyOrOutOfRangePage(long total) {
        var query = new NotificationQuery(null, 2, 10);
        when(notificationMapper.countForUser(7L, query)).thenReturn(total);

        var response = service.listNotifications(7L, query);

        assertEquals(total, response.total());
        assertEquals(2, response.pageNum());
        assertEquals(List.of(), response.records());
        verify(notificationMapper).countForUser(7L, query);
        verifyNoMoreInteractions(notificationMapper);
    }

    @Test
    void listNotifications_shouldAcceptMaximumPageSize() {
        var query = new NotificationQuery(0, 1, 100);
        when(notificationMapper.countForUser(7L, query)).thenReturn(1L);
        when(notificationMapper.selectPageForUser(7L, query, 0L))
                .thenReturn(List.of(storedNotification()));

        var response = service.listNotifications(7L, query);

        assertEquals(100, response.pageSize());
        assertEquals(1, response.records().size());
        verify(notificationMapper).selectPageForUser(7L, query, 0L);
    }

    @Test
    void listNotifications_shouldPropagateQueryFailure() {
        var query = new NotificationQuery(null, 1, 10);
        var failure = new DataIntegrityViolationException("测试注入的查询异常");
        when(notificationMapper.countForUser(7L, query)).thenThrow(failure);

        var thrown = assertThrows(DataIntegrityViolationException.class,
                () -> service.listNotifications(7L, query));

        assertSame(failure, thrown);
        verify(notificationMapper).countForUser(7L, query);
        verifyNoMoreInteractions(notificationMapper);
    }

    @Test
    void notificationQuery_shouldApplyDefaultsAndAvoidOffsetOverflow() {
        var query = new NotificationQuery(null, null, null);

        assertNull(query.isRead());
        assertEquals(1, query.pageNum());
        assertEquals(10, query.pageSize());
        assertEquals(0L, query.offset());
        assertEquals(214748364600L,
                new NotificationQuery(null, Integer.MAX_VALUE, 100).offset());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 3, 2147483648L})
    void countUnread_shouldReturnMapperCountWithoutLoadingNotifications(long count) {
        when(notificationMapper.countUnreadForUser(7L)).thenReturn(count);

        assertEquals(count, service.countUnread(7L));

        verify(notificationMapper).countUnreadForUser(7L);
        verifyNoMoreInteractions(notificationMapper);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void countUnread_shouldRequireIdentity(Long userId) {
        var failure = assertThrows(BusinessException.class, () -> service.countUnread(userId));

        assertEquals(ErrorCode.UNAUTHORIZED, failure.getErrorCode());
        verifyNoInteractions(notificationMapper);
    }

    @Test
    void countUnread_shouldPropagateQueryFailure() {
        var failure = new DataIntegrityViolationException("测试注入的计数异常");
        when(notificationMapper.countUnreadForUser(7L)).thenThrow(failure);

        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.countUnread(7L)));
    }

    @Test
    void markRead_shouldUpdateOwnedUnreadNotificationWithCurrentTime() {
        when(notificationMapper.markOwnedUnreadAsRead(7L, 1001L, NOW)).thenReturn(1);

        service.markRead(7L, 1001L);

        verify(notificationMapper).markOwnedUnreadAsRead(7L, 1001L, NOW);
        // 已更新成功时无需再查询，更不能用不带归属条件的通用更新方法
        verifyNoMoreInteractions(notificationMapper);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void markRead_shouldRequireIdentity(Long userId) {
        var failure = assertThrows(BusinessException.class, () -> service.markRead(userId, 1001L));

        assertEquals(ErrorCode.UNAUTHORIZED, failure.getErrorCode());
        verifyNoInteractions(notificationMapper);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void markRead_shouldRejectInvalidNotificationId(Long notificationId) {
        var failure = assertThrows(BusinessException.class, () -> service.markRead(7L, notificationId));

        assertEquals(ErrorCode.BAD_REQUEST, failure.getErrorCode());
        verifyNoInteractions(notificationMapper);
    }

    @Test
    void markRead_shouldSucceedForAlreadyReadWithoutOverwritingTime() {
        var notification = storedNotification();
        when(notificationMapper.selectOwnedById(7L, 1001L)).thenReturn(notification);

        service.markRead(7L, 1001L);

        verify(notificationMapper).markOwnedUnreadAsRead(7L, 1001L, NOW);
        verify(notificationMapper).selectOwnedById(7L, 1001L);
        verifyNoMoreInteractions(notificationMapper);
        assertEquals(NOW.minusHours(1), notification.getReadAt());
    }

    @Test
    void markRead_shouldHideMissingOrForeignNotificationAsNotFound() {
        var failure = assertThrows(BusinessException.class, () -> service.markRead(7L, 1001L));

        assertEquals(ErrorCode.NOT_FOUND, failure.getErrorCode());
        verify(notificationMapper).markOwnedUnreadAsRead(7L, 1001L, NOW);
        verify(notificationMapper).selectOwnedById(7L, 1001L);
        verifyNoMoreInteractions(notificationMapper);
    }

    @Test
    void markRead_shouldRejectUnconfirmedTransitionInsteadOfPretendingSuccess() {
        var notification = storedNotification();
        notification.setIsRead(0);
        notification.setReadAt(null);
        when(notificationMapper.selectOwnedById(7L, 1001L)).thenReturn(notification);

        var failure = assertThrows(BusinessException.class, () -> service.markRead(7L, 1001L));

        assertEquals(ErrorCode.CONFLICT, failure.getErrorCode());
    }

    @Test
    void markRead_shouldPropagateUpdateFailureWithoutFallbackQuery() {
        var failure = new DataIntegrityViolationException("测试注入的已读更新异常");
        when(notificationMapper.markOwnedUnreadAsRead(7L, 1001L, NOW)).thenThrow(failure);

        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.markRead(7L, 1001L)));
        verify(notificationMapper).markOwnedUnreadAsRead(7L, 1001L, NOW);
        verifyNoMoreInteractions(notificationMapper);
    }

    @Test
    void markRead_shouldPropagateFallbackQueryFailure() {
        var failure = new DataIntegrityViolationException("测试注入的归属查询异常");
        when(notificationMapper.selectOwnedById(7L, 1001L)).thenThrow(failure);

        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.markRead(7L, 1001L)));
    }

    private Notification storedNotification() {
        var notification = new Notification();
        notification.setId(1001L);
        notification.setUserId(7L);
        notification.setType("WAITLIST_SUCCESS");
        notification.setTitle("候补成功");
        notification.setContent("周末摄影活动已预约成功");
        notification.setBizType("RESERVATION_ORDER");
        notification.setBizId(901L);
        notification.setDedupKey("WAITLIST_SUCCESS:501");
        notification.setIsRead(1);
        notification.setReadAt(NOW.minusHours(1));
        notification.setCreatedAt(NOW.minusDays(1));
        return notification;
    }
}
