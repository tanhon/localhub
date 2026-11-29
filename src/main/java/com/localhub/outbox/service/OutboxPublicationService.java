package com.localhub.outbox.service;

import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;

import java.util.Optional;

/**
 *  管理Outbox发布事件的领取和结果登记
 */
public interface OutboxPublicationService {

	/**
	 * 在同一事务中领取事件，并读回本次发送所需的数据
	 *
	 * @param eventId 候选事件ID
	 * @param eventType 本次允许领取的事件类型
	 * @param leaseSeconds 领取有效期的秒数，由调用方给定且必须为正数
	 * @return 领到时返回领取凭证，未领到时返回Optional.empty()
	 */
	 Optional<OutboxPublicationClaim> claimForPublish(
			String eventId,
			OutboxEventType eventType,
			long leaseSeconds
	);

	/**
	 * 在收到发布确认且没有退回后，尝试登记成功
	 *
	 * @param claim 本次发送使用的领取凭证
	 * @return true表示已登记，false表示该尝试已不能回写
	 */
	 boolean confirmPublished(OutboxPublicationClaim claim);

	/**
	 * 登记本次发布失败，按次数安排退避或停止自动发布
	 *
	 * @param claim 本次发布使用的领取凭证
	 * @param failure 发送消息时产生的运行时异常
	 * @return true表示已登记，false表示当前尝试不能回写
	 */
	boolean recordPublishFailure(
			OutboxPublicationClaim claim,
			RuntimeException failure
	);

	/** 当前领取的事件正文非法时，直接停止自动发布。 */
	boolean recordInvalidPayload(OutboxPublicationClaim claim);

}
