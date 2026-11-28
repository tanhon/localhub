# 已发布活动的重要变更与可靠通知

> 重要变更通知已接入现有接口。当前与候补成功通知一样，由 MySQL 本地 Outbox 生成；RabbitMQ 只负责候补分配事件。本文保留 2026-11-03 至 11-04 的实现和验证记录。
> 2026-11-03用户手工升级数据库后，16项真实MySQL回归全部通过，无失败、无跳过；数据库升级仍不由应用或测试自动执行
> 2026-11-04锁协议已统一为场馆→活动→场次，最新定向回归482项通过，其中99项真实MySQL，见[锁与事务治理](12-locking-and-transactions.md)

## 1. 先记住一条主流程

管理员修改安排时，不直接发送通知，而是把三件事放在同一个事务里：更新安排、保存变更记录、为已经确定的接收人登记Outbox事件

```text
JWT提供操作人
→ 需要时先取得场馆锁，再取得活动锁，读取活动与场次
→ 判断实际差异，固定此时受影响的用户
→ 修改安排，保留预约资格、候补顺序和预约窗口
→ 保存activity_change和每位用户的ACTIVITY_CHANGED事件
→ 提交
→ 后台独立生成通知，并将该事件标为DONE
```

其中，前半段登记事件失败会回滚管理员本次修改；后半段通知处理失败只回滚本次通知事务，已经提交的活动修改仍然有效

## 2. 当前业务边界

| 操作 | 当前规则 |
| --- | --- |
| 改活动名称 | 已发布、未取消的活动允许修改，通知尚未结束的正常场次中的有效参与者 |
| 换活动场馆 | 场馆仍属于整个活动；所有未取消场次必须尚未开始，且不能有正在取消的场次 |
| 改举办时间、内部位置 | 只修改尚未开始的正常场次，有预约或候补不再一律禁止修改 |
| 改预约窗口 | 已发布场次本轮不支持，完整PUT也必须保持原值 |
| 改容量 | 不扩展原规则，有预约或候补时仍不能调整容量；单纯改期不重新计算剩余名额 |
| 修改场馆档案地点字段 | 已被已发布活动引用时拒绝，以免绕过活动变更通知；介绍、联系电话仍可修改 |

新时间需要满足：当前时间小于新开始时间，新开始时间小于新结束时间，原预约截止时间不晚于新开始时间

换场馆时必须为每个正常场次提供新位置映射，明确传null或空白表示没有进一步的位置说明；漏传、多传场次均拒绝，不沿用旧馆的房间号

特别注意：2026-11-03用户确认暂不改变原取消规则。预约截止后可以改期、换馆，但预约者目前仍不能取消预约。这是已知业务限制，不代表已经实现变更后的退出权，后续单独处理

## 3. 为什么要先固定接收人

假设张三在变更时已经预约，李四还在有效候补，王五稍后才预约

本次事务会固定张三和李四的用户ID，并为他们分别登记事件。后台迟一点处理时，不会把王五加入这次历史通知，也不会因为张三在处理前取消了参与，就抹掉张三当时应收到的通知

接收人查询位于`ActivityChangeMapper.selectRecipients`，普通预约要求CONFIRMED且场次尚未结束；候补不仅要求WAITING，还要在预约窗口内且场次尚未开始。因此，数据库里尚未清理的过期WAITING不会误算成有效候补

UNION和事件登记时的集合去重共同保证同一变更对同一用户只登记一条任务。用户参加多个受影响场次，也不会因这次换馆收到多条相同通知

## 4. 执行链路概览

### 修改活动：先冻结事实，再改变实体

`ActivityServiceImpl.updateActivity`先取得活动排他锁，再普通查询该活动的场次集合。换场馆时，目标场馆共享锁要在活动锁之前取得；单场次及参与资格操作先取得活动共享锁，因此不能在重要变更期间改变这批事实

核心顺序是：

```java
ActivityChangeSnapshot before = activityChangeService.snapshot(
        activity,
        sessions
);
List<Long> recipients = activityChangeService.recipients(
        id,
        null,
        now
);

// 更新活动，换馆时同时更新每个正常场次的位置
applyActivityUpdate(
        activity,
        request
);
activityMapper.updateEditableFields(
        activity,
        request
);

activityChangeService.record(
        id,
        null,
        operatorId,
        request.reason(),
        fields,
        before,
        activityChangeService.snapshot(
                activity,
                sessions
        ),
        recipients
);
```

这是主干摘录，实际方法还包含状态校验、无变化判断、换馆位置确认和受影响行数检查。`before`必须在修改实体前创建，否则保存下来的两份内容都可能已经是新值

### 登记事件：MANDATORY不是另开一个事务

`ActivityChangeServiceImpl.record`使用MANDATORY，要求调用方已经处于事务中。它参与管理员修改的同一个事务，不自行提交

先插入activity_change并取得数据库回填的ID，再为接收人登记事件：

```java
event.setDedupKey("ACTIVITY_CHANGED:" + change.getId() + ":" + userId);
event.setPayload(json.writeValueAsString(
        new ActivityChangedPayload(
                change.getId(),
                userId
        )
));
```

变更记录保存完整的修改前后信息、操作人、原因与发生时间；事件只指向变更记录及接收人。业务代码只新增和读取变更记录，人工重试也不会修改旧记录或payload

没有接收人时仍保存变更记录，但不创建空的通知任务

### 消费事件：不要再查当前参与者

`OutboxEventProcessingServiceImpl`在原有逐事件事务中增加ACTIVITY_CHANGED分支：校验payload和去重键，读取变更记录，用记录中的历史名称、场次和变更项生成通知，再将事件标为DONE

通知插入和DONE仍然一起提交。重复处理会复用去重记录，不重置已读状态；某个旧事件进入DEAD，不会成为其他事件的业务前置条件

### 改期不是补库存

`ActivitySessionServiceImpl.updateSession`只在容量确实变化时才按原规则处理容量。容量不变时保留原remainingCapacity，不能因为改时间而重新计算、误发名额

预约开放与截止时间不变，因此截止后的改期不会重新开放预约，失效候补也不会被恢复为有效候补

## 5. 如何区分历史发生时间和通知生成时间

- 数据库`notification.occurred_at`保存UTC业务发生时间
- `created_at`仍表示通知实际生成时间，沿用现有业务时区
- 响应`occurredAt`转换为Asia/Shanghai，前端应将它标为“发生时间”
- 通知列表使用`ORDER BY occurred_at DESC, id DESC`
- 旧候补成功事件使用原Outbox创建时间，不以重试时间覆盖历史时间

例如10点的候补成功到12点才生成通知，11点的活动变更已先生成，列表仍按11点变更、10点成功排列。相同时间用ID稳定排序，不宣称它能还原精确的并发因果顺序

这不是“严格顺序发送”或“保证几秒到达”。后台仍按原有有界扫描处理，用户查看页面的时间也不受后台控制。分页仍是偏移量分页，迟到通知插回历史位置可能导致跨请求页面变化，不提供快照保证

通知关联ACTIVITY，详情读取当前安排；变更记录是历史事实，不是订单下单快照。更换场馆和单场次改期是两个独立接口请求，不保证跨请求整体原子提交

## 6. 请求示例与数据库升级

活动名称变更：`PATCH /api/admin/activities/{id}`

```json
{"title":"城市摄影交流会","reason":"调整活动主题"}
```

换场馆，假设当前正常场次为30和31：

```json
{
  "venueId":21,
  "reason":"原场馆维护",
  "sessionLocations":{"30":"三楼301室","31":null}
}
```

场次改期：`PUT /api/admin/activities/{activityId}/sessions/{sessionId}`，仍完整传入原预约窗口和容量，并增加reason。操作人只取JWT，不能从请求体或X-User-Id指定

