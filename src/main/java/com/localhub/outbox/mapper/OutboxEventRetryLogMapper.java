package com.localhub.outbox.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.outbox.domain.OutboxEventRetryLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * 人工重试操作记录的数据访问接口
 */
@Mapper
public interface OutboxEventRetryLogMapper extends BaseMapper<OutboxEventRetryLog> {


}