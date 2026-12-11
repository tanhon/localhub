package com.localhub.hotreservation.exception;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;

/** Redis 准入未登记申请号，后续同号重试仍可能受理。 */
public class HotAdmissionRejectedException extends BusinessException {
    public HotAdmissionRejectedException(ErrorCode errorCode, String raw) {
        super(errorCode, "热点申请未受理：" + raw);
    }
}
