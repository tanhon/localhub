# 预约模块分步开发

当前进度：预约创建、取消、列表和详情均已接入 JWT。MySQL 事务保护名额与订单的一致性，取消可选登记 RabbitMQ 候补事件。

## 场景与接口约定

用户在活动详情中选择一个场次，每次预约占用一个名额。接口为 `POST /api/reservations`，请求体只包含 `sessionId`，成功返回订单 ID、场次 ID、状态和预约时间。

请求携带 `Authorization: Bearer <JWT>`。服务端从已验证令牌取得用户 ID，不接受客户端自行指定身份。

请求示例：

```http
POST /api/reservations
Authorization: Bearer <用户令牌>
Content-Type: application/json

{
  "sessionId": 100
}
```

## 当前执行流程

1. 从 JWT 取得用户 ID，校验请求参数
2. 在事务中定位场次所属活动，取得活动共享锁
3. 取得对应场次的排他锁并重新核验归属
4. 校验活动为 `PUBLISHED`、场次为 `SCHEDULED`
5. 校验场次尚未开始，且当前时间处于预约开放区间
6. 查询用户是否存在该场次的有效预约，检查场次是否有候补队列
7. 使用数据库条件更新原子扣减一个剩余名额
8. 保存状态为 `CONFIRMED` 的预约订单
9. 返回预约结果

预约时间采用左闭右开区间：`bookingStartTime <= now < bookingEndTime`。开放时刻可以预约，截止时刻不能预约。

## 并发与事务

普通的 `remainingCapacity > 0` Java 判断只能提供清楚提示，不能防止并发超卖。最终扣减使用带条件的 SQL：

```sql
UPDATE activity_session
SET remaining_capacity = remaining_capacity - 1
WHERE id = ?
  AND remaining_capacity > 0
  AND status = 'SCHEDULED'
  AND booking_start_time <= ?
  AND booking_end_time > ?
```

只有影响行数为 1 才代表扣减成功。多个请求竞争最后一个名额时，其余请求会得到影响行数 0，不会把库存扣成负数。

扣减和订单写入放在同一个 `@Transactional` 方法中。订单保存失败或唯一约束冲突时抛出运行时异常，Spring 会回滚本次名额扣减。

重复预约先查询以返回友好提示，数据库生成列 `active_marker` 和唯一索引 `UNIQUE(user_id, session_id, active_marker)` 是并发情况下的最终保障。

单场次修改、预约、取消和候补操作遵守「活动共享锁 → 场次排他锁」。同一场次的请求在拿锁后按最新数据复核；不同场次的共享活动锁相互兼容，但仍可能受到活动级变更或其他数据库资源的影响。已有候补时，普通预约不能抢走释放的名额。取消预约在取得活动和场次锁后还会重新读取本人订单。详见[锁与事务治理](12-locking-and-transactions.md)。

## 我的预约列表

`GET /api/reservations?pageNum=1&pageSize=10&status=CONFIRMED`

- 使用 JWT 识别本人，查询参数不接受用户身份
- `pageNum` 默认1，`pageSize` 默认10、最大100，`status` 可选 `CONFIRMED / CANCELLED / COMPLETED`，不传则查询全部
- 返回统一分页结构：`total / totalPages / pageNum / pageSize / records`
- 每条记录包含订单ID、场次ID、活动ID、活动标题、场馆名称、场次起止时间、订单状态、预约时间和取消时间
- 按 `reserved_at DESC, id DESC` 排序，相同预约时间下也有明确顺序；无订单或超出末页时返回空数组
- SQL始终包含用户条件，活动取消或结束不隐藏历史订单；列表展示关联表当前信息，未来需要下单快照时再扩展
- 使用一次总数查询和一次关联分页查询，不逐条查询活动和场馆；两次读取之间有并发变更时，总数和列表可能短暂变化，当前允许刷新后更新

Controller测试验证参数绑定和响应，Service测试验证身份、分页和转换，MySQL集成测试验证SQL映射、用户隔离、状态筛选与稳定排序

## 用户取消预约接口

`POST /api/reservations/{reservationId}/cancel` 使用订单 ID 定位预约，通过 JWT 校验身份，无需请求体。

```http
POST /api/reservations/500/cancel
Authorization: Bearer <用户令牌>
```

- 订单必须属于当前用户、状态为 `CONFIRMED`，场次必须为 `SCHEDULED`，且当前时间早于预约截止时间
- 成功返回订单信息，状态为 `CANCELLED`，保留原预约时间并返回取消时间
- 取消事务恢复名额；开启名额事件开关后，同一事务还会在有候补时登记 Outbox 事件。轮询仍保留，转正后的通知由本地 Outbox 任务生成
- 接口测试覆盖成功响应、非法 ID、缺少有效身份，以及 404 和 409 业务异常的统一响应

MockMvc 测试使用模拟的 Service 验证 HTTP 层；实际业务规则由 Service 单元测试验证，事务回滚和并发效果由真实 MySQL 集成测试验证

## 已确定的规则与后续工作

取消后重新预约时创建新订单并保留旧订单，不复用或覆盖历史记录。数据库已经使用生成列 `active_marker` 和唯一索引 `UNIQUE(user_id, session_id, active_marker)`，使同一用户、同一场次可以存在多条已取消历史记录，但至多存在一条 `CONFIRMED` 预约。

预约与管理员取消场次采用条件更新和状态机协调：`SCHEDULED -> CANCELLING -> CANCELLED`，预约扣减只允许 `SCHEDULED`。Outbox 和 RabbitMQ 的现有路径见[第二版实施路线](08-v2-roadmap.md)，尚未完成的补偿与业务扩展见[待办池](backlog.md)。

## Redis 改造边界

本轮 Redis 接入不改预约写路径。Lua 预扣、异步建单和 Redis/MySQL 对账属于后续高并发专项，具体方案以实际负载和故障验证为准。

当前自动化测试覆盖正常预约、开放与截止时间边界、活动和场次状态、库存不足、重复预约、并发条件扣减失败、唯一约束冲突和请求参数校验。用户取消预约还覆盖了正常取消、无权取消、非法状态、条件更新冲突、名额恢复失败和截止时间边界。

## 真实数据库并发测试

`ActivitySessionReservationConcurrencyIT` 使用真实 MySQL 事务验证以下场景：

1. 管理员先锁定场次，预约等待管理员提交，再按照修改后的容量执行
2. 预约先锁定场次，管理员等待预约提交，再读取最新预约数量并拒绝修改
3. 正常取消预约后，订单变为 `CANCELLED` 并恢复一个剩余名额
4. 订单取消成功但名额恢复失败时，整个事务回滚，订单仍为 `CONFIRMED`
5. 两个线程同时取消同一订单时，只有一个请求成功，名额只恢复一次

前两种并发顺序和正常取消场景会检查名额与有效订单数量是否一致：

```text
remaining_capacity = capacity - CONFIRMED 预约数量
```

该测试类以 `IT` 结尾，不会被普通 `mvn test` 自动执行。确认本机 MySQL 已启动、`localhub` 数据库已经初始化，并已提供 `LOCALHUB_DB_PASSWORD` 后，显式运行：

```powershell
mvn -Dtest=ActivitySessionReservationConcurrencyIT test
```
