package com.localhub.common.response;

import java.util.List;
import java.util.Objects;

/**
 * 分页查询统一响应结构
 *
 * @param total 数据总数
 * @param totalPages 总页数
 * @param pageNum 当前页码
 * @param pageSize 每页数量
 * @param records 当前页数据
 * @param <T> 当前页数据类型
 */
public record PageResponse<T>(
        long total,
        long totalPages,
        int pageNum,
        int pageSize,
        List<T> records
) {

    /**
     * 保护分页结果中的列表，避免外部修改响应内容
     */
    public PageResponse {
        records = List.copyOf(Objects.requireNonNull(records, "records不能为空"));
    }

    /**
     * 根据总数和当前页数据创建分页响应
     *
     * @param total 数据总数
     * @param pageNum 当前页码
     * @param pageSize 每页数量
     * @param records 当前页数据
     * @param <T> 当前页数据类型
     * @return 分页响应
     */
    public static <T> PageResponse<T> of(
            long total,
            int pageNum,
            int pageSize,
            List<T> records) {
        long totalPages = total == 0 ? 0 : (total + pageSize - 1) / pageSize;
        return new PageResponse<>(total, totalPages, pageNum, pageSize, records);
    }
}
