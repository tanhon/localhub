package com.localhub.notification.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.localhub.activitychange.domain.ActivityChange;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.PageResponse;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.dto.NotificationListItemResponse;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.mapper.NotificationMapper;
import com.localhub.notification.service.NotificationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 站内通知业务实现，负责组织通知内容并保存
 *
 *
 */
@Service
public class NotificationServiceImpl implements NotificationService {
    /** {@inheritDoc} */
    @Override
    @Transactional
    public void createReservationConfirmed(Long userId, Long orderId, String activityTitle, LocalDateTime occurredAt) {
        String key = "RESERVATION_CONFIRMED:" + orderId;
        Notification existing = notificationMapper.selectOne(new LambdaQueryWrapper<Notification>().eq(Notification::getDedupKey, key));
        if (existing != null) {
            if (!Objects.equals(existing.getUserId(), userId) || !Objects.equals(existing.getBizId(), orderId))
                throw new IllegalStateException("预约通知业务关联不一致");
            return;
        }
        Notification notification = new Notification();
        notification.setUserId(userId); notification.setType("RESERVATION_CONFIRMED");
        notification.setTitle("预约成功"); notification.setContent("您预约的活动" + activityTitle + "已确认，请查看预约详情");
        notification.setBizType("RESERVATION_ORDER"); notification.setBizId(orderId); notification.setDedupKey(key);
        notification.setIsRead(0); notification.setOccurredAt(occurredAt);
        notification.setCreatedAt(LocalDateTime.now(clock)); notification.setUpdatedAt(LocalDateTime.now(clock));
        if (notificationMapper.insert(notification) != 1) throw new IllegalStateException("预约通知未保存");
    }

    private final NotificationMapper notificationMapper;
    private final Clock clock;

    /**
     * 注入通知数据访问接口与时间来源
     *
     * @param notificationMapper 通知数据访问接口
     * @param clock              与其他业务共用的时间来源
     */
    public NotificationServiceImpl(
            NotificationMapper notificationMapper,
            Clock clock
    ) {
        this.notificationMapper = notificationMapper;
        this.clock = clock;
    }

    /**
     * {@inheritDoc}
     *
     */
    @Override
    @Transactional
    public void createWaitlistSuccess(
            Long userId,
            Long waitlistId,
            Long orderId,
            String activityTitle
    ) {
        createWaitlistSuccess(
                userId,
                waitlistId,
                orderId,
                activityTitle,
                LocalDateTime.ofInstant(
                        clock.instant().truncatedTo(ChronoUnit.MILLIS),
                        ZoneOffset.UTC
                )
        );
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void createWaitlistSuccess(
            Long userId,
            Long waitlistId,
            Long orderId,
            String activityTitle,
            LocalDateTime occurredAt
    ) {
        if (occurredAt == null) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "通知缺少业务发生时间"
            );
        }

        String dedupKey = "WAITLIST_SUCCESS:" + waitlistId;

        Notification existing = notificationMapper.selectOne(
                new LambdaQueryWrapper<Notification>()
                        .eq(
                                Notification::getDedupKey,
                                dedupKey
                        )
        );

        // 去重标识相同
        if (existing != null) {
            // 进一步确认通知属于同一个用户和预约订单
            boolean sameBusiness =
                    Objects.equals(
                            existing.getUserId(),
                            userId
                    )
                            && Objects.equals(
                                    existing.getBizId(),
                                    orderId
                            )
                            && "RESERVATION_ORDER".equals(existing.getBizType())
                            && "WAITLIST_SUCCESS".equals(existing.getType());

            if (!sameBusiness) {
                throw new BusinessException(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        "已有通知与候补成功事件的业务关联不一致"
                );
            }

            // 不重复插入
            return;
        }

        LocalDateTime now = LocalDateTime.now(clock);

        Notification notification = new Notification();

        // 接受通知的用户和通知内容
        notification.setUserId(userId);
        notification.setType("WAITLIST_SUCCESS");
        notification.setTitle("候补成功");
        notification.setContent("您候补的活动" + activityTitle
                + "已预约成功，请查看预约详情"
        );

        // 点击通知后，目标对象是新生成的预约订单
        notification.setBizType("RESERVATION_ORDER");
        notification.setBizId(orderId);

        // 同一条候补的成功时间使用指定的唯一标识
        notification.setDedupKey(dedupKey);

        // 新通知设置未读
        notification.setIsRead(0);
        notification.setOccurredAt(occurredAt);
        notification.setCreatedAt(now);
        notification.setUpdatedAt(now);