数据库升级步骤：先停止使用旧结构的应用，单独执行现有`src/main/resources/db/mysql/schema.sql`中的activity_change建表块，再复制该文件末尾注释中的notification升级语句执行。不要重跑整个schema.sql，不自动执行DDL

旧通知有对应Outbox时使用事件时间回填，没有时只能将原创建时间从Asia/Shanghai换算成UTC作为兼容值，不声称恢复了精确的历史发生时间

## 7. 验证与尚未保证的事情

新增定向测试：ActivityImportantChangesTest、ActivityChangeNotificationTest、ActivityChangeHttpTest；真实数据库验证位于ActivityChangesIT

后者会先只读检查新表和字段。结构缺失时明确跳过，不能把Maven显示BUILD SUCCESS理解为这些数据库用例已经通过。四个定时任务关闭，使用专属数据并清理，不执行建表或ALTER

此前311项定向单元/MVC检查通过，其中新增31项；用户手工升级数据库后，本次单独执行ActivityChangesIT，16项真实MySQL用例全部通过，失败0、跳过0。覆盖预约、取消、转正与变更的竞争，以及场馆档案编辑与发布、换馆的竞争，不将该结果解释为性能压测或任意多实例验收

后续运行数据库回归：

```powershell
mvn -Dtest=ActivityChangesIT test
```

仍未保证：管理员旧页面提交时的版本冲突识别、大量接收人登记的耗时上限、变更后的额外取消权、外部推送、多实例性能和页面实际展示。已记录到backlog，不把当前代码当作这些能力已经完成

## 8. 重要方法逐个理解

这一节不只摘取“核心几行”，而是沿着一次真实请求，把判断、辅助方法和返回结果连起来

### 8.1 先用一次名称变更建立完整流程

假设活动10已经发布，名称为“周末摄影”，张三已经预约，李四正在有效候补。管理员将名称改为“城市摄影交流会”，请求中填写变更原因，不修改场馆

```text
Controller取得JWT中的管理员ID
→ updateActivity取得活动排他锁，再读取场次集合
→ 检查活动是否允许修改
→ 发现TITLE确实变化
→ snapshot保存旧安排，recipients固定张三和李四
→ applyActivityUpdate只修改Java对象
→ Mapper真正执行UPDATE
→ record保存变更记录和两条Outbox事件
→ toResponse构造返回数据，外层事务提交
→ 后台逐条生成张三和李四的历史通知
```

后面讨论换场馆时，只是在这条主流程中加入位置确认和场次位置更新，不是再造一套通知流程

### 8.2 updateActivity：两个重载分别做什么

正式管理接口调用三个参数的版本：

```java
public AdminActivityResponse updateActivity(
        Long id,
        UpdateActivityRequest request,
        Long operatorId
)
```

id是目标活动ID，request是本次提交的字段，operatorId是Controller从已验签JWT中取得的管理员ID，不相信请求体或X-User-Id里的操作人

两个参数的版本用于兼容既有Java调用，它转调三个参数版本，operatorId传null。草稿或非重要字段修改不登记重要变更；真正的重要变更若没有操作人，record会抛异常，使外层事务回滚，不能把null理解成默认管理员

两个入口都有事务注解。同一个对象内部从两参数方法调用三参数方法，不会因此再开启一笔事务；这里依赖的是外部调用两参数入口时已经开启的事务。正式Controller则直接通过Spring代理调用三参数入口

默认REQUIRED会新建或参与已有事务，MANDATORY要求已有事务。相关写入口显式使用READ_COMMITTED，事务管理器已开启参与校验，不兼容隔离级别的外层事务会被拒绝，而不是由内层注解重设外层隔离级别。实际调用方仍须遵守锁顺序，参见[Spring事务传播说明](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html)

### 8.3 updateActivity第一段：取锁和校验，不要先急着set

请求带venueId时，先取得对应场馆的共享锁。只改名称的请求不带venueId，因此跳过场馆锁，随后执行：

