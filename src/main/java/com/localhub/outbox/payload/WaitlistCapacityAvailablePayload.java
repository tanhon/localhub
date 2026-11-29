package com.localhub.outbox.payload;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 候补分配信号在Outbox中保存的业务数据
 *
 * @param sessionId 场次ID
 */
public record WaitlistCapacityAvailablePayload(
		Long sessionId
) {
	/** 读取数据库事件中的正整数场次 ID，正文非法时返回 null。 */
	public static Long parseSessionIdOrNull(JsonMapper json, String payload) {
		if (payload == null) {
			return null;
		}
		try {
			var session = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
					.readTree(payload).path("sessionId");
			return session.isIntegralNumber() && session.canConvertToLong() && session.longValue() > 0
					? session.longValue() : null;
		} catch (JacksonException invalidPayload) {
			return null;
		}
	}
}
