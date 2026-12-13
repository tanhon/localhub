# 创建用户表
create table if not exists app_user
(
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT "用户ID",

    email         VARCHAR(255) NOT NULL COMMENT '登录邮箱',

    password_hash VARCHAR(255) NOT NULL COMMENT '密码',

    auth_version BIGINT NOT NULL DEFAULT 0 COMMENT '账号令牌版本',

    display_name  VARCHAR(64)  NOT NULL COMMENT '用户显示名称',
    avatar_url    VARCHAR(500) NULL COMMENT '头像地址',

    system_role   VARCHAR(20)  NOT NULL DEFAULT 'USER'
        COMMENT '系统角色：USER普通用户，ORGANIZER活动主办方，ADMIN系统管理员',

    status        VARCHAR(20)  NOT NULL DEFAULT 'ENABLED'
        COMMENT '账号状态：ENABLED正常，DISABLED禁用',

    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (id),

    CONSTRAINT uk_app_user_email
        UNIQUE (email),

    CONSTRAINT uk_app_user_display_name
        UNIQUE (display_name),

    CONSTRAINT chk_app_user_role
        CHECK (system_role IN ('USER', 'ORGANIZER', 'ADMIN')),

    CONSTRAINT chk_app_user_status
        CHECK (status IN ('ENABLED', 'DISABLED'))

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '用户账号表';

CREATE TRIGGER IF NOT EXISTS app_user_auth_version_update
BEFORE
    UPDATE ON app_user FOR EACH ROW
    SET NEW.auth_version = OLD.auth_version + IF(
        BINARY NEW.password_hash <> BINARY OLD.password_hash
        OR BINARY NEW.system_role <> BINARY OLD.system_role
        OR BINARY NEW.status <> BINARY OLD.status, 1, 0);

# 创建令牌撤销记录表
CREATE TABLE IF NOT EXISTS auth_revoked_token
(
    jti        CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '已撤销令牌的UUID编号',

    user_id    BIGINT                                         NOT NULL
        COMMENT '令牌所属用户ID',

    expires_at DATETIME(3)                                    NOT NULL
        COMMENT '令牌原始到期时间，按UTC保存',

    revoked_at DATETIME(3)                                    NOT NULL
        COMMENT '令牌撤销时间，按UTC保存',

    PRIMARY KEY (jti),

    INDEX idx_auth_revoked_token_expires_at (expires_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '访问令牌撤销记录';

# 创建刷新令牌家族表（一次浏览器登录对应一条记录）
CREATE TABLE IF NOT EXISTS auth_refresh_family
(
    family_id          BIGINT      NOT NULL AUTO_INCREMENT
        COMMENT '刷新令牌家族ID',

    user_id            BIGINT      NOT NULL
        COMMENT '所属用户ID',

    auth_version       BIGINT      NOT NULL
        COMMENT '登录时记录的账号令牌版本快照',

    expires_at         DATETIME(3) NOT NULL
        COMMENT '家族绝对到期时间，按UTC保存',

    revoked_at         DATETIME(3) NULL
        COMMENT '家族撤销时间，按UTC保存，NULL表示未撤销',

    current_token_hash BINARY(32)  NOT NULL
        COMMENT '当前唯一有效的刷新令牌SHA-256哈希',

    created_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (family_id),

    CONSTRAINT fk_auth_refresh_family_user
        FOREIGN KEY (user_id) REFERENCES app_user (id),

    INDEX idx_auth_refresh_family_user_id (user_id),
    INDEX idx_auth_refresh_family_expires_at (expires_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '刷新令牌家族表';

# 创建刷新令牌历史哈希表（用于定位家族及检测历史令牌复用）
CREATE TABLE IF NOT EXISTS auth_refresh_token
(
    token_hash BINARY(32)  NOT NULL
        COMMENT '刷新令牌SHA-256哈希',

    family_id  BIGINT      NOT NULL
        COMMENT '所属刷新令牌家族ID',

    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '签发时间',

    PRIMARY KEY (token_hash),

    CONSTRAINT fk_auth_refresh_token_family
        FOREIGN KEY (family_id) REFERENCES auth_refresh_family (family_id)
            ON DELETE CASCADE,

    INDEX idx_auth_refresh_token_family_id (family_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '刷新令牌哈希记录表';

# 创建活动分类表
CREATE TABLE IF NOT EXISTS activity_category
(
    id         BIGINT       NOT NULL AUTO_INCREMENT
        COMMENT '活动分类ID',

    name       VARCHAR(50)  NOT NULL
        COMMENT '分类名称',

    icon_url   VARCHAR(500) NULL
        COMMENT '分类图标地址',

    sort_order INT          NOT NULL DEFAULT 0
        COMMENT '展示顺序，数值越小越靠前',

    status     VARCHAR(20)  NOT NULL DEFAULT 'ENABLED'
        COMMENT '分类状态：ENABLED启用，DISABLED禁用',

    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (id),

    CONSTRAINT uk_activity_category_name
        UNIQUE (name),

    CONSTRAINT chk_activity_category_sort_order
        CHECK (sort_order >= 0),

    CONSTRAINT chk_activity_category_status
        CHECK (status IN ('ENABLED', 'DISABLED')),

    INDEX idx_activity_category_status_sort
        (status, sort_order, id)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '活动分类表';

# 创建场馆表
CREATE TABLE IF NOT EXISTS venue
(
    id            BIGINT       NOT NULL AUTO_INCREMENT
        COMMENT '场馆ID',

    name          VARCHAR(100) NOT NULL
        COMMENT '场馆名称',

    city          VARCHAR(50)  NOT NULL
        COMMENT '所在城市',

    district      VARCHAR(50)  NULL
        COMMENT '所在区县',

    address       VARCHAR(255) NOT NULL
        COMMENT '详细地址',

    description   TEXT         NULL
        COMMENT '场馆介绍',

    contact_phone VARCHAR(30)  NOT NULL
        COMMENT '场馆联系电话',

    status        VARCHAR(20)  NOT NULL DEFAULT 'ENABLED'
        COMMENT '场馆状态：ENABLED启用，DISABLED停用',

    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (id),

    CONSTRAINT chk_venue_status
        CHECK (status IN ('ENABLED', 'DISABLED')),

    INDEX idx_venue_city_status_district
        (city, status, district)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '活动场馆表';

# 创建活动表
CREATE TABLE IF NOT EXISTS activity
(
    id           BIGINT       NOT NULL AUTO_INCREMENT
        COMMENT '活动ID',

    category_id  BIGINT       NOT NULL
        COMMENT '活动分类ID',

    venue_id     BIGINT       NOT NULL
        COMMENT '举办场馆ID',

    creator_id   BIGINT       NOT NULL
        COMMENT '创建活动的用户ID',

    title        VARCHAR(100) NOT NULL
        COMMENT '活动标题',

    summary      VARCHAR(300) NOT NULL
        COMMENT '活动简短介绍',

    description  TEXT         NOT NULL
        COMMENT '活动详细介绍',

    cover_url    VARCHAR(500) NULL
        COMMENT '活动封面地址',

    status       VARCHAR(20)  NOT NULL DEFAULT 'DRAFT'
        COMMENT '活动状态：DRAFT草稿，PUBLISHED已发布，CANCELLED已取消',

    published_at DATETIME(3)  NULL
        COMMENT '活动发布时间',

    created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (id),

    CONSTRAINT chk_activity_status
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'CANCELLED')),

    CONSTRAINT fk_activity_category
        FOREIGN KEY (category_id)
            REFERENCES activity_category (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT fk_activity_venue
        FOREIGN KEY (venue_id)
            REFERENCES venue (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT fk_activity_creator
        FOREIGN KEY (creator_id)
            REFERENCES app_user (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    INDEX idx_activity_status_category_published
        (status, category_id, published_at),

    INDEX idx_activity_venue
        (venue_id),

    INDEX idx_activity_creator
        (creator_id)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '活动表';

# 创建活动场次表
CREATE TABLE IF NOT EXISTS activity_session
(
    id                 BIGINT       NOT NULL AUTO_INCREMENT
        COMMENT '活动场次ID',

    activity_id        BIGINT       NOT NULL
        COMMENT '所属活动ID',

    start_time         DATETIME(3)  NOT NULL
        COMMENT '场次开始时间',

    end_time           DATETIME(3)  NOT NULL
        COMMENT '场次结束时间',

    booking_start_time DATETIME(3)  NOT NULL
        COMMENT '预约开始时间',

    booking_end_time   DATETIME(3)  NOT NULL
        COMMENT '预约结束时间',

    location_detail    VARCHAR(255) NULL
        COMMENT '场馆内部位置、房间或集合点',

    capacity           INT          NOT NULL
        COMMENT '场次总名额',

    remaining_capacity INT          NOT NULL
        COMMENT '当前剩余名额',

    status             VARCHAR(20)  NOT NULL DEFAULT 'SCHEDULED'
        COMMENT '场次状态：SCHEDULED正常安排，CANCELLING取消处理中，CANCELLED已取消',

    created_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (id),

    CONSTRAINT fk_activity_session_activity
        FOREIGN KEY (activity_id)
            REFERENCES activity (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT chk_activity_session_time
        CHECK (start_time < end_time),

    CONSTRAINT chk_activity_session_booking_time
        CHECK (booking_start_time < booking_end_time),

    CONSTRAINT chk_activity_session_booking_before_start
        CHECK (booking_end_time <= start_time),

    CONSTRAINT chk_activity_session_capacity
        CHECK (capacity > 0),

    CONSTRAINT chk_activity_session_remaining_capacity
        CHECK (
            remaining_capacity >= 0
                AND remaining_capacity <= capacity
            ),

    CONSTRAINT chk_activity_session_status
        CHECK (
            status IN (
                       'SCHEDULED',
                       'CANCELLING',
                       'CANCELLED'
                )
            ),

    INDEX idx_activity_session_activity_start
        (activity_id, start_time),

    INDEX idx_activity_session_start_status
        (start_time, status)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '活动场次表';

# Agent 操作账本
CREATE TABLE IF NOT EXISTS agent_action
(
    id                 CHAR(36)    CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '操作UUID',
    user_id            BIGINT       NOT NULL
        COMMENT '操作所属用户ID',
    prepare_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '准备请求幂等键',
    action_type        VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '操作类型',
    session_id         BIGINT       NOT NULL
        COMMENT '目标场次ID',
    target_id          BIGINT       NULL
        COMMENT '取消预约或退出候补的目标记录ID',
    status             VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING'
        COMMENT '操作状态',
    summary_json       JSON         NOT NULL
        COMMENT '确认卡片展示快照',
    result_json        JSON         NULL
        COMMENT '结构化业务执行结果',
    error_code         VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL
        COMMENT '业务错误码',
    error_message      VARCHAR(255) NULL
        COMMENT '业务错误提示',
    hot_request_id     CHAR(36)    CHARACTER SET ascii COLLATE ascii_bin NULL
        COMMENT '热点路径稳定申请号',
    expires_at         DATETIME(3)  NOT NULL
        COMMENT '操作到期时间（UTC）',
    confirmed_at       DATETIME(3)  NULL
        COMMENT '确认时间（UTC）',
    created_at         DATETIME(3)  NOT NULL
        COMMENT '创建时间（UTC）',
    updated_at         DATETIME(3)  NOT NULL
        COMMENT '更新时间（UTC）',

    PRIMARY KEY (id),

    CONSTRAINT uk_agent_action_prepare UNIQUE (user_id, prepare_request_id),

    CONSTRAINT fk_agent_action_user FOREIGN KEY (user_id)
        REFERENCES app_user (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_agent_action_session FOREIGN KEY (session_id)
        REFERENCES activity_session (id) ON DELETE RESTRICT ON UPDATE RESTRICT,

    CONSTRAINT chk_agent_action_type
        CHECK (action_type IN ('RESERVE', 'JOIN_WAITLIST', 'CANCEL_RESERVATION', 'CANCEL_WAITLIST')),
    CONSTRAINT chk_agent_action_target
        CHECK ((action_type IN ('RESERVE', 'JOIN_WAITLIST') AND target_id IS NULL)
            OR (action_type IN ('CANCEL_RESERVATION', 'CANCEL_WAITLIST') AND target_id IS NOT NULL)),
    CONSTRAINT chk_agent_action_status
        CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'REJECTED', 'EXPIRED', 'EXECUTING', 'UNKNOWN')),

    INDEX idx_agent_action_user_created (user_id, created_at, id),
    INDEX idx_agent_action_session_status (session_id, status)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = 'Agent 操作账本';

# 创建预约订单表
CREATE TABLE IF NOT EXISTS reservation_order
(
    id            BIGINT      NOT NULL AUTO_INCREMENT
        COMMENT '预约订单ID',

    user_id       BIGINT      NOT NULL
        COMMENT '预约用户ID',

    session_id    BIGINT      NOT NULL
        COMMENT '活动场次ID',

    status        VARCHAR(20) NOT NULL DEFAULT 'CONFIRMED'
        COMMENT '预约状态：CONFIRMED已确认，CANCELLED已取消，COMPLETED已完成',

    active_marker TINYINT
        GENERATED ALWAYS AS (
            IF(status = 'CONFIRMED', 1, NULL)
            ) STORED
        COMMENT '有效预约唯一标记：CONFIRMED为1，其他状态为NULL',

    reserved_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '预约成功时间',

    cancelled_at  DATETIME(3) NULL
        COMMENT '取消时间',

    created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '记录创建时间',

    updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '记录更新时间',

    PRIMARY KEY (id),

    CONSTRAINT uk_reservation_order_active
        UNIQUE (user_id, session_id, active_marker),

    CONSTRAINT fk_reservation_order_user
        FOREIGN KEY (user_id)
            REFERENCES app_user (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT fk_reservation_order_session
        FOREIGN KEY (session_id)
            REFERENCES activity_session (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT chk_reservation_order_status
        CHECK (
            status IN ('CONFIRMED', 'CANCELLED', 'COMPLETED')
            ),

    CONSTRAINT chk_reservation_order_cancelled_at
        CHECK (
            (status = 'CANCELLED' AND cancelled_at IS NOT NULL)
                OR
            (status <> 'CANCELLED' AND cancelled_at IS NULL)
            ),

    INDEX idx_reservation_order_user_status_created
        (user_id, status, created_at),

    INDEX idx_reservation_order_session_status
        (session_id, status)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '活动预约订单表';

# 创建候补订单表
CREATE TABLE IF NOT EXISTS waitlist_entry
(
    id                   BIGINT       NOT NULL AUTO_INCREMENT
        COMMENT '候补记录ID',

    user_id              BIGINT       NOT NULL
        COMMENT '申请候补的用户ID',

    session_id           BIGINT       NOT NULL
        COMMENT '候补的活动场次ID',

    reservation_order_id BIGINT       NULL
        COMMENT '候补成功后生成的预约订单ID',

    status               VARCHAR(20)  NOT NULL DEFAULT 'WAITING'
        COMMENT '候补状态：WAITING候补中，SUCCESS成功，FAILED失败，CANCELLED已取消，EXPIRED已失效',

    joined_at            DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '加入候补时间',

    processed_at         DATETIME(3)  NULL
        COMMENT '候补处理完成时间',

    failure_reason       VARCHAR(255) NULL
        COMMENT '候补失败原因',

    active_marker        TINYINT
        GENERATED ALWAYS AS (
            IF(status = 'WAITING', 1, NULL)
            ) STORED
        COMMENT '正在候补标记，用于防止重复候补',

    created_at           DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '记录创建时间',

    updated_at           DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '记录更新时间',

    PRIMARY KEY (id),

    CONSTRAINT uk_waitlist_entry_active
        UNIQUE (user_id, session_id, active_marker),

    CONSTRAINT uk_waitlist_entry_reservation_order
        UNIQUE (reservation_order_id),

    CONSTRAINT fk_waitlist_entry_user
        FOREIGN KEY (user_id)
            REFERENCES app_user (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT fk_waitlist_entry_session
        FOREIGN KEY (session_id)
            REFERENCES activity_session (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT fk_waitlist_entry_reservation_order
        FOREIGN KEY (reservation_order_id)
            REFERENCES reservation_order (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    CONSTRAINT chk_waitlist_entry_status
        CHECK (
            status IN (
                       'WAITING',
                       'SUCCESS',
                       'FAILED',
                       'CANCELLED',
                       'EXPIRED'
                )
            ),

    CONSTRAINT chk_waitlist_entry_process_state
        CHECK (
            (
                status = 'WAITING'
                    AND processed_at IS NULL
                    AND reservation_order_id IS NULL
                )
                OR
            (
                status = 'SUCCESS'
                    AND processed_at IS NOT NULL
                    AND reservation_order_id IS NOT NULL
                )
                OR
            (
                status IN ('FAILED', 'CANCELLED', 'EXPIRED')
                    AND processed_at IS NOT NULL
                    AND reservation_order_id IS NULL
                )
            ),

    CONSTRAINT chk_waitlist_entry_failure_reason
        CHECK (
            (
                status = 'FAILED'
                    AND failure_reason IS NOT NULL
                )
                OR
            (
                status <> 'FAILED'
                    AND failure_reason IS NULL
                )
            ),

    INDEX idx_waitlist_entry_session_queue
        (session_id, status, joined_at, id),

    INDEX idx_waitlist_entry_user_status
        (user_id, status, created_at)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '活动候补记录表';

# 创建通知表
CREATE TABLE IF NOT EXISTS notification
(
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '通知ID',

    user_id     BIGINT        NOT NULL COMMENT '接收通知的用户ID',

    type        VARCHAR(30)   NOT NULL COMMENT '通知类型，例如 WAITLIST_SUCCESS',

    title       VARCHAR(100)  NOT NULL COMMENT '通知标题',

    content     VARCHAR(1000) NOT NULL COMMENT '通知正文',

    -- 预留的业务关联字段
    -- 第一版可以关联候补记录，以后可以关联活动、预约订单、主办方申请等
    biz_type    VARCHAR(30)   NULL COMMENT '关联业务类型',

    biz_id      BIGINT        NULL COMMENT '关联业务数据ID',

    -- 用于防止同一业务重复发送相同通知
    dedup_key   VARCHAR(100)  NOT NULL COMMENT '通知防重复标识',

    is_read     TINYINT       NOT NULL DEFAULT 0 COMMENT '是否已读：0未读，1已读',

    read_at     DATETIME(3)   NULL COMMENT '阅读时间',

    occurred_at DATETIME(3)   NOT NULL COMMENT '业务发生时间，按UTC保存，重试时不改变',

    created_at  DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        COMMENT '创建时间',

    updated_at  DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3)
        COMMENT '更新时间',

    PRIMARY KEY (id),

    -- 同一个业务事件只生成一次通知
    CONSTRAINT uk_notification_dedup_key
        UNIQUE (dedup_key),

    -- 通知必须属于一个真实用户
    CONSTRAINT fk_notification_user
        FOREIGN KEY (user_id)
            REFERENCES app_user (id)
            ON DELETE RESTRICT
            ON UPDATE RESTRICT,

    -- 限制已读状态只能是0或1
    CONSTRAINT chk_notification_is_read
        CHECK (is_read IN (0, 1)),

    -- 未读时不能有阅读时间；已读时必须有阅读时间
    CONSTRAINT chk_notification_read_state
        CHECK (
            (is_read = 0 AND read_at IS NULL)
                OR
            (is_read = 1 AND read_at IS NOT NULL)
            ),

    -- biz_type和biz_id要么同时为空，要么同时有值
    CONSTRAINT chk_notification_biz_reference
        CHECK (
            (biz_type IS NULL AND biz_id IS NULL)
                OR
            (biz_type IS NOT NULL AND biz_id IS NOT NULL)
            ),

    -- 查询某个用户的未读通知列表
    INDEX idx_notification_user_read_created
        (user_id, is_read, created_at),

    INDEX idx_notification_user_occurred (user_id, occurred_at, id),
    INDEX idx_notification_user_read_occurred (user_id, is_read, occurred_at, id),

    -- 根据业务对象查找通知
    INDEX idx_notification_biz
        (biz_type, biz_id)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '站内通知表';

-- 重要变更只追加记录，业务代码不更新或删除这些历史内容
CREATE TABLE IF NOT EXISTS activity_change
(
    id             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '变更记录ID',
    activity_id    BIGINT       NOT NULL COMMENT '所属活动ID',
    session_id     BIGINT       NULL COMMENT '单场次变更时填写，活动级变更为空',
    operator_id    BIGINT       NOT NULL COMMENT '从已验证JWT获取的管理员ID',
    reason         VARCHAR(200) NOT NULL COMMENT '变更原因',
    changed_fields JSON         NOT NULL COMMENT '实际发生变化的字段名称列表',
    before_data    JSON         NOT NULL COMMENT '修改前的名称、场馆和场次安排',
    after_data     JSON         NOT NULL COMMENT '修改后的名称、场馆和场次安排',
    occurred_at    DATETIME(3)  NOT NULL COMMENT '业务发生时间，按UTC保存',
    PRIMARY KEY (id),
    INDEX idx_activity_change_activity (activity_id, occurred_at, id),
    INDEX idx_activity_change_session (session_id, occurred_at, id),
    CONSTRAINT chk_activity_change_reason CHECK (CHAR_LENGTH(TRIM(reason)) BETWEEN 1 AND 200)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '已发布活动的重要变更记录';

-- Outbox事件表
CREATE TABLE IF NOT EXISTS outbox_event
(
    id                    CHAR(36) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL
        COMMENT '事件ID，由服务端生成UUID',

    event_type            VARCHAR(50) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL
        COMMENT '事件类型，例如WAITLIST_SUCCESS',

    dedup_key             VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '业务去重标识，例如WAITLIST_SUCCESS:300',

    payload               JSON                                               NOT NULL
        COMMENT '处理事件所需的数据，不保存密码或令牌',

    status                VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin
                                                                             NOT NULL DEFAULT 'PENDING'
        COMMENT 'PENDING待处理，DONE已完成，DEAD停止自动重试',

    retry_count           INT                                                NOT NULL DEFAULT 0
        COMMENT '已记录的处理失败次数',

    next_retry_at         DATETIME(3)                                        NOT NULL
        COMMENT '最早允许处理时间，按UTC保存',

    last_error            VARCHAR(1000)                                      NULL
        COMMENT '最近一次处理失败摘要，不保存敏感信息',

    processing_attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin     NULL
        COMMENT '当前本地通知处理的领取标识',
    processing_lease_until DATETIME(3)                                       NULL
        COMMENT '当前本地通知领取的到期时间，按UTC保存',

    publish_status        VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin  NULL     DEFAULT NULL
        COMMENT 'NULL不经MQ发布，READY待发布，PUBLISHING发布中，CONFIRMED已确认，DEAD停止自动发布',
    publish_attempt_id    CHAR(36) CHARACTER SET ascii COLLATE ascii_bin     NULL
        COMMENT '当前发布领取标识，每次重新领取时更新',
    publish_lease_until   DATETIME(3)                                        NULL
        COMMENT '当前发布领取的到期时间，按UTC保存',
    next_publish_at       DATETIME(3)                                        NULL
        COMMENT '下一次允许领取待发布事件的时间，按UTC保存',
    publish_attempt_count INT UNSIGNED                                       NOT NULL DEFAULT 0
        COMMENT '发布领取次数，包含领取后未实际发送的尝试',
    publish_last_error    VARCHAR(1000)                                      NULL
        COMMENT '最近一次发布失败摘要，不保存敏感信息',

    processed_at          DATETIME(3)                                        NULL
        COMMENT '处理完成时间，按UTC保存',

    created_at            DATETIME(3)                                        NOT NULL
        COMMENT '事件创建时间，按UTC保存',

    updated_at            DATETIME(3)                                        NOT NULL
        COMMENT '事件最后更新时间，按UTC保存',

    PRIMARY KEY (id),

    CONSTRAINT uk_outbox_event_dedup_key
        UNIQUE (dedup_key),

    INDEX idx_outbox_event_pending
        (status, next_retry_at, created_at, id),
    INDEX idx_outbox_publish_ready
        (publish_status, next_publish_at, id),
    INDEX idx_outbox_publish_lease
        (publish_status, publish_lease_until, id),

    CONSTRAINT chk_outbox_event_status
        CHECK (status IN ('PENDING', 'DONE', 'DEAD')),

    CONSTRAINT chk_outbox_event_retry_count
        CHECK (retry_count >= 0),
    CONSTRAINT chk_outbox_event_publish_status
        CHECK (publish_status IS NULL OR publish_status IN ('READY', 'PUBLISHING', 'CONFIRMED', 'DEAD'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = '可靠异步处理的待办事件';

-- 人工重试记录表
CREATE TABLE IF NOT EXISTS outbox_event_retry_log
(
    id                   CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '本次人工重试请求ID，同一次请求重复提交时复用',

    event_id             CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        COMMENT '被恢复的Outbox事件ID',

    operator_id          BIGINT UNSIGNED                                NOT NULL
        COMMENT '发起操作的管理员ID，从已验证JWT中获取',

    reason               VARCHAR(200)                                   NOT NULL
        COMMENT '人工重试理由',

    action               VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'EVENT_RETRY'
        COMMENT '人工操作类型：EVENT_RETRY/PUBLICATION_RETRY/DEAD_LETTER_RECOVERY',

    previous_retry_count INT                                            NOT NULL
        COMMENT '恢复前的处理失败次数、发布领取次数或可恢复死信归档数',

    previous_error       VARCHAR(1000)                                  NULL
        COMMENT '恢复前的最近失败摘要',

    created_at           DATETIME(3)                                    NOT NULL
        COMMENT '操作登记时间，按UTC保存',

    PRIMARY KEY (id),

    INDEX idx_outbox_retry_log_event (event_id, created_at),

    CONSTRAINT chk_outbox_retry_log_previous_count
        CHECK (previous_retry_count >= 0),
    CONSTRAINT chk_outbox_retry_log_action
        CHECK (action IN ('EVENT_RETRY', 'PUBLICATION_RETRY', 'DEAD_LETTER_RECOVERY'))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
    COMMENT = 'Outbox人工重试操作记录';

CREATE TABLE IF NOT EXISTS waitlist_allocation_failure
(
    failure_key      CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '来源队列、消息ID和原始正文的SHA-256摘要，用于去重',
    event_id         CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '可识别的Outbox事件ID',
    source_queue     VARCHAR(255) NULL COMMENT '来源主队列，缺少死信头时可为空',
    failure_code     VARCHAR(40) NULL COMMENT '主消费者捕获的应用失败分类',
    exception_type   VARCHAR(128) NULL COMMENT '只记录异常类型，不保存原始异常消息',
    broker_reason    VARCHAR(32) NULL COMMENT 'RabbitMQ转入死信的原因',
    dead_lettered_at DATETIME(3) NULL COMMENT '首次归档时间，按UTC保存；NULL表示尚未确认进入死信',

    PRIMARY KEY (failure_key),
    INDEX idx_waitlist_failure_archived (dead_lettered_at, failure_key),
    INDEX idx_waitlist_failure_event (event_id, dead_lettered_at, failure_key)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = '候补分配失败原因及死信归档';

-- 热点预约控制与申请结果
CREATE TABLE IF NOT EXISTS hot_session_control (
    session_id BIGINT NOT NULL PRIMARY KEY COMMENT '热点场次ID，关联活动场次',
    -- PENDING 待预热、INITIALIZING 正在准备、READY 可受理。
    -- DRAINING 停止新增并排空已有申请，遇到对应屏障后进入 PAUSED。
    -- 恢复排空走 RECOVERY_DRAINING → RECOVERED，然后可以推进代次重建。
    -- 移除走 REMOVAL_DRAINING → DISABLING → DISABLED，达到清理条件后还会经历 RETIRING → RETIRED。
    phase VARCHAR(20) NOT NULL DEFAULT 'INITIALIZING' COMMENT '热点流程当前阶段，如初始化、可受理、排空或暂停',
    generation BIGINT NOT NULL DEFAULT 1 COMMENT '场次受理状态的代次，恢复或重新启用时递增',
    consumer_fence BIGINT NOT NULL DEFAULT 0 COMMENT '活跃消费者接管编号，每次接管递增，用于拒绝旧消费者写入',
    processed_offset BIGINT NOT NULL DEFAULT -1 COMMENT '最后已提交处理的Stream偏移量，-1表示尚未处理',
    barrier_id VARCHAR(36) NULL COMMENT '本次排空屏障的命令ID，用于匹配对应的屏障消息',
    barrier_after BIGINT NOT NULL DEFAULT 0 COMMENT '允许发送排空屏障的最早时间，Unix毫秒时间戳',
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '控制行最后更新时间',
    CONSTRAINT fk_hot_session FOREIGN KEY (session_id) REFERENCES activity_session(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS hot_command_result (
    session_id BIGINT NOT NULL COMMENT '命令所属的热点场次ID',
    request_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '本次命令的申请号，同一操作重试时复用',
    user_id BIGINT NOT NULL COMMENT '发起命令的用户ID，系统维护命令使用0',
    command_type VARCHAR(24) NOT NULL COMMENT '命令类型，如预约、取消预约、加入候补、退出候补或维护',
    target_id BIGINT NULL COMMENT '提交命令时指定的订单或候补记录ID，可为空',
    generation BIGINT NOT NULL COMMENT '命令提交时所属的场次受理代次',
    stream_offset BIGINT NOT NULL COMMENT '命令在该场次Stream中的偏移量',
    status VARCHAR(20) NOT NULL COMMENT '命令处理终态，SUCCEEDED或FAILED',
    reason VARCHAR(255) NULL COMMENT '命令处理失败的原因，成功时为空',
    business_id BIGINT NULL COMMENT '命令处理成功后关联的订单或候补记录ID，可为空',
    remaining_capacity INT NOT NULL COMMENT '命令处理后的场次数据库余量，用于同步Redis',
    waiting_count BIGINT NOT NULL COMMENT '命令处理后的有效候补人数，用于同步Redis',
    redis_synced BOOLEAN NOT NULL DEFAULT FALSE COMMENT 'Redis结算处理标记，结算成功或旧代次结果无需再结算时置为TRUE',
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '命令结果写入数据库的时间',
    PRIMARY KEY (session_id, request_id),
    UNIQUE KEY uk_hot_result_offset (session_id, stream_offset),
    KEY idx_hot_result_sync (redis_synced, session_id, stream_offset),
    CONSTRAINT fk_hot_result_session FOREIGN KEY (session_id) REFERENCES hot_session_control(session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS rule_sync_cursor (
    id TINYINT PRIMARY KEY CHECK (id = 1),
    current_revision BIGINT NOT NULL DEFAULT 0,
    last_synced_revision BIGINT NOT NULL DEFAULT 0,
    active_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CHECK (last_synced_revision >= 0 AND current_revision >= last_synced_revision),
    CHECK (active_task_id IS NULL OR current_revision > last_synced_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO rule_sync_cursor (id, current_revision, last_synced_revision) VALUES (1, 0, 0);

CREATE TABLE IF NOT EXISTS rule_document (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    title VARCHAR(160) NOT NULL,
    status VARCHAR(16) NOT NULL,
    active_version_id BIGINT NULL,
    latest_version_no INT NOT NULL,
    draft_replays JSON NOT NULL DEFAULT (JSON_OBJECT()) COMMENT '相同正文复用旧版本时记录请求与版本的对应关系',
    created_by BIGINT NOT NULL,
    updated_by BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    CHECK (doc_id REGEXP '^[a-z0-9][a-z0-9_-]*$' AND CHAR_LENGTH(title) > 0),
    CHECK (latest_version_no > 0 AND JSON_TYPE(draft_replays) = 'OBJECT'),
    CHECK ((status = 'ACTIVE' AND active_version_id IS NOT NULL) OR
           (status IN ('DRAFT_ONLY','ARCHIVED') AND active_version_id IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS rule_document_version (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    title VARCHAR(160) NOT NULL,
    markdown_content MEDIUMTEXT NOT NULL,
    content_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    chunk_count INT NOT NULL,
    chunk_manifest_json JSON NOT NULL,
    status VARCHAR(16) NOT NULL,
    active_marker TINYINT GENERATED ALWAYS AS (IF(status = 'ACTIVE', 1, NULL)) STORED,
    rollback_from_version_no INT NULL,
    created_by BIGINT NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    request_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE (document_id, version_no),
    UNIQUE (document_id, active_marker),
    UNIQUE (created_by, request_id),
    FOREIGN KEY (document_id) REFERENCES rule_document(id),
    CHECK (version_no > 0 AND CHAR_LENGTH(title) > 0),
    CHECK (OCTET_LENGTH(markdown_content) BETWEEN 1 AND 65536),
    CHECK (content_sha256 REGEXP '^[0-9a-f]{64}$'),
    CHECK (chunk_count BETWEEN 1 AND 128 AND JSON_TYPE(chunk_manifest_json) = 'ARRAY'
           AND JSON_LENGTH(chunk_manifest_json) = chunk_count),
    CHECK (status IN ('DRAFT','PUBLISHING','ACTIVE','SUPERSEDED','FAILED','CANCELLED')),
    CHECK ((rollback_from_version_no IS NULL AND request_id IS NOT NULL AND request_sha256 IS NOT NULL
            AND request_sha256 REGEXP '^[0-9a-f]{64}$') OR
           (rollback_from_version_no IS NOT NULL AND rollback_from_version_no BETWEEN 1 AND version_no - 1
            AND request_id IS NULL AND request_sha256 IS NULL AND status <> 'DRAFT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS rule_sync_task (
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    sync_revision BIGINT NOT NULL UNIQUE,
    base_revision BIGINT NOT NULL,
    operation_type VARCHAR(16) NOT NULL,
    document_id BIGINT NULL,
    target_version_id BIGINT NULL,
    status VARCHAR(16) NOT NULL,
    snapshot_manifest_json JSON NOT NULL,
    snapshot_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    index_profile VARCHAR(255) NOT NULL,
    point_manifest_json JSON NULL,
    ingest_summary_json JSON NULL,
    created_by BIGINT NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    control_requests JSON NOT NULL,
    attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 5,
    lease_until DATETIME(3) NULL,
    next_retry_at DATETIME(3) NULL,
    error_code VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    finished_at DATETIME(3) NULL,
    UNIQUE (created_by, request_id),
    FOREIGN KEY (document_id) REFERENCES rule_document(id),
    FOREIGN KEY (target_version_id) REFERENCES rule_document_version(id),
    CHECK (base_revision >= 0 AND sync_revision > base_revision),
    CHECK ((operation_type IN ('PUBLISH','ROLLBACK') AND document_id IS NOT NULL AND target_version_id IS NOT NULL)
        OR (operation_type = 'ARCHIVE' AND document_id IS NOT NULL AND target_version_id IS NULL)
        OR (operation_type = 'RECONCILE' AND document_id IS NULL AND target_version_id IS NULL)),
    CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','SUCCEEDED','FAILED','CANCELLED')),
    CHECK (request_sha256 REGEXP '^[0-9a-f]{64}$' AND snapshot_sha256 REGEXP '^[0-9a-f]{64}$'),
    CHECK (CHAR_LENGTH(index_profile) > 0 AND JSON_TYPE(snapshot_manifest_json) = 'ARRAY'
           AND JSON_LENGTH(snapshot_manifest_json) BETWEEN 1 AND 32),
    CHECK (JSON_TYPE(control_requests) = 'OBJECT'),
    CHECK (max_attempts = 5 AND attempt_count BETWEEN 0 AND max_attempts),
    CHECK ((status = 'RUNNING' AND lease_until IS NOT NULL AND attempt_id IS NOT NULL AND attempt_count > 0)
        OR (status <> 'RUNNING' AND lease_until IS NULL AND attempt_id IS NULL)),
    CHECK ((status = 'RETRY_WAIT') = (next_retry_at IS NOT NULL)),
    CHECK (status NOT IN ('PENDING','RETRY_WAIT') OR attempt_count < max_attempts),
    CHECK ((status IN ('SUCCEEDED','FAILED','CANCELLED')) = (finished_at IS NOT NULL)),
    CHECK ((status IN ('FAILED','RETRY_WAIT')) = (error_code IS NOT NULL)),
    CHECK ((status = 'SUCCEEDED' AND point_manifest_json IS NOT NULL AND ingest_summary_json IS NOT NULL
            AND JSON_TYPE(point_manifest_json) = 'ARRAY' AND JSON_LENGTH(point_manifest_json) BETWEEN 1 AND 512
            AND JSON_TYPE(ingest_summary_json) = 'OBJECT') OR
           (status <> 'SUCCEEDED' AND point_manifest_json IS NULL AND ingest_summary_json IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