```java
Activity activity = activityMapper.selectByIdForUpdate(id);

List<ActivitySession> sessions =
        activitySessionMapper.selectAllByActivityId(id);
```

第一个方法取得活动排他锁，第二个方法普通读取按ID排列的场次集合，不额外取得场次范围锁。预约、候补、取消、转正和单场次修改都必须先取得活动共享锁，与这里的排他锁互斥，因此确定接收人的过程中它们不能改变参与关系

这一段中的targetVenue初始为null，只表示本次请求尚未取得目标场馆，不代表要把活动的场馆清空。活动不存在时立即抛NOT_FOUND，不继续修改

validateActivityUpdate检查是否至少提交一个可编辑字段、活动是否已经取消，以及已发布活动是否尝试修改当前不支持的分类。它检查的是“能不能执行这种修改”，不负责把新值写入对象

published表示活动当前已发布。relocating进一步要求提交了venueId，且新旧场馆ID不同；“传了venueId”和“真的换场馆”不是同一件事。枚举常量可以用==比较，Long场馆ID则用Objects.equals按值比较并处理null

只有relocating为true，才允许提交sessionLocations。这个Map保存的是各场次的新内部位置，不是场馆档案本身的信息

草稿还会调用validateUpdatedReferences，检查本次提供的新分类、新场馆是否存在且启用。取得场馆锁用于并发协调，引用校验用于判断引用是否可用，两者不是同一个职责

### 8.4 updateActivity第二段：判断实际差异和保存旧事实

fields是“需要通知的重要变更项”，不是所有可编辑字段的清单。本次名称真正改变时加入TITLE，换场馆时加入VENUE；内部位置的文字也有差异时才加入LOCATION_DETAIL。只改简介或封面不会触发这类重要通知

normalizeRequiredUpdate先去除首尾空白，再拒绝空内容。因此“周末摄影”和“ 周末摄影 ”不应产生一次虚假的名称变更

importantChange等于fields非空。有重要变更时，snapshot保存旧安排，recipients查询此刻的有效参与者；没有重要变更时，不做这两项额外查询

其中recipients调用的第二个参数传null，含义是“活动级变更，考虑整个活动”；单场次变更则传具体sessionId。它不是operatorId，不能和两参数updateActivity转调时的null混为一谈

snapshot先读取场馆的名称和地址，再把各场次的ID、开始结束时间和内部位置复制成record。它保存的是值，不把后面还要修改的Activity、ActivitySession实体直接当作历史记录

recipients内部调用selectRecipients，用UNION合并有效预约者和有效候补者并去重。有效候补除了WAITING，还必须满足时间条件；已经过期但尚未由Job清理的记录不会被算进去

### 8.5 previous/current和applyActivityUpdate各自负责什么

```java
List<Object> previous = Arrays.asList(
        activity.getCategoryId(),
        activity.getVenueId(),
        activity.getTitle(),
        activity.getSummary(),
        activity.getDescription(),
        activity.getCoverUrl()
);
```

previous在应用请求前取值，current在应用请求后以相同顺序取值。List.equals会逐项比较对应位置上的值，不是判断两个List是不是同一个对象

这里使用Arrays.asList而不是List.of，是因为封面等字段允许为null，List.of不接受null元素。Arrays.asList生成固定大小的列表，但这里不增加或删除元素，只用来比较，所以这个限制没有影响。Long和String也是这里适合保存比较值的不可变类型

两套“修改前后”不要混淆：

| 变量 | 负责什么 |
| --- | --- |
| previous/current | 本次方法内比较六个活动字段，判断是否有实际更新 |
| before/after快照 | 记录名称、场馆与场次安排，保存到变更历史并供异步通知读取 |

applyActivityUpdate只对Java对象赋值，并不执行SQL。request中为null的字段不修改；名称、简介和详情通过normalizeRequiredUpdate清理，封面则允许用空字符串明确清除

