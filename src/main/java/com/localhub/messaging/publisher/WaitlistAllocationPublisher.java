package com.localhub.messaging.publisher;

import com.localhub.messaging.config.RabbitMqTopologyConfiguration;
import com.localhub.messaging.config.WaitlistAllocationRouting;
import com.localhub.messaging.message.WaitlistAllocationMessage;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 发布候补分配信号，并检查发送确认与退回结果
 */
@Component
@ConditionalOnProperty(
		prefix = "localhub.messaging.rabbitmq",
		name = "enabled",
		havingValue = "true"
)
public class WaitlistAllocationPublisher {

	private static final long CONFIRM_TIMEOUT_SECONDS = 5L;

	private final RabbitTemplate rabbitTemplate;
	private final JsonMapper jsonMapper;
	private final WaitlistAllocationRouting routing;

	/**
	 * 注入消息发送工具和应用的JSON转换组件
	 */
	public WaitlistAllocationPublisher(
			RabbitTemplate rabbitTemplate,
			JsonMapper jsonMapper,
			WaitlistAllocationRouting routing
	) {
		this.rabbitTemplate = rabbitTemplate;
		this.jsonMapper = jsonMapper;
		this.routing = routing;
	}

	/**
	 * 发送信号，正常返回表示已确认且没有无法路由退回
	 *
	 * @param signal 待发布的候补分配信号
	 * @throws InterruptedException 等待确认时当前线程被中断
	 */
	@Transactional(propagation = Propagation.NEVER)
	public void publish(WaitlistAllocationMessage signal) throws InterruptedException {
		if (signal == null
				|| signal.eventId() == null || signal.eventId().isBlank()
				|| signal.sessionId() == null || signal.sessionId() <= 0) {
			throw new IllegalArgumentException("分配信号的事件ID或场次ID不合法");
		}

		// 构建消息属性
		MessageProperties messageProperties = new MessageProperties();
		messageProperties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
		messageProperties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
		messageProperties.setMessageId(signal.eventId()); // 标识同一次业务事件，供消费去重

		// 构建消息本体，即正文的字节数组＋消息属性
		Message message = new Message(
				jsonMapper.writeValueAsBytes(signal),
				messageProperties
		);

		// 对发送结果接收的容器
		CorrelationData correlationData = new CorrelationData(UUID.randomUUID().toString());

		rabbitTemplate.send(
				RabbitMqTopologyConfiguration.EVENTS_EXCHANGE,
				routing.routingKeyForSession(signal.sessionId()),
				message,
				correlationData
		);

		awaitConfirmation(correlationData);
	}


	/**
	 * 等待当前发送的结果，同时检查无法路由退回
	 */
	private void awaitConfirmation(
			CorrelationData correlationData
	) throws InterruptedException {
		try {
			CorrelationData.Confirm confirm = correlationData.getFuture().get(
					CONFIRM_TIMEOUT_SECONDS,
					TimeUnit.SECONDS
			);

			if (correlationData.getReturned() != null) {
				throw new AmqpException("消息无法路由到队列");
			}

			if (!confirm.ack()) {
				throw new AmqpException("没有获得本次发送成功的确认");
			}


		} catch (TimeoutException | ExecutionException e) {
			throw new AmqpException("等待发送确认失败，发送结果未知", e);
		}

	}

}
