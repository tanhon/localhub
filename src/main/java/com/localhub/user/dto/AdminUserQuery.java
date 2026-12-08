package com.localhub.user.dto;

import com.localhub.user.domain.SystemRole;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 管理员查询平台账号列表的条件
 */
public record AdminUserQuery(
        @Size(max = 100, message = "搜索关键字不能超过100个字符")
        String keyword,

        SystemRole role,

        @Positive(message = "页码必须大于0")
        Integer pageNum,

        @Positive(message = "每页数量必须大于0")
        @Max(value = 100, message = "每页数量不能超过100")
        Integer pageSize
) {

    private static final int DEFAULT_PAGE_NUM = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;

    public AdminUserQuery {
        pageNum = pageNum == null ? DEFAULT_PAGE_NUM : pageNum;
        pageSize = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
    }

    public AdminUserQuery withKeyword(String normalizedKeyword) {
        return new AdminUserQuery(normalizedKeyword, role, pageNum, pageSize);
    }

    public long offset() {
        return (long) (pageNum - 1) * pageSize;
    }
}