如果previous.equals(current)，方法直接返回当前响应，不更新数据库，也不新增变更记录或事件。但前面用于读取和校验的查询、锁已经发生，不能把这个返回理解成整个请求完全没有访问数据库

### 8.6 updateActivity第三段：真正更新并返回

确认有变化后设置updatedAt，再调用updateEditableFields执行SQL。这个SQL只写请求提供的字段，并再次限定允许的活动状态，不把整份旧实体的所有字段覆盖回数据库

updatedRows必须为1，表示目标记录按条件更新成功；不为1就抛异常。SQL里的状态条件仍是防御保护，不能由此理解成主流程持锁期间其他正常请求还能任意改动同一记录

若换场馆，还要逐个处理正常场次的位置：取出并清理映射值，位置未变则跳过，确实变化时执行updateLocationForRelocation。成功后也调用session.setLocationDetail同步内存对象，否则后面构造after快照时仍会读到旧位置

之后才调用record，保存变更记录和事件。record也会检查操作人及原因；即使前面的UPDATE已经执行，此时抛异常仍会让外层事务回滚，因为执行SQL不等于已经提交

toResponse最后将Activity转换成AdminActivityResponse，不再查询数据库，也不是调用toString。正常返回经过Spring事务代理提交后，Controller再把DTO放进统一响应中

注意，事务回滚针对数据库写入，不会自动把已经修改过的Java对象字段恢复原样；发生异常后应重新查询数据库判断结果，不把手里的旧对象当作提交证明

### 8.7 validateRelocation：怎样确认换馆的影响范围

它接收已加锁的场次列表、请求和锁后的当前时间。先拒绝CANCELLING场次，以及任何未取消但已经开始的场次，因为当前场馆属于整个活动，不能只改未来场次却连带改掉已经举办部分的地点

再取所有SCHEDULED场次的ID组成requiredIds，要求sessionLocations.keySet与它完全相等。少一个表示没有确认该场次的新位置，多一个可能混入别的场次或已取消场次，都拒绝

映射值允许明确为null或空白，表示没有进一步的位置说明；有文字时检查长度。已取消场次不要求重新填写，也不被换馆循环改写

### 8.8 updateSession：为什么已有预约也能改期

假设某天10点，活动已发布，一个场次原定14点至16点举办，预约11点截止，总名额10、已预约8、剩余2。管理员将举办时间改到16点至18点，容量与预约窗口保持不变，期望更新安排并通知这8名预约者

**入口参数和取锁**

正式管理接口调用四参数版本：activityId定位所属活动，sessionId定位具体场次，request携带完整的新场次资料，operatorId来自已验证JWT。三参数版本只兼容旧Java调用，重要变更不能把缺失的操作人当成默认管理员

requireActivityForShare先取得父活动的共享锁，requireSessionForUpdate再根据activityId和sessionId一起查询并锁场次，既检查存在，也防止拿活动A的路径修改活动B的场次。活动共享锁允许其他场次操作并行，指定场次排他锁协调本场次写入；二者保持到事务提交或回滚，不是查询返回就释放

**状态和时间校验**

validateModifiableStatus拒绝已取消活动，以及CANCELLING或CANCELLED场次。validateTimeOrder检查三条关系：新开始时间小于新结束时间、预约开始小于预约截止、预约截止不晚于新举办开始。等于开始的截止时间允许，但不表示截止时刻还可预约

取得锁并完成前述校验后再读取now。已发布场次要求原开始时间和新开始时间都晚于这个检查时点，不能把已经开始的场次重新挪回未来；request中的预约窗口必须等于原值，不能借完整PUT偷偷重开预约

草稿走原有validateSchedulableTime校验。已发布改期不再要求预约截止晚于now，因此到了12点也仍可将尚未开始的场次改期，但原11点截止不会被延长，过期候补不会恢复

**人数和容量保护**

countConfirmedBySessionId取得有效预约数，capacityChanged按新旧总容量判断是否真的在调整容量。已发布场次改变容量时，只要仍有有效预约或WAITING记录就拒绝，本轮不处理撤销资格或重新分配名额。无论草稿还是已发布，总容量都不能低于有效预约人数

