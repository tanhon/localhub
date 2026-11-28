package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.service.HotReservationCache;
import com.localhub.hotreservation.service.HotReservationProcessor;
import com.rabbitmq.stream.Message;
import com.rabbitmq.stream.MessageHandler;
import com.rabbitmq.stream.OffsetSpecification;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;

class RabbitHotCommandLogTest {
    private final HotReservationProcessor processor = mock(HotReservationProcessor.class);
    private final HotReservationCache cache = mock(HotReservationCache.class);
    private final RabbitHotCommandLog log = new RabbitHotCommandLog(new HotReservationProperties(),
            processor, cache, JsonMapper.builder().build(), Clock.systemUTC(), "test", "test", "/");
    private final RabbitHotCommandLog.ConsumerProgress progress = new RabbitHotCommandLog.ConsumerProgress(2);

    @Test
    void claimCanReturnNullOrFailAndLaterRecoverFromDatabaseOffset() {
        when(processor.claim(7L, 2L)).thenReturn(null)
                .thenThrow(new TransientDataAccessResourceException("offline"))
                .thenReturn(new HotState(7, "READY", 2, 4, 19, null, 0));
        assertNull(log.updateConsumer(7, progress, true));
        assertNull(log.updateConsumer(7, progress, true));
        assertEquals(OffsetSpecification.offset(20), log.updateConsumer(7, progress, true));
        progress.detach();
        assertNull(log.updateConsumer(7, progress, true));
        verify(processor, times(3)).claim(7L, 2L);
    }

    @Test
    void malformedMessageWithoutAssociationAdvancesBeforeFlowCredit() {
        progress.activate(4);
        MessageHandler.Context context = context();
        when(processor.skipCorrupt(7, 20, 4)).thenReturn(true);

        log.consume(7, progress, context, malformed(Map.of()));
        var ordered = inOrder(processor, context);
        ordered.verify(processor).skipCorrupt(7, 20, 4);
        ordered.verify(context).processed();
        verifyNoInteractions(cache);
    }

    @Test
    void malformedMessageWithAssociationUsesOriginalCommandForSettlement() {
        progress.activate(4);
        MessageHandler.Context context = context();
        String requestId = UUID.randomUUID().toString();
        HotCommand original = new HotCommand(7, requestId, 9, 0L, HotCommand.Kind.RESERVE, null, 2, 0, 5000);
        when(cache.command(7, requestId)).thenReturn(original);

        log.consume(7, progress, context,
                malformed(Map.of("requestId", requestId, "generation", 2L, "type", "RESERVE")));
        var ordered = inOrder(processor, context);
        ordered.verify(processor).failCorrupt(original, 20, 4);
        ordered.verify(context).processed();
        verify(processor, never()).skipCorrupt(anyLong(), anyLong(), anyLong());
    }

    @Test
    void fencedPoisonDeliveryDoesNotReturnFlowCreditOrUseAnOldOffset() {
        progress.activate(4);
        MessageHandler.Context context = context();
        when(processor.skipCorrupt(7, 20, 4)).thenThrow(new HotConsumerFencedException());

        log.consume(7, progress, context, malformed(Map.of()));
        verify(context, never()).processed();
        verifyNoInteractions(cache);
    }

    private MessageHandler.Context context() {
        MessageHandler.Context context = mock(MessageHandler.Context.class);
        when(context.offset()).thenReturn(20L);
        return context;
    }

    private Message malformed(Map<String, Object> properties) {
        Message message = mock(Message.class);
        when(message.getBodyAsBinary()).thenReturn("{".getBytes(StandardCharsets.UTF_8));
        when(message.getApplicationProperties()).thenReturn(properties);
        return message;
    }
}
