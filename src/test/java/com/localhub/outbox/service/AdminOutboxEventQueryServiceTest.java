package com.localhub.outbox.service;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.dto.AdminOutboxEventQuery;
import com.localhub.outbox.dto.AdminOutboxEventResponse;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.impl.OutboxEventServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅验证管理端查询，不重复执行事件写入、处理或重试用例 */
class AdminOutboxEventQueryServiceTest {
    private final OutboxEventMapper mapper = mock(OutboxEventMapper.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final OutboxEventService service = new OutboxEventServiceImpl(mapper, json, Clock.systemUTC());

    @Test
    void missingConditions_shouldDefaultToDeadAndReturnEmptyPageWithoutListQuery() {
        var query = new AdminOutboxEventQuery(null, null, null);
        var page = service.listEventsForAdmin(query);

        assertEquals(OutboxEventStatus.DEAD, query.status());
        assertEquals(1, page.pageNum());
        assertEquals(20, page.pageSize());
        assertEquals(0, page.total());
        assertEquals(0, page.totalPages());
        assertTrue(page.records().isEmpty());
        verify(mapper).countForAdmin(OutboxEventStatus.DEAD);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void nullQuery_shouldRejectBeforeAccessingDatabase() {
        var error = assertThrows(BusinessException.class, () -> service.listEventsForAdmin(null));
        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
        verifyNoInteractions(mapper);
    }

    @ParameterizedTest
    @CsvSource({"0,20", "-1,20", "1,0", "1,-1", "1,101"})
    void invalidPage_shouldRejectDirectServiceCall(int pageNum, int pageSize) {
        var error = assertThrows(BusinessException.class, () -> service.listEventsForAdmin(
                new AdminOutboxEventQuery(OutboxEventStatus.DEAD, pageNum, pageSize)));
        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
        verifyNoInteractions(mapper);
    }

    @ParameterizedTest
    @EnumSource(OutboxEventStatus.class)
    void page_shouldUseSameStatusForCountAndListAndMapOnlyResponseFields(OutboxEventStatus status) {
        var query = new AdminOutboxEventQuery(status, 2, 2);
        var now = LocalDateTime.of(2026, 11, 1, 8, 0);
        var event = new OutboxEvent();
        event.setId("dfbdd1d9-3865-44c7-9612-b015f5636339");
        event.setEventType(OutboxEventType.WAITLIST_SUCCESS);
        event.setDedupKey("WAITLIST_SUCCESS:300");
        event.setStatus(status);
        event.setRetryCount(5);
        event.setLastError("IllegalStateException");
        event.setNextRetryAt(now.plusSeconds(10));
        event.setCreatedAt(now.minusHours(1));
        event.setUpdatedAt(now);
        event.setPayload("{\"privateTestMarker\":\"not-a-response-field\"}");
        event.setProcessedAt(now);
        String before = json.writeValueAsString(event);
        when(mapper.countForAdmin(status)).thenReturn(3L);
        when(mapper.selectPageForAdmin(status, 2L, 2)).thenReturn(List.of(event));

        var page = service.listEventsForAdmin(query);

        assertEquals(3, page.total());
        assertEquals(2, page.totalPages());
        assertEquals(2, page.pageNum());
        assertEquals(2, page.pageSize());
        assertEquals(List.of(new AdminOutboxEventResponse(event.getId(), event.getEventType(),
                event.getDedupKey(), status, 5, event.getLastError(), event.getNextRetryAt(),
                event.getCreatedAt(), now)), page.records());
        assertFalse(json.readTree(json.writeValueAsString(page.records().getFirst())).has("payload"));
        assertEquals(before, json.writeValueAsString(event));
        var order = inOrder(mapper);
        order.verify(mapper).countForAdmin(status);
        order.verify(mapper).selectPageForAdmin(status, 2L, 2);
        order.verifyNoMoreInteractions();
    }

    @Test
    void veryLargePage_shouldUseLongOffsetAndSkipListQuery() {
        var query = new AdminOutboxEventQuery(null, Integer.MAX_VALUE, 100);
        when(mapper.countForAdmin(OutboxEventStatus.DEAD)).thenReturn(7L);

        var page = service.listEventsForAdmin(query);

        assertEquals(214748364600L, query.offset());
        assertEquals(7, page.total());
        assertEquals(1, page.totalPages());
        assertTrue(page.records().isEmpty());
        verify(mapper).countForAdmin(OutboxEventStatus.DEAD);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void offsetEqualToTotal_shouldReturnEmptyPage() {
        when(mapper.countForAdmin(OutboxEventStatus.DEAD)).thenReturn(4L);

        var page = service.listEventsForAdmin(new AdminOutboxEventQuery(null, 3, 2));

        assertEquals(2, page.totalPages());
        assertTrue(page.records().isEmpty());
        verify(mapper).countForAdmin(OutboxEventStatus.DEAD);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void maximumPageSize_shouldBePassedAsBoundedLimit() {
        when(mapper.countForAdmin(OutboxEventStatus.DEAD)).thenReturn(101L);
        when(mapper.selectPageForAdmin(OutboxEventStatus.DEAD, 100L, 100)).thenReturn(List.of());

        var page = service.listEventsForAdmin(new AdminOutboxEventQuery(null, 2, 100));

        assertEquals(2, page.totalPages());
        verify(mapper).selectPageForAdmin(OutboxEventStatus.DEAD, 100L, 100);
    }

    @Test
    void databaseFailure_shouldPropagateRatherThanPretendThereAreNoEvents() {
        var error = new DataAccessResourceFailureException("TEST_QUERY_FAILURE");
        when(mapper.countForAdmin(OutboxEventStatus.DEAD)).thenThrow(error);
        assertSame(error, assertThrows(DataAccessResourceFailureException.class,
                () -> service.listEventsForAdmin(new AdminOutboxEventQuery(null, null, null))));
        verify(mapper).countForAdmin(OutboxEventStatus.DEAD);
        verifyNoMoreInteractions(mapper);
    }
}