在这个例子中，新旧容量都是10，所以capacityChanged为false，有8个预约不再成为禁止改时间的理由

**差异、无变化返回和历史快照**

开始、结束时间有差异时分别加入START_TIME、END_TIME；内部位置先用trimToNull清理，再判断是否加入LOCATION_DETAIL。只有已发布且这些字段真正变化时importantChange才为true

若这些字段、容量和预约窗口均未变化，就返回当前DTO，不执行UPDATE、不登记事件。若确实有重要变更，先保存before快照并固定recipients；此处传具体sessionId，不通知同活动其他场次的参与者

**applySessionUpdate究竟修改什么**

这个辅助方法只修改Java对象：设置新时间、原预约窗口、新位置、容量、剩余名额和更新时间，还没有提交数据库。它沿用完整更新的写法，会计算capacity减confirmedCount；Math.toIntExact用于把long计数检查后转换为int，不是静默截断

因此主方法先保留previousRemaining，调用辅助方法后，在capacityChanged为false时把它恢复。前后都只是内存赋值，最终才执行一条UPDATE，并不是先在数据库扣减库存又加回去

本例剩余名额仍为2。2026-11-04进一步缩小了SQL写回范围：capacityChanged为false时根本不在SET中写容量或库存，true时才一起写。内存保护继续保留，但它和缩小字段都不能替代场次锁：状态、参与资格、名额与固定接收人仍需要共同协调

**写库、登记事件和返回**

updateScheduledSession接收session和capacityChanged，执行真正的UPDATE，并要求场次仍为SCHEDULED且属于该活动；容量未变时不写容量和库存，更新行数不为1就抛异常。之后对重要变更调用record，将before、新快照、接收人、原因和操作人一起登记；最后toResponse转换为管理端DTO

UPDATE、变更记录和Outbox共用事务。record检查原因或插入事件失败时，先前执行的UPDATE也回滚；正常返回由Spring事务代理提交后才回到Controller。通知真正生成则发生在另一笔后台消费事务中

### 8.9 record：每个参数与事务边界

| 参数 | 含义 |
| --- | --- |
| activityId | 哪个活动发生变更 |
| sessionId | 具体场次，null表示活动级变更 |
| operatorId | 已认证的实际操作人 |
| reason | 去除首尾空白后的变更原因 |
| fields | 实际变化的重要字段 |
| before | 修改前的安排快照 |
| after | 修改后的安排快照 |
| recipients | 变更时已经固定的用户ID列表 |

record先验证必要信息，使用UTC毫秒时间构造ActivityChange，将fields、before、after序列化成JSON后插入数据库。插入成功还必须拿到回填的changeId，否则不能为后面的任务建立可靠关联

然后用LinkedHashSet对接收人再次去重，为每个人创建PENDING事件。payload只保存changeId和userId，dedupKey将两者组合；任意一次插入失败都向外抛异常，不让本次业务只提交一半

MANDATORY要求它加入调用方已有的事务，不另开事务。没有接收人时循环不执行，前面的变更记录仍保留。这些是当前代码的事务设计；直接new出来的单元测试对象没有Spring事务代理，不能据此认定真实回滚已经验证，仍须执行数据库IT

### 8.10 processOne和processActivityChanged：后台如何完成一条任务

processOne由Job调用，先锁事件，检查它是否仍为PENDING、是否已经到允许处理时间。WAITLIST_SUCCESS走原成功通知分支，ACTIVITY_CHANGED走processActivityChanged，未知类型拒绝继续处理

processActivityChanged解析payload，检查正数ID和dedupKey，再读取不可变变更记录，解析before、after和fields。单场次通知还从before里找原开始时间，用于帮助用户识别受影响的场次

