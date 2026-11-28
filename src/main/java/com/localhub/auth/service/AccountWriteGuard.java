package com.localhub.auth.service;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.mapper.AppUserMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 将账号版本复核与用户业务写入置于同一个事务
 */
@Service
public class AccountWriteGuard {
    private final AppUserMapper users;

    public AccountWriteGuard(AppUserMapper users) {
        this.users = users;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCurrent(long userId, String authVersion) {
        Long current;

        try {
            current = users.selectEnabledAuthVersionForShare(userId);
        } catch (DataAccessException unavailable) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "无法查询账号令牌版本", unavailable);
        }

        if (current == null || !current.toString().equals(authVersion)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "账号状态已变化，请重新登录");
        }
    }
}
