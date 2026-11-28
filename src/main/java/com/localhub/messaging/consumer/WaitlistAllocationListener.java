package com.localhub.messaging.consumer;

import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import com.localhub.waitlist.service.InvalidWaitlistAllocationMessageException;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import com.localhub.waitlist.service.WaitlistAllocationMessageService;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.UUID;

/**
 * 接收候补分配信号并交给消费者
 */
@Component
@ConditionalOnProperty(
		prefix = "localhub.messaging.rabbitmq",
		name = {"enabled", "allocation-consumer.enabled"},
		havingValue = "true"
)
public class WaitlistAllocationListener {

	private static final Logger log = LoggerFactory.getLogger(WaitlistAllocationListener.class);

	private final JsonMapper json;
	private final WaitlistAllocationMessageService messageService;
	private final WaitlistAllocationFailureService failures;

	public WaitlistAllocationListener(
			JsonMapper json,
			WaitlistAllocationMessageService messageService,
			WaitlistAllocationFailureService failures
	) {
		this.json = json;
		this.messageService = messageService;
		this.failures = failures;
	}


	/**
	 * 正常返回前，候补处理事务必须已提交
	 *
	 * @param message 候补分配信号
	 */
	@RabbitListener(
			id = "waitlistAllocationListener",
			// #{...} 执行 Spring 表达式
			queues = "#{@waitlistAllocationRouting.queueNames()}",
			ackMode = "MANUAL",
			// Direct 容器将并发数解释为每条队列的消费者数
			concurrency = "${localhub.messaging.rabbitmq.allocation-consumer.consumers-per-queue:1}"
	)
	public void onMessage(Message message, Channel channel) throws IOException {

		// 本次投递在当前通道上的编号
		long tag = message.getMessageProperties().getDeliveryTag();
		WaitlistAllocationMessage body;
		UUID eventId;

		try {
			body = json.readValue(message.getBody(), WaitlistAllocationMessage.class);

			if (body == null || body.eventId() == null) {
				throw new IllegalArgumentException("候补分配消息缺少事件ID");
			}

			eventId = UUID.fromString(body.eventId());
		} catch (JacksonException invalid) {
			recordCause(message, null, WaitlistAllocationFailureCode.INVALID_JSON, invalid);

			channel.basicReject(tag, false);

			return;
		} catch (IllegalArgumentException invalid) {

			recordCause(message, null, WaitlistAllocationFailureCode.INVALID_EVENT_ID, invalid);

			channel.basicReject(tag, false);

			return;
		}

		// 在同一个 try 后，从上到下检查 catch。如果异常对象是该类型，或者是该类型的子类，就进入这个分支；匹配到第一个符合的就停止
		try {
			messageService.handle(eventId, body.sessionId());
		} catch (InvalidWaitlistAllocationMessageException invalid) {
			recordCause(message, eventId, invalid.getCode(), invalid);

			// 无效信息走死信路由
			channel.basicReject(tag, false);

			return;
		} catch (RuntimeException failure) {
			// 数据库锁的问题或其他过程中的问题
			var code = failure instanceof PessimisticLockingFailureException
					? WaitlistAllocationFailureCode.DATABASE_LOCK : WaitlistAllocationFailureCode.PROCESSING_ERROR;

			recordCause(message, eventId, code, failure);

			// 处理失败则返回队列重试
			channel.basicReject(tag, true);

			return;
		}

		// 事务成功返回后，只确认本次投递
		channel.basicAck(tag, false); // 第二个参数：决定是否批量确认消息
	}

	/** 诊断写入失败也不能改变原有拒绝、重投策略 */
	private void recordCause(
			Message message,
			UUID eventId,
			WaitlistAllocationFailureCode code,
			RuntimeException failure
	) {
		log.warn("候补分配处理失败，eventId = {}，分类 = {}，异常类型 = {}",
				eventId, code, failure.getClass().getSimpleName());

		try {
			failures.recordCause(message, eventId, code, failure);
		} catch (RuntimeException storageFailure) {
			log.warn("候补失败原因暂未保存，eventId = {}，异常类型 = {}",
					eventId, storageFailure.getClass().getSimpleName());
		}
	}


}