它使用after中的历史名称和已经固定的userId调用createActivityChanged，不重新查询此刻的预约和候补。这样处理延迟不会悄悄改变接收人或用后来的新名称覆盖这次历史事实

通知创建完成后，processOne检查markDone是否成功。通知插入和DONE更新共用这一笔消费事务；失败则等待重试，不回滚早已提交的管理员变更

### 8.11 createActivityChanged和时间转换：怎样避免重复、误解历史

createActivityChanged先按去重键查询通知。已有记录时核对用户、类型和关联活动，匹配就返回，不重复插入、不清空已读状态；业务关联不一致则报错，不能直接把它当作成功

新通知通过switch把TITLE、VENUE等内部字段名转成中文变更项，单场次记录补充场次ID和原开始时间。完整地址和修改前后数据仍在变更记录中，通知正文提示用户查看最新活动详情

通知的bizType为ACTIVITY，bizId为活动ID。occurredAt复制变更的UTC发生时间，createdAt取当前生成时间，二者含义不同

查询时toListItemResponse将occurredAt从UTC转换为Asia/Shanghai再返回DTO。数据库排序仍使用occurred_at与id，不能用createdAt把迟到通知当作刚发生的事情

### 8.12 publishActivity和updateVenue为什么也要看

只保护活动换馆入口还不够。如果管理员直接改场馆档案地址，所有引用它的活动都会变，但不会经过活动变更事务

VenueServiceImpl.updateVenue先锁场馆，再比较清理后的名称、城市、区县和地址。关键字段变化且存在已发布引用时拒绝更新；只改介绍或联系电话仍可继续

publishActivity先取得同一个场馆的共享锁，再取得活动排他锁。场馆档案修改使用排他锁，二者互斥，避免档案修改检查“还没有已发布引用”之后，另一个请求恰好发布活动。发布和换馆都只读取场馆，因此使用兼容的共享锁

发布方法最初读取的hint只用于定位要锁的场馆，取得活动排他锁后重新读取活动并确认场馆ID没变。这里使用READ_COMMITTED，场次增删必须取得活动共享锁，因此排他锁期间集合稳定，不再依赖场次范围锁或空范围的间隙锁；不存在可发布场次时仍拒绝发布

这些约定减少当前入口之间的冲突，不代表数据库永远不可能死锁，也不能保护绕过Service直接执行的任意SQL。并发行为仍以升级后真实MySQL测试的结果为准

### 8.13 本轮可读性整理的验证范围

代码采用导入类后调用的写法，多参数声明、构造方法和调用逐项换行。格式整理比较了语法树，包含SQL文本块的实际字符串内容；未改变业务条件、事务规则或SQL含义

可读性整理时主代码及测试代码编译通过，31项重要变更业务、通知和MVC绑定测试通过，当时没有重复跑数据库验收。随后用户完成数据库升级，本次已单独运行16项真实MySQL用例并全部通过，结果见第7节

## 9. 数据库锁协议已调整，性能边界仍需区分

2026-11-04完成统一活动读写锁：需要场馆时先场馆，再活动，再场次。单场次/参与资格操作使用活动共享锁，活动级写操作使用活动排他锁，移除原来协调业务的场次范围锁。共享锁允许不同场次独立推进，整体变更仍冻结参与资格

同时补齐锁后重读、MyBatis锁查询缓存选项、RC事务及参与隔离级别校验、死锁/锁超时完整回滚和409响应。本轮482项定向回归通过，其中99项真实MySQL，失败/错误/跳过均为0；不是全量仓库测试或负载压测

完整场景、方法解释、锁图、事务表和验收证据见[活动读写锁与事务](12-locking-and-transactions.md)。去掉场次范围锁不表示封面更新与预约完全不互斥；多接收人同步登记、大候补清理、锁等待公平性和陈旧页面版本仍见backlog

Redis互斥锁不会自动缩短事务或消除MySQL写锁。缓存和异步分发按后续阶段另行设计，不能只把接收人查询移动到提交后，也不把有限并发实验当成吞吐量承诺

