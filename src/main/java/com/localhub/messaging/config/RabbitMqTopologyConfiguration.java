package com.localhub.messaging.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * 声明RabbitMQ消息通道
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
		prefix = "localhub.messaging.rabbitmq",
		name = "enabled",
		havingValue = "true"
)
public class RabbitMqTopologyConfiguration {

	public static final String EVENTS_EXCHANGE = "localhub.events";
	public static final String ALLOCATION_QUEUE = "localhub.waitlist.allocate";
	public static final String ALLOCATION_ROUTING_KEY = "waitlist.allocate";

	public static final String DEAD_LETTER_EXCHANGE = "localhub.deadletters";
	public static final String ALLOCATION_DEAD_LETTER_QUEUE = "localhub.waitlist.allocate.dlq";
	public static final String ALLOCATION_DEAD_LETTER_ROUTING_KEY = "waitlist.allocate.failed";

	@Bean
	public WaitlistAllocationRouting waitlistAllocationRouting(
			@Value("${localhub.messaging.rabbitmq.allocation-partitions:1}") int partitionCount
	) {
		return new WaitlistAllocationRouting(partitionCount);
	}

	/**
	 * 将交换机、队列和绑定作为一组声明交给RabbitAdmin
	 */
	@Bean
	public Declarables waitlistAllocationTopology(WaitlistAllocationRouting routing) {
		// 按路由键精确匹配绑定
		DirectExchange directExchange = new DirectExchange(
				EVENTS_EXCHANGE,
				true,
				false
		);

		List<Declarable> declarations = new ArrayList<>();

		declarations.add(directExchange);

		// 打包多个队列
		for (int partition = 0; partition < routing.partitionCount(); partition++) {
			Queue queue = QueueBuilder.durable(routing.queueName(partition))
					.quorum()
					.build();

			declarations.add(queue);

			declarations.add(BindingBuilder.bind(queue)
					.to(directExchange)
					.with(routing.routingKey(partition))
			);
		}

		return new Declarables(declarations);
	}

	/**
	 * 声明候补消费失败信息的交换机、队列和绑定的路由值
	 *
	 */
	@Bean
	public Declarables waitlistAllocationDeadLetterTopology() {
		DirectExchange directExchange = new DirectExchange(
				DEAD_LETTER_EXCHANGE,
				true,
				false
		);

		Queue queue = QueueBuilder.durable(ALLOCATION_DEAD_LETTER_QUEUE)
				.quorum()
				.build();

		Binding binding = BindingBuilder.bind(queue)
				.to(directExchange)
				.with(ALLOCATION_DEAD_LETTER_ROUTING_KEY);

		return new Declarables(directExchange, queue, binding);
	}

}
