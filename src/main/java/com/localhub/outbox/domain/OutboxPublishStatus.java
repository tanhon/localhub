package com.localhub.outbox.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 事件的RabbitMQ发布进度
 */
@Getter
public enum OutboxPublishStatus {


	READY("READY"),
	PUBLISHING("PUBLISHING"),
	CONFIRMED("CONFIRMED"),
	DEAD("DEAD");

	@EnumValue
	private final String databaseValue;

	OutboxPublishStatus(String databaseValue) {
		this.databaseValue = databaseValue;
	}

}
