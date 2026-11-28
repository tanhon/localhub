package com.localhub.messaging.config;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只加载消息通道配置，不连接RabbitMQ或MySQL
 */
class RabbitMqTopologyConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RabbitMqTopologyConfiguration.class);

    @Test
    void shouldNotRegisterTopologyWhenSwitchIsMissing() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(Declarables.class).isEmpty());
        });
    }

    @Test
    void shouldNotRegisterTopologyWhenDisabled() {
        runner.withPropertyValues("localhub.messaging.rabbitmq.enabled=false")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(Declarables.class).isEmpty());
                });
    }

    @Test
    void shouldDeclareDurableDirectExchangeAndQuorumQueueWhenEnabled() {
        runner.withPropertyValues("localhub.messaging.rabbitmq.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(2, context.getBeansOfType(Declarables.class).size());
                    Declarables declarations = context.getBean("waitlistAllocationTopology", Declarables.class);
                    assertEquals(3, declarations.getDeclarables().size());
                    assertEquals(1, declarations.getDeclarablesByType(DirectExchange.class).size());
                    assertEquals(1, declarations.getDeclarablesByType(Queue.class).size());
                    assertEquals(1, declarations.getDeclarablesByType(Binding.class).size());

                    DirectExchange exchange = declarations
                            .getDeclarablesByType(DirectExchange.class).getFirst();
                    assertEquals("localhub.events", exchange.getName());
                    assertEquals("direct", exchange.getType());
                    assertTrue(exchange.isDurable());
                    assertFalse(exchange.isAutoDelete());

                    Queue queue = declarations.getDeclarablesByType(Queue.class).getFirst();
                    assertEquals("localhub.waitlist.allocate", queue.getName());
                    assertTrue(queue.isDurable());
                    assertFalse(queue.isExclusive());
                    assertFalse(queue.isAutoDelete());
                    assertEquals("quorum", queue.getArguments().get("x-queue-type"));

                    Binding binding = declarations.getDeclarablesByType(Binding.class).getFirst();
                    assertEquals(exchange.getName(), binding.getExchange());
                    assertEquals(queue.getName(), binding.getDestination());
                    assertEquals(Binding.DestinationType.QUEUE, binding.getDestinationType());
                    assertEquals("waitlist.allocate", binding.getRoutingKey());
                });
    }

    @Test
    void shouldBindEachPartitionToExactlyOneQueue() {
        runner.withPropertyValues(
                        "localhub.messaging.rabbitmq.enabled=true",
                        "localhub.messaging.rabbitmq.allocation-partitions=3"
                )
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var declarations = context.getBean("waitlistAllocationTopology", Declarables.class);
                    var bindings = declarations.getDeclarablesByType(Binding.class);
                    assertEquals(3, declarations.getDeclarablesByType(Queue.class).size());
                    assertEquals(3, bindings.size());
                    for (int index = 0; index < 3; index++) {
                        String suffix = index == 0 ? "" : "." + index;
                        assertEquals("localhub.waitlist.allocate" + suffix, bindings.get(index).getDestination());
                        assertEquals("waitlist.allocate" + suffix, bindings.get(index).getRoutingKey());
                    }
                });
    }

    @Test
    void nestedDatasourceSwitchShouldNotEnableTopology() {
        // 复现误缩进形成的属性路径，避免把无效配置当作已经开启
        runner.withPropertyValues("spring.datasource.localhub.messaging.rabbitmq.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(Declarables.class).isEmpty());
                });
    }

    @Test
    void localYamlShouldEnableTopologyAtRootLevel() throws IOException {
        // 只读取公开YAML，不加载其中引用的私有配置
        var properties = new YamlPropertySourceLoader().load(
                "local-topology-switch",
                new ClassPathResource("application-local.yml")
        ).getFirst();

        assertEquals(Boolean.TRUE, properties.getProperty("localhub.messaging.rabbitmq.enabled"));
        assertNull(properties.getProperty("spring.datasource.localhub.messaging.rabbitmq.enabled"));
    }
}
