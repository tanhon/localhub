# 候补模块分步开发

## 开头复习

- 申请候补是登记等待资格，成功响应中的 `WAITING` 不代表已经预约成功
- 当前完成申请、分页查看、主动取消、自动转正和失败/失效处理
- `status`表示数据库状态，`statusHint`补充当前时间提示；展示“已截止”不等于查询接口已经把记录改成EXPIRED
- 普通预约和候补申请先取得活动共享锁，再锁同一条场次并检查资格，避免同一用户同时预约和排队
- 数据库生成列和唯一索引保证同一用户、同一场次最多一条 `WAITING`

## What：这个功能做什么

场次满员后，用户可以申请候补。申请只写入 `waitlist_entry`，不会扣减名额，也不会创建预约订单

允许申请的条件：

1. 临时用户ID有效，测试必须使用已存在的数据库用户
2. 活动是 `PUBLISHED`，场次是 `SCHEDULED` 且尚未开始
3. 时间满足 `bookingStartTime <= now < bookingEndTime`
4. 用户没有该场次的 `CONFIRMED` 预约，也没有 `WAITING` 候补
5. 场次无剩余名额，或者场次已有候补队列

为什么第5条允许“有名额但已有队列”？有人取消后名额暂时回到剩余容量，仍应先分配给已排队用户。新用户只能加入队尾，普通预约入口会拒绝绕过队列

## How：接口与执行流程

```http
POST /api/waitlists
Authorization: Bearer <用户令牌>
Content-Type: application/json

{
  "sessionId": 100
}
```

使用已登录用户的 JWT 和真实场次 ID。成功返回 `id / sessionId / status / joinedAt / reservationOrderId / processedAt`，后两项在等待期间为空

```text
Controller：从 JWT 取得用户 ID，校验场次 ID
    ↓
Service：开启事务，先取活动共享锁，再取场次排他锁
    ↓
复核活动和场次状态、时间、有效预约和重复候补
    ↓
如果仍有名额且队列为空：提示直接预约
    ↓
保存WAITING，处理时间、订单ID和失败原因保持为空
    ↓
返回申请结果，提交事务并释放场次锁
```

Mapper继承 `BaseMapper<WaitlistEntry>`，使用MyBatis-Plus的 `insert` 保存实体；数据库自增ID会回填到实体。生成列 `active_marker` 由MySQL维护，实体不声明该插入字段

当前用户身份由已验证的 JWT 提供，接口不接受客户端自行指定用户 ID。

## Why：为什么要事务和同一条场次锁

假设用户同时点击“预约”和“候补”：两个方法都先查资格，再各自写入，就可能同时通过检查

两条业务链都按「活动共享锁 → 场次排他锁」取得锁。等待者取得场次锁后再查询订单和候补，能看到前一个事务提交的结果。

取得锁后再复核业务状态和当前时间，避免等锁期间越过截止时间。完整事务约定见[锁与事务治理](12-locking-and-transactions.md)。

同一场次串行处理；不同场次的活动共享锁可以并存，仍受活动级排他锁和数据库共享资源约束。

申请前查询重复记录提供清楚提示，数据库唯一索引是另一层保障。取消、失败或失效的历史记录不覆盖，新申请创建新记录；当前已支持取消后重新申请

## 我的候补列表

```http
GET /api/waitlists?pageNum=1&pageSize=10&status=WAITING
Authorization: Bearer <用户令牌>
```

- 页码默认1，每页默认10且最多100，状态不传则查看全部历史
- 仅查询当前用户，不接受查询参数中的userId作为身份
- 展示活动标题、场馆名称、场次起止时间、候补状态、加入和处理时间、成功订单ID及失败原因
- 按 `joined_at DESC, id DESC` 展示最新记录，相同时间也能稳定分页
- 总数和列表共用用户与状态筛选条件，活动取消或结束不隐藏历史记录
- 无记录或超过末页返回空数组，历史展示当前关联信息，不是申请时的信息快照

### 截止提示与数据库状态

清理任务不是实时执行，所以数据库可能仍为WAITING，但预约截止时间已经到达

列表增加`statusHint`，不直接修改`status`：

| 查询时的情况 | status | statusHint |
| --- | --- | --- |
| 正在候补，尚未到达截止时间且场次未开始 | WAITING | null |
| 正在候补，到达预约截止时间或场次开始时间 | WAITING | 候补已截止 |
| 正在候补，时间信息不全且无法确定已截止 | WAITING | 场次时间信息暂不可用，请稍后刷新 |
| 已经成功、失败、取消或失效 | 保留原终态 | null |

SQL一并读取`booking_end_time`并通过resultMap映射；Service在列表查询完成后读取一次Clock，当前页使用同一个时间判断。`now == bookingEndTime`时已经截止，不再算有效候补时间

GET只查询，不扣名额、不创建订单，也不清理WAITING。状态筛选仍针对数据库中的真实状态，所以`status=EXPIRED`不会包含仅有截止提示的WAITING；真正的状态转换由清理服务处理，转正时仍须在场次锁内复核资格，不能信任页面上的提示

## 主动取消候补

```http
POST /api/waitlists/500/cancel
Authorization: Bearer <用户令牌>
```

接口无需请求体，500需要换成列表中的真实候补ID

```text
校验身份和候补ID
    ↓
查询当前用户的记录，其他用户的记录按不存在处理
    ↓
锁定所属场次，检查WAITING
    ↓
带WAITING条件更新为CANCELLED，填写processed_at和updated_at
    ↓
返回取消结果，保留旧记录，不改变场次名额
```

