package com.localhub.waitlist.service.impl;

import com.localhub.common.response.PageResponse;
import com.localhub.waitlist.domain.WaitlistAllocationFailureCode;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import com.localhub.waitlist.mapper.WaitlistAllocationFailureMapper;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import org.springframework.amqp.core.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 关联主消费者留下的失败原因与 RabbitMQ 发来的死信 */
@Service
public class WaitlistAllocationFailureServiceImpl implements WaitlistAllocationFailureService {

    private final WaitlistAllocationFailureMapper mapper;

    public WaitlistAllocationFailureServiceImpl(WaitlistAllocationFailureMapper mapper) {
        this.mapper = mapper;
    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordCause(
            Message message,
            UUID eventId,
            WaitlistAllocationFailureCode code,
            RuntimeException failure
    ) {
        String source = message.getMessageProperties().getConsumerQueue();

        mapper.saveCause(
                fingerprint(message, source),
                eventId == null ? eventIdFromHeader(message) : eventId.toString(),
                source,
                code.name(),
                failure.getClass().getSimpleName()
        );
    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void archive(Message message) {
        // 获取x-death头集合
        var history = message.getMessageProperties().getXDeathHeader();

        var death = history == null || history.isEmpty() ? null : history.getFirst();

        String source = death == null ? null : Objects.toString(death.get("queue"), null);

        String reason = death == null ? "UNKNOWN" : Objects.toString(death.get("reason"), "UNKNOWN");

        mapper.archive(fingerprint(message, source), eventIdFromHeader(message), source, reason);
    }


    /**
     *  {@inheritDoc}
     */
    @Override
    public PageResponse<AdminWaitlistFailureResponse> listArchived(AdminWaitlistFailureQuery query) {
        String eventId = query.eventId() == null ? null : query.eventId().toString();

        long total = mapper.countArchived(eventId);

        var records = total == 0 ? List.<AdminWaitlistFailureResponse>of()
                : mapper.listArchived(eventId, query.offset(), query.pageSize());

        return PageResponse.of(total, query.pageNum(), query.pageSize(), records);
    }

    // 从信息中获取消息ID
    private static String eventIdFromHeader(Message message) {
        String messageId = message.getMessageProperties().getMessageId();

        if (messageId == null) return null;

        try {
            return UUID.fromString(messageId).toString();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    // 用主队列、消息 ID 和原始正文计算 SHA-256 摘要，作为失败记录的去重键
    // 主监听器与死信监听器用同样的输入定位同一行，数据库只保存摘要，不保存正文
    private static String fingerprint(Message message, String source) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");

            digest.update(Objects.toString(source, "").getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(Objects.toString(message.getMessageProperties().getMessageId(), "")
                    .getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);

            return HexFormat.of().formatHex(digest.digest(message.getBody()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK缺少SHA-256", e);
        }
    }
}
