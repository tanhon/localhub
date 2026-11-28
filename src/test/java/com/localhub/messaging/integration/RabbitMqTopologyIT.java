package com.localhub.messaging.integration;

import com.localhub.messaging.config.RabbitMqTopologyConfiguration;
import com.localhub.messaging.config.WaitlistAllocationRouting;
import com.localhub.messaging.consumer.WaitlistAllocationListener;
import com.localhub.outbox.job.OutboxPublicationJob;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用本地真实RabbitMQ验证正式拓扑声明，不发送或消费业务消息
 *
 * <p>正式交换机、队列和绑定验证后保留，不在测试收尾时删除
 */
@Tag("integration")
@ActiveProfiles("local")
@DirtiesContext
@SpringBootTest(
        properties = {
                "localhub.messaging.rabbitmq.allocation-partitions=3",
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false"
        }
)
class RabbitMqTopologyIT {

    private final AmqpAdmin amqpAdmin;
    private final ApplicationContext context;

    @Autowired
    RabbitMqTopologyIT(
            AmqpAdmin amqpAdmin,
            ApplicationContext context
    ) {
        this.amqpAdmin = amqpAdmin;
        this.context = context;
    }

    @Test
    void shouldDeclareFormalTopologyAndAllowRepeatedDeclaration() {
        // 主动建立连接并声明，避免仅启动上下文却没有触发懒声明
        RabbitAdmin rabbitAdmin = assertInstanceOf(RabbitAdmin.class, amqpAdmin);
        rabbitAdmin.initialize();
        assertAllocationQueuesExist();
        assertNotNull(amqpAdmin.getQueueInfo(RabbitMqTopologyConfiguration.ALLOCATION_DEAD_LETTER_QUEUE));

        // 同名且参数相同的拓扑可以重复声明，不需要删除已有资源
        rabbitAdmin.initialize();
        assertAllocationQueuesExist();
        assertNotNull(amqpAdmin.getQueueInfo(RabbitMqTopologyConfiguration.ALLOCATION_DEAD_LETTER_QUEUE));
    }

    @Test
    void localProfileShouldEnableRabbitMqWithoutStartingPublicationOrConsumption() {
        var environment = context.getEnvironment();
        assertEquals(true, environment.getProperty("localhub.messaging.rabbitmq.enabled", Boolean.class));
        assertEquals(false, environment.getProperty(
                "localhub.messaging.rabbitmq.allocation-consumer.enabled", Boolean.class));
        assertEquals(false, environment.getProperty("localhub.outbox.publication.enabled", Boolean.class));
        assertEquals(false, environment.getProperty("localhub.waitlist.capacity-events.enabled", Boolean.class));
        assertTrue(context.getBeansOfType(WaitlistAllocationListener.class).isEmpty());
        assertTrue(context.getBeansOfType(OutboxPublicationJob.class).isEmpty());
    }

    private void assertAllocationQueuesExist() {
        for (String name : context.getBean(WaitlistAllocationRouting.class).queueNames()) {
            assertNotNull(amqpAdmin.getQueueInfo(name), name);
        }
    }
}
