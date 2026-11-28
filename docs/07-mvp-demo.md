# 第一版Apifox最小演示

> 更新：2026-11-11，示例已改用现有 JWT 接口。本文是演示步骤，不是本次运行记录。
> 先走通一个场景，不新增业务接口，不直接修改订单或名额绕过业务流程

## 1. 这次演示什么

```text
管理员创建一个只有1个名额的摄影活动场次并发布
    → 用户A预约成功
    → 用户B没有抢到名额，申请候补
    → A取消预约，名额恢复
    → 后台任务将B转正，创建新订单和通知
    → B通过通知查看预约详情，再标记已读
```

这个流程把已有模块连起来，解决“每个接口单独会调用，但不知道整个项目怎么使用”的问题

成立条件：使用本地学习数据库，保留候补分配和站内通知 Outbox 任务，场次尚在预约时间内。默认用 MySQL 轮询演示，不需要打开 RabbitMQ 业务开关。要单独演示消息触发路径，见[第二版路线](08-v2-roadmap.md#v2-c用rabbitmq承载投递)。

启动步骤见[README](../README.md)，所有请求的基础地址记为`{{baseUrl}}`，例如`http://127.0.0.1:8080`

## 2. 先准备身份和时间

### 登录三个演示账号

先生成下节的 `demoTag`。用 `POST {{baseUrl}}/api/auth/register` 分别注册两个普通用户 A、B；没有本地管理员时，再注册一个演示管理员账号。注册不会授予管理员权限。

```json
{
  "email": "demo-a-{{demoTag}}@example.test",
  "password": "{{demoPassword}}",
  "confirmPassword": "{{demoPassword}}"
}
```

B 和管理员分别使用 `demo-b-{{demoTag}}@example.test`、`demo-admin-{{demoTag}}@example.test`。`demoPassword` 使用只在本机使用的测试密码，满足[注册密码规则](09-auth-registration-logout-design.md)。

已有本地管理员时直接使用。否则仅在本地演示库中，把刚注册的专用账号设为 `ADMIN`；将占位符换成实际生成的值，确认只影响该账号：

```sql
UPDATE app_user
SET system_role = 'ADMIN'
WHERE email = 'demo-admin-<实际 demoTag>@example.test' AND system_role = 'USER';
```

三个账号分别调用 `POST {{baseUrl}}/api/auth/login`，请求体只传 `email` 和 `password`，把返回的 `data.accessToken` 保存为 `adminToken`、`userAToken`、`userBToken`。角色变更后要重新登录管理员账号，旧令牌不自动取得新角色。若令牌过期，重新登录对应账号；不要把实际令牌写进共享文档。

### 不使用写死的日期

在本机PowerShell执行下面的代码，复制输出中的值到Apifox变量；程序使用服务器本地时间，本机演示应保证Java进程与Windows使用一致的时间和时区

```powershell
$demoNow = Get-Date
[ordered]@{
    baseUrl = 'http://127.0.0.1:8080'
    demoTag = [guid]::NewGuid().ToString('N')
    bookingStartTime = $demoNow.AddHours(-1).ToString("yyyy-MM-dd'T'HH:mm:ss")
    bookingEndTime = $demoNow.AddDays(1).ToString("yyyy-MM-dd'T'HH:mm:ss")
    startTime = $demoNow.AddDays(2).ToString("yyyy-MM-dd'T'HH:mm:ss")
    endTime = $demoNow.AddDays(2).AddHours(2).ToString("yyyy-MM-dd'T'HH:mm:ss")
} | ConvertTo-Json
```

这里让预约已经开放、明天截止、后天开始；隔天继续演示时重新生成时间并新建活动，不要认为漏传日期会自动采用当前时间

下面的`{{变量名}}`都需要先设置，尤其是JSON中不加引号的数字ID；未替换的模板不是可直接发送的最终JSON

## 3. 管理员准备活动

所有带JSON请求体的请求设置`Content-Type: application/json`，成功对象的ID从`data.id`读取，不要把活动ID、场次ID或用户ID互相代用

### 选择启用的分类和场馆

```http
GET {{baseUrl}}/api/categories
GET {{baseUrl}}/api/venues
```

分别从返回的`data`数组中选择一条，记录`categoryId`和`venueId`；如果为空，先按文末附录创建，不假设数据库ID从1开始

### 创建草稿

```http
POST {{baseUrl}}/api/admin/activities
Authorization: Bearer {{adminToken}}
Content-Type: application/json
```

```json
{
  "categoryId": {{categoryId}},
  "venueId": {{venueId}},
  "title": "摄影入门-{{demoTag}}",
  "summary": "一个名额的预约与候补演示",
  "description": "仅用于本地学习，演示取消预约后按队列自动转正"
}
```

预期状态为`DRAFT`，记录`data.id`为`activityId`

### 创建一个场次

```http
POST {{baseUrl}}/api/admin/activities/{{activityId}}/sessions
Authorization: Bearer {{adminToken}}
Content-Type: application/json
```

```json
{
  "startTime": "{{startTime}}",
  "endTime": "{{endTime}}",
  "bookingStartTime": "{{bookingStartTime}}",
  "bookingEndTime": "{{bookingEndTime}}",
  "locationDetail": "二层203活动室",
  "capacity": 1
}
```

记录`data.id`为`sessionId`，预期`capacity=1`、`remainingCapacity=1`、`status=SCHEDULED`

### 发布并查询

```http
POST {{baseUrl}}/api/admin/activities/{{activityId}}/publish
Authorization: Bearer {{adminToken}}
```

```http
GET {{baseUrl}}/api/activities?keyword={{demoTag}}&pageNum=1&pageSize=12
GET {{baseUrl}}/api/activities/{{activityId}}
```

依次发送，不需要请求体；预期发布后状态为`PUBLISHED`，公开列表能查到活动，详情的`sessions`中包含刚创建的场次

## 4. A预约，B候补

### A占用最后一个名额

```http
POST {{baseUrl}}/api/reservations
Authorization: Bearer {{userAToken}}
Content-Type: application/json
```

```json
{
  "sessionId": {{sessionId}}
}
```

预期`status=CONFIRMED`，记录`data.id`为`orderAId`

随后可以补两个边界检查：A 重复发送同一预约请求返回 409；B 换用 `userBToken` 发送同一预约请求，也因名额不足返回 409，不会产生第二份有效订单。

### B加入候补

```http
POST {{baseUrl}}/api/waitlists
Authorization: Bearer {{userBToken}}
Content-Type: application/json
```

```json
{
  "sessionId": {{sessionId}}
}
```

预期`status=WAITING`、`reservationOrderId=null`，记录`data.id`为`waitlistBId`

## 5. A取消，系统给B转正

```http
POST {{baseUrl}}/api/reservations/{{orderAId}}/cancel
Authorization: Bearer {{userAToken}}
```

不需要请求体，预期 A 的订单变为 `CANCELLED`。默认模式下，取消事务恢复名额，随后由独立后台任务处理候补；启用名额释放事件后，取消事务还会登记符合条件的 Outbox 事件。

使用B的身份查询：

```http
GET {{baseUrl}}/api/waitlists?pageNum=1&pageSize=10
Authorization: Bearer {{userBToken}}
```

最初可能仍为`WAITING`，后续应变为`SUCCESS`，并得到非空的`reservationOrderId`，记录为`orderBId`

后台任务每轮结束后等待5秒，查询、锁等待和其他待处理场次会增加等待时间，不能承诺5秒内一定转正；持续未变化时按README排查开关、时间、名额和异常日志，不要直接改数据库把候补标记成成功

## 6. B读取通知并查看订单

```http
GET {{baseUrl}}/api/notifications?isRead=0&pageNum=1&pageSize=10
Authorization: Bearer {{userBToken}}
```

找到`type=WAITLIST_SUCCESS`的通知，记录：

| 字段 | 记录为 | 用途 |
| --- | --- | --- |
| `id` | `notificationId` | 标记这条通知已读 |
| `bizType` | 应为`RESERVATION_ORDER` | 说明关联的是预约订单 |
| `bizId` | 应等于`orderBId` | 查询该订单详情 |

```http
GET {{baseUrl}}/api/reservations/{{orderBId}}
Authorization: Bearer {{userBToken}}
```

预期返回B的新订单、摄影活动标题、场馆地址、二层203活动室、场次时间和`CONFIRMED`状态

这里模拟以后点击通知的请求，当前还没有真实前端页面；查询详情不会自动标记通知已读

继续查询未读数量，再单独标记已读：

```http
GET {{baseUrl}}/api/notifications/unread-count
Authorization: Bearer {{userBToken}}
```

```http
POST {{baseUrl}}/api/notifications/{{notificationId}}/read
Authorization: Bearer {{userBToken}}
```

新建的B只有本次一条通知时，未读数量应从1变成0；标记已读成功返回`data:null`是正常的无数据成功响应，再次标记也应成功且保留首次已读时间

最后补充归属检查：用A的身份查询B的`orderBId`应返回404；用A查看自己的`orderAId`仍应返回已取消历史，不会被B的新订单覆盖

## 7. 演示完成的标准

- A的订单为CANCELLED，B的订单为CONFIRMED，两者订单ID不同
- B的候补为SUCCESS，关联B的新订单
- 场次容量为1，最终剩余名额为0，不会因查看详情再次扣减
- B的通知关联正确订单，单独标记后未读数量为0
- 已使用的活动和订单保留历史，不通过删表、改库存或复用旧订单来重置演示

本轮手工演示会保留新建的数据，建议在独立的本地学习库执行；重复演示使用新的demoTag、用户和活动，不修改原有业务数据

## 附录：没有启用的分类和场馆时

有现成记录时跳过本节；创建成功后分别记录响应的`data.id`，分类名称使用demoTag避免重复

```http
POST {{baseUrl}}/api/admin/categories
Authorization: Bearer {{adminToken}}
Content-Type: application/json
```

```json
{
  "name": "演示-{{demoTag}}",
  "sortOrder": 100
}
```

```http
POST {{baseUrl}}/api/admin/venues
Authorization: Bearer {{adminToken}}
Content-Type: application/json
```

```json
{
  "name": "演示文化中心-{{demoTag}}",
  "city": "成都",
  "district": "武侯区",
  "address": "演示路100号",
  "description": "仅用于本地学习的虚构场馆",
  "contactPhone": "10000000000"
}
```

这些是本地演示数据，地址和联系电话不可用于实际联系。管理接口缺少有效令牌返回 401，普通用户令牌返回 403。
