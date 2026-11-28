package com.localhub.messaging.consumer;

import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 验证归档与 ACK 的先后顺序以及写入失败时的处理 */
class WaitlistAllocationDeadLetterListenerTest {

    private final WaitlistAllocationFailureService failures = mock(WaitlistAllocationFailureService.class);
    private final Channel channel = mock(Channel.class);
    private final WaitlistAllocationDeadLetterListener listener = new WaitlistAllocationDeadLetterListener(failures);

    @Test
    void shouldAcknowledgeAfterArchiveReturns() throws Exception {
        Message message = delivery();
        listener.onMessage(message, channel);

        var order = inOrder(failures, channel);
        order.verify(failures).archive(message);
        order.verify(channel).basicAck(17L, false);
    }

    @Test
    void shouldRequeueDeadLetterWhenArchiveFails() throws Exception {
        Message message = delivery();
        doThrow(new DataAccessResourceFailureException("模拟数据库不可用")).when(failures).archive(message);

        listener.onMessage(message, channel);

        verify(channel, never()).basicAck(17L, false);
        verify(channel).basicNack(17L, false, true);
    }

    private static Message delivery() {
        var properties = new MessageProperties();
        properties.setDeliveryTag(17L);
        return new Message(new byte[0], properties);
    }
}
