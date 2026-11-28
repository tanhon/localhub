package com.localhub.waitlist.service;


/**
 *  候补名额分配服务
 */
public interface WaitlistAllocationService {

    /**
     *  尝试为指定场次的一名候补用户转正
     *
     * @param sessionId 场次ID
     * @return 成功生成一条预约订单返回true，当前无需转正则返回false
     */
    boolean allocateOne(Long sessionId);

}