申请候补时没有占用名额，所以取消候补不能像取消预约一样恢复容量。重复取消或终态记录返回409；SUCCESS表示已经转正，应通过其关联的预约订单执行取消预约

当前允许主动退出尚为WAITING的队列，包括超过截止时间但尚未由失效流程处理的记录。后台失效处理与取消操作竞争时，只允许先完成的终态转换生效；取消不重新要求活动已发布或场次可预约，以免阻止用户主动放弃等待

查询记录与取得场次锁之间可能发生状态变化，所以Java检查之后仍用 `WHERE status = 'WAITING'` 做条件更新，防止把已转正的SUCCESS覆盖为CANCELLED

## 失败、失效与临时错误

| 情况 | 处理方式 |
| --- | --- |
| 活动或场次已经确认取消 | WAITING改为FAILED，写入明确的failure_reason |
| 正常场次到达bookingEndTime，或场次已开始 | WAITING改为EXPIRED，failure_reason保持为空 |
| 数据库超时、系统异常 | 回滚当前场次的事务，保留WAITING，记录日志并在下一轮重试 |

“没有抢到名额”本来就是候补的含义，所以名额不足不能立即判FAILED。当前FAILED仅处理确定的活动/场次取消，其他永久业务原因在实现相关规则后再增加

已确认取消优先于时间失效，让用户知道活动取消这个业务原因。CANCELLING可能回滚，不提前判FAILED；活动仍为PUBLISHED、场次仍为SCHEDULED时才处理时间失效

所有终态都设置processed_at和updated_at。processed_at记录实际处理时间，不是原始截止时间；只有FAILED保存failure_reason，符合数据库CHECK约束

## 后台任务如何运行

```text
定时扫描需要处理的场次，每批最多100个场次
    ↓
逐个调用WaitlistMaintenanceService.settleSession()
    ↓
每个场次开启自己的事务，先SELECT ... FOR UPDATE锁场次
    ↓
重新检查活动/场次状态和拿到锁后的当前时间
    ↓
仅更新该场次仍为WAITING的记录，不修改名额和已生成订单
```

扫描用场次ID推进游标，每轮只查一批，满批次下轮继续向后，短批次或空尾部才回到0。一次场次失败不会挡住后续场次，游标绕回后能重新发现未处理的WAITING。一个场次内当前一次更新所有WAITING，不是每批100条候补

扫描结果不能作为最终依据：扫描后截止时间可能变化，必须在场次锁内重新检查。所有更新都带 `WHERE status = 'WAITING'`，重复执行返回0，不覆盖SUCCESS、CANCELLED、FAILED、EXPIRED

WaitlistMaintenanceJob调用独立Service Bean，保证Spring事务代理生效；Job本身不包一个跨所有场次的大事务

配置在application.yml：

```yaml
localhub:
  waitlist:
    maintenance:
      enabled: true
      interval-ms: 30000
```

应用启动后等待30秒执行首轮，每轮完成后再等待30秒。使用Spring的fixedDelay调度，说明见[Spring官方文档](https://docs.spring.io/spring-framework/reference/integration/scheduling.html)

应用停止期间不处理，重启后的扫描会补处理已到期的WAITING。因此持久化状态可能暂时尚未更新，列表通过statusHint提示已截止；分配器在转正时即时复核时间，不能只依赖定时任务

单元测试可以直接调用处理服务；真实数据库测试关闭自动任务，使用 `localhub.waitlist.maintenance.enabled=false`，避免后台任务干扰测试数据

当前只提供内部处理服务，不允许普通用户通过HTTP把任意候补改成FAILED。现有管理员取消接口仍禁止直接取消有预约或候补的场次；“管理员批量取消相关订单、候补并通知”的完整流程仍按backlog单独扩展。失败检测已能处理数据库中确认取消的场次，测试使用独立数据验证

## 验证和当前边界

- Service单元测试：状态和时间边界、已有预约、重复候补、可直接预约、已有队列、插入失败与唯一索引异常
- Controller测试：参数绑定、非法请求、成功响应和统一异常格式
- 真实MySQL测试：保存WAITING且不扣容量、重复并发申请、有效预约与候补互斥、历史记录和有效唯一索引、释放名额不能被普通预约抢走
- 新增基础管理测试：列表用户隔离与状态筛选、失败原因和成功订单ID映射、取消归属检查、取消后重新申请、并发取消只成功一次、模拟转正期间取消不会覆盖SUCCESS
- 新增终态处理测试：截止时间边界、取消优先级、CANCELLING暂不处理、异常保留资格、扫描重试、配置开关、SQL只更新WAITING、重复及并发执行不覆盖终态
- 新增截止提示测试：截止瞬间、时间缺失、整页统一时间、保留历史终态；真实MySQL验证时间映射、用户隔离、状态筛选、清理前后展示，以及查询不改变候补、容量和订单

取消预约把名额加回 `remaining_capacity`。已有候补时，普通预约不能插队。转正可由轮询触发，也可由显式启用的 RabbitMQ 名额事件触发。

分配器按 `joined_at ASC, id ASC` 选择队首。`allocateOne()` 在单次事务中扣名额、创建预约、将候补改为 `SUCCESS` 并登记通知事件，任一步失败则回滚。轮询每轮最多扫描 20 个场次、每场次最多尝试 5 次，Job 不包整轮事务。

站内通知由本地 Outbox 后台任务生成；RabbitMQ 的开关、死信归档和已验证边界见[第二版实施路线](08-v2-roadmap.md#v2-c用rabbitmq承载投递)。
