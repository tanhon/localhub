package com.localhub.waitlist.service;

import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import lombok.Getter;

/**
 *  候补分配消息无法用原内容重试
 */
@Getter
public final class InvalidWaitlistAllocationMessageException extends IllegalArgumentException {

	private final WaitlistAllocationFailureCode code;

	public InvalidWaitlistAllocationMessageException(
			WaitlistAllocationFailureCode code,
			String message
	) {
		super(message);
		this.code = code;
	}

}
