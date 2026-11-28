package com.localhub.hotreservation.domain;

/** 旧消费者已被接管，必须停止重试，不能继续提交业务事务。 */
public class HotConsumerFencedException extends IllegalStateException {
    public HotConsumerFencedException() {
        super("消费者代次已失效");
    }
}
