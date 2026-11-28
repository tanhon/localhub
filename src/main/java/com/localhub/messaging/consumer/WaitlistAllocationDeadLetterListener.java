package com.localhub.messaging.consumer;

import com.localhub.messaging.config.RabbitMqTopologyConfiguration;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * 消费候补死信并归档，不重新触发候补分配
 */
@Component
@ConditionalOnProperty(
		prefix = "localhub.messaging.rabbitmq",
		name = {"enabled", "allocation-consumer.enabled"},
		havingValue = "true"
)
public class WaitlistAllocationDeadLetterListener {

	private static final Logger log = LoggerFactory.getLogger(WaitlistAllocationDeadLetterListener.class);
	private final WaitlistAllocationFailureService failures;

	public WaitlistAllocationDeadLetterListener(WaitlistAllocationFailureService failures) {
		this.failures = failures;
	}

	/**
	 * 归档事务提交后才确认死信，失败时保留死信而不重跑业务
	 */
	@RabbitListener(
			id = "waitlistAllocationDeadLetterListener",
			queues = RabbitMqTopologyConfiguration.ALLOCATION_DEAD_LETTER_QUEUE,
			ackMode = "MANUAL",
			concurrency = "${localhub.messaging.rabbitmq.allocation-consumer.dead-letter-consumers-per-queue:1}"
	)
	public void onMessage(Message message, Channel channel) throws IOException {
		long tag = message.getMessageProperties().getDeliveryTag();

		try {
			failures.archive(message);
		} catch (RuntimeException failure) {
			log.warn("候补死信归档失败，异常类型 = {}", failure.getClass().getSimpleName());

			// 只让当前归档线程等待一秒，再请求重新投递，避免数据库故障时连续重试
			try {
				TimeUnit.SECONDS.sleep(1);
			} catch (InterruptedException interrupted) {
				// sleep 抛出异常时会清除中断标记，这里恢复它以保留停止信号
				Thread.currentThread().interrupt();
			}

			// 只把这条消息退回当前死信队列，不返回主队列
			// quorum 队列不会因这次 NACK 增加失败投递计数
			channel.basicNack(tag, false, true);

			return;
		}

		// 确认这条死信已归档，可以移除这次投递
		channel.basicAck(tag, false);
	}
}