        int insertedRows = notificationMapper.insert(notification);
        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "候补成功通知保存失败"
            );
        }

    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void createActivityChanged(
            Long userId,
            ActivityChange change,
            String activityTitle,
            List<String> fields,
            LocalDateTime previousSessionStart
    ) {
        String dedupKey = "ACTIVITY_CHANGED:" + change.getId() + ":" + userId;
        Notification existing = notificationMapper.selectOne(
                new LambdaQueryWrapper<Notification>().eq(
                        Notification::getDedupKey,
                        dedupKey
                )
        );

        // 已写入的活动变更通知记录，如果一致则返回，不重复写入
        if (existing != null) {
            if (!Objects.equals(
                    existing.getUserId(),
                    userId
                )
                    || !Objects.equals(
                            existing.getBizId(),
                            change.getActivityId()
                    )
                    || !"ACTIVITY".equals(existing.getBizType())
                    || !"ACTIVITY_CHANGED".equals(existing.getType())) {
                throw new BusinessException(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        "活动变更通知去重记录不一致"
                );
            }

            return;
        }

        String changedItems = fields.stream().map(field -> switch (field) {
            case "TITLE" -> "活动名称";
            case "VENUE" -> "举办场馆";
            case "START_TIME" -> "开始时间";
            case "END_TIME" -> "结束时间";
            case "LOCATION_DETAIL" -> "内部位置";
            default -> throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "未知的活动变更字段"
            );
        }).distinct().collect(Collectors.joining("、"));

        String sessionHint = change.getSessionId() == null ? ""
                : "的场次#" + change.getSessionId() + "（原开始时间：" + previousSessionStart + "）";
        LocalDateTime now = LocalDateTime.now(clock);
        Notification notification = new Notification();

        notification.setUserId(userId);
        notification.setType("ACTIVITY_CHANGED");
        notification.setTitle("活动安排变更");
        notification.setContent("历史变更记录：活动「" + activityTitle + "」" + sessionHint
                + "已调整，涉及：" + changedItems
                + "。请查看活动详情中的最新安排");
        notification.setBizType("ACTIVITY");
        notification.setBizId(change.getActivityId());
        notification.setDedupKey(dedupKey);
        notification.setIsRead(0);
        notification.setOccurredAt(change.getOccurredAt());
        notification.setCreatedAt(now);
        notification.setUpdatedAt(now);

        if (notificationMapper.insert(notification) != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动变更通知保存失败"
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public PageResponse<NotificationListItemResponse> listNotifications(
            Long userId,
            NotificationQuery query
    ) {

        if (userId == null || userId <= 0) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "请先登录"
            );
        }

        if (query == null
                || query.pageNum() < 1
                || query.pageSize() < 1
                || query.pageSize() > 100
        ) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "分页参数不合法"
            );
        }

        Integer isRead = query.isRead();
        if (isRead != null && (isRead < 0 || isRead > 1)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "已读状态只能是0或1"
            );
        }

        // 统计当前用户符合筛选条件的总数
        long total = notificationMapper.countForUser(
                userId,
                query
        );

        // 没有数据或已经超出末页时，不再查询列表
        if (query.offset() >= total) {
            return PageResponse.of(
                    total,
                    query.pageNum(),
                    query.pageSize(),
                    List.of()
            );
        }

        List<Notification> notifications = notificationMapper.selectPageForUser(
                userId,
                query,
                query.offset()
        );

        var records = notifications.stream()
                .map(this::toListItemResponse)
                .toList();

        return PageResponse.of(
                total,
                query.pageNum(),
                query.pageSize(),
                records
        );

    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long countUnread(Long userId) {
        validateUserId(userId);
        return notificationMapper.countUnreadForUser(userId);
    }


    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public void markRead(
            Long userId,
            Long notificationId
    ) {
        validateUserId(userId);

        if (notificationId == null || notificationId <= 0) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "通知ID必须大于0"
            );
        }

        LocalDateTime now = LocalDateTime.now(clock);

        int updatedRows = notificationMapper.markOwnedUnreadAsRead(
                userId,
                notificationId,
                now
        );

        if (updatedRows == 1) {
            return;
        }

        // 如果更新返回0，可能是通知已经读过
        Notification notification = notificationMapper.selectOwnedById(
                userId,
                notificationId
        );

        if (notification == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "通知不存在"
            );
        }

        // 通知已经已读，重复请求直接返回
        if (Integer.valueOf(1).equals(notification.getIsRead())) {
            return;
        }

        // 没有更新成功，不能确认已经已读
        throw new BusinessException(
                ErrorCode.CONFLICT,
                "通知状态发生变化，请刷新后重试"
        );

    }

    /**
     * 防御性检查调用方传入的用户ID格式，不承担JWT验签或资源归属校验
     */
    private void validateUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "请先登录"
            );
        }
    }

    /**
     * 将通知实体转换为列表展示数据
     */
    private NotificationListItemResponse toListItemResponse(
            Notification notification) {
        return new NotificationListItemResponse(
                notification.getId(),
                notification.getType(),
                notification.getTitle(),
                notification.getContent(),
                notification.getBizType(),
                notification.getBizId(),
                notification.getIsRead(),
                notification.getReadAt(),
                notification.getCreatedAt(),
                notification.getOccurredAt() == null ? notification.getCreatedAt()
                        : notification.getOccurredAt().atOffset(ZoneOffset.UTC)
                        .atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDateTime()
        );
    }


}
