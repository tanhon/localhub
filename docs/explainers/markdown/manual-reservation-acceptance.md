---
title: LocalHub 单名额预约人工验收
lang: zh
template: doc
file: manual-reservation-acceptance
---
用 Apifox 和三个账号验收普通预约。管理员发布单名额场次，A 占位，B 候补。A 取消后，确认 B 转正、收到通知并标记已读。第 G 节列出热点场次的验收入口。

## A 启动应用

使用本机 MySQL 学习库。新版普通预约也会查 `hot_session_control`。本机 `localhub` 库已核对存在 `hot_session_control` 和 `hot_command_result`。如果换了旧库且缺表，在目标库执行仓库的 [schema.sql](../../../src/main/resources/db/mysql/schema.sql)。

如果 Redis Cluster 尚未启动，从项目根目录运行脚本。已有集群时检查节点和撤销就绪标记。下面的端口对应本地默认配置。

```powershell
.\scripts\start-local-redis-cluster.ps1
redis-cli -p 7001 CLUSTER INFO
'GET localhub:auth:{auth-revocation}:ready' | redis-cli -c -p 7001
```

预期 `cluster_state:ok`，就绪标记为 `1`。如果是刚创建、从未用于签发令牌的演示集群，按 README 初始化标记。已有集群缺标记时，先按 README 的恢复流程核对数据。

IDEA 的 `LocalHubApplication` 运行配置中，将工作目录设为 `D:\Springboot\localhub`。在 Program arguments 填入下面一行。

```text
--spring.profiles.active=local --server.address=127.0.0.1 --localhub.hot-reservation.enabled=false --localhub.messaging.rabbitmq.enabled=false --localhub.waitlist.capacity-events.enabled=false --localhub.waitlist.allocation.enabled=true --localhub.outbox.processing.enabled=true
```

本次由候补轮询转正，Outbox 生成站内通知。启动日志应显示 `local` 已激活。用 Apifox 请求 `GET /actuator/health`，预期返回 `UP`。见 [本地启动和认证配置](../../../README.md)。

## B 在 Apifox 配置本地环境

在本机 Apifox 中，当前打开的是 `GET LocalHub`，右上角选的是「本地 Mock」。点击环境下拉旁的 `≡`，打开「环境管理」。选择「新建环境」，命名为 `LocalHub 本机`。默认服务的「前置 URL」填 `http://127.0.0.1:8080`。保存后，回到右上角的下拉框选中 `LocalHub 本机`。[Apifox 环境管理](https://docs.apifox.com/environments-and-services)

运行以下 PowerShell。回到环境编辑页，将输出的键逐项填入「变量名」，将对应值填入「本地值」。变量名直接写 `baseUrl` 这样的名字。JSON 外层引号只用于显示，填值时复制引号里面的内容。

```powershell
$demoNow = Get-Date
[ordered]@{
    baseUrl = 'http://127.0.0.1:8080'
    demoTag = (Get-Date -Format 'yyyyMMdd-HHmmss')
    bookingStartTime = $demoNow.AddHours(-1).ToString("yyyy-MM-dd'T'HH:mm:ss")
    bookingEndTime = $demoNow.AddDays(1).ToString("yyyy-MM-dd'T'HH:mm:ss")
    startTime = $demoNow.AddDays(2).ToString("yyyy-MM-dd'T'HH:mm:ss")
    endTime = $demoNow.AddDays(2).AddHours(2).ToString("yyyy-MM-dd'T'HH:mm:ss")
} | ConvertTo-Json
```

先加 `demoPassword`。它是 A、B 使用的本地测试密码，至少 15 个字符。令牌和后续返回的 ID 可以拿到后再加。密码和令牌填在「本地值」列。[Apifox 变量](https://docs.apifox.com/global-environment-session-variables)

## C 先发健康检查，再登录

在左侧「快捷请求」下点「+ 新建」，也可按 `Ctrl+T`。编辑器上方左侧选方法，右侧填 URL，再点击紫色「发送」。本清单里的路径统一在同一个 URL 输入框前加 `{{baseUrl}}`。有已导入接口时，可以在它的「调试」页填写同样的参数。[Apifox 快捷请求](https://docs.apifox.com/quick-request)

先选 `GET`，URL 填 `{{baseUrl}}/actuator/health`。请求页面中的 `Params`、`Body`、`Auth` 保持空白或无鉴权。点击「发送」，在下方响应 `Body` 查看 `status`，应为 `UP`。如果仍请求了 `/` 或地址不对，在下方「实际请求」里核对展开后的 URL。[Apifox 实际请求](https://docs.apifox.com/actual-request)

后续每条请求都按这个页面填写：

| 页面位置 | 怎么填 |
| --- | --- |
| 方法和 URL | 选 `GET` 或 `POST`，在同一行填 `{{baseUrl}}/api/...`。路径中的 ID 引用环境变量。 |
| `Params` | 分页和筛选用 `Query 参数`，每项填写一行「参数名」和「参数值」。表中带 `?` 的 URL 也可直接粘贴。二选一，避免重复添加。 |
| `Body` | 创建和注册类请求选择 `JSON`，粘贴对应请求体。查询、发布、取消和标记已读使用 `none` 或留空。数字 ID 变量不加引号。 |
| `Auth` | 按请求使用指定账号。类型选 `Bearer Token`，Token 框填 `{{adminToken}}`、`{{userAToken}}` 或 `{{userBToken}}`。Apifox 会自动加 `Bearer`。公开、注册和登录请求选无鉴权。 |
| 下方响应 | 点击「发送」后，看 HTTP 状态和响应 `Body`。创建结果的 `data.id` 要保存到下一步使用的环境变量。 |

[Apifox 请求体](https://docs.apifox.com/request-params-and-body) · [Bearer Token](https://docs.apifox.com/authorization-types#bearer-token) · [发送与查看响应](https://docs.apifox.com/send-request)

注册 A 时选 `POST`，URL 填 `{{baseUrl}}/api/auth/register`。点击 `Body` → `JSON`，粘贴以下内容，点「发送」。

```json
{
  "email": "demo-a-{{demoTag}}@example.test",
  "password": "{{demoPassword}}",
  "confirmPassword": "{{demoPassword}}"
}
```

B 使用同一请求，把邮箱改为 `demo-b-{{demoTag}}@example.test` 后发送。管理员用已有本地 `ADMIN` 账号。没有管理员时，按 [演示文档的账号准备步骤](../../07-mvp-demo.md#2-先准备身份和时间) 创建专用管理员。

登录用新的快捷请求。方法选 `POST`，URL 填 `{{baseUrl}}/api/auth/login`。A 的 `Body` → `JSON` 如下。

```json
{
  "email": "demo-a-{{demoTag}}@example.test",
  "password": "{{demoPassword}}"
}
```

A、B、管理员依次登录。B 换成 B 的邮箱，管理员换成自己的邮箱和口令变量。每次发送后复制响应 `data.accessToken` 的字符串内容，在右上角「环境管理」写入对应的本地变量 `userAToken`、`userBToken`、`adminToken` 并保存。用三个令牌各发一次 `GET {{baseUrl}}/api/auth/me`，确认登录身份。管理员的 `data.systemRole` 应为 `ADMIN`。

## D 创建并发布单名额场次

1. 新建两个 `GET`，分别填 `{{baseUrl}}/api/categories` 和 `{{baseUrl}}/api/venues`。发送后从各自的 `data` 数组选一条。将两条记录的 `id` 分别存到环境变量 `categoryId` 和 `venueId`。
2. 新建 `POST {{baseUrl}}/api/admin/activities`。`Auth` 选管理员，`Body` 选 `JSON` 并粘贴下方内容。发送后确认 `data.status=DRAFT`，保存 `data.id` 为 `activityId`。

```json
{
  "categoryId": {{categoryId}},
  "venueId": {{venueId}},
  "title": "摄影入门-{{demoTag}}",
  "summary": "单名额预约与候补验收",
  "description": "摄影体验活动，包含签到、构图练习和作品交流。"
}
```

3. 新建 `POST {{baseUrl}}/api/admin/activities/{{activityId}}/sessions`。`Auth` 选管理员，`Body` 选 `JSON` 并粘贴下方内容。发送后确认 `data.capacity=1` 和 `data.remainingCapacity=1`。保存 `data.id` 为 `sessionId`。

```json
{
  "startTime": "{{startTime}}",
  "endTime": "{{endTime}}",
  "bookingStartTime": "{{bookingStartTime}}",
  "bookingEndTime": "{{bookingEndTime}}",
  "locationDetail": "二层活动室",
  "capacity": 1
}
```

4. 新建 `POST {{baseUrl}}/api/admin/activities/{{activityId}}/publish`。`Auth` 选管理员，`Body` 留空。发送后确认 `data.status=PUBLISHED`。再发公开请求 `GET {{baseUrl}}/api/activities/{{activityId}}`，确认 `data.sessions` 中有该场次。

## E A 占位，B 候补，A 取消

预约和加入候补共用下面的请求体。取消请求的 Body 留空。

```json
{
  "sessionId": {{sessionId}}
}
```

| 顺序 | 身份 | 请求 | 预期结果 |
| --- | --- | --- | --- |
| 1 | A | `POST /api/reservations` | `CONFIRMED`。保存 `data.id` 为 `orderAId`。 |
| 2 | B | `POST /api/reservations` | HTTP `409`，名额已满。 |
| 3 | B | `POST /api/waitlists` | `WAITING`，`reservationOrderId=null`。保存 `data.id` 为 `waitlistBId`。 |
| 4 | A | `POST /api/reservations/{{orderAId}}/cancel` | `CANCELLED`。 |
| 5 | B | `GET /api/waitlists?pageNum=1&pageSize=10` | 在 `data.records` 找 `waitlistBId`。转为 `SUCCESS` 后，将 `reservationOrderId` 保存为 `orderBId`。 |

做第 2 步时，可以直接复用第 1 步的预约请求。在 `Auth` 把 Token 改为 `{{userBToken}}`，保留原 URL 和 Body，再点「发送」。第 4 步单独建请求，用 `{{userAToken}}` 并清空 Body。第 5 步用 `{{userBToken}}`，查询参数可在 `Params` 填 `pageNum=1` 和 `pageSize=10`。

最后一步若暂时为 `WAITING`，隔几秒再发送同一个 `GET`。候补分配和通知生成各自运行。持续未变化时检查对应任务开关、预约窗口和应用日志。

## F 核对通知、订单和已读状态

先在通知列表请求的 `Params` 加三行 `isRead=0`、`pageNum=1`、`pageSize=10`。`Auth` 使用 `{{userBToken}}`。下表中的地址也可直接带查询字符串填写。

| 顺序 | 身份 | 请求 | 预期结果 |
| --- | --- | --- | --- |
| 1 | B | `GET /api/notifications?isRead=0&pageNum=1&pageSize=10` | 在 `data.records` 找到 `WAITLIST_SUCCESS`。`bizType=RESERVATION_ORDER`，`bizId=orderBId`。保存该条 `id` 为 `notificationId`。 |
| 2 | B | `GET /api/reservations/{{orderBId}}` | `CONFIRMED`，且 `orderBId` 与 `orderAId` 不同。 |
| 3 | B | `GET /api/notifications/unread-count` | `data=1`。 |
| 4 | B | `POST /api/notifications/{{notificationId}}/read` | Body 留空。成功时 `data=null`。 |
| 5 | B | `GET /api/notifications/unread-count` | `data=0`。 |
| 6 | A | `GET /api/reservations/{{orderAId}}` | A 的订单仍为 `CANCELLED`。 |
| 7 | 无 | `GET /api/activities/{{activityId}}` | 找到同一场次，最终 `remainingCapacity=0`。 |

有时 B 已经转正，通知仍在等待下一轮 Outbox 处理。查询时先用本次订单 ID 匹配 `bizId`。

标记已读后，可以把通知列表 `Params` 里的 `isRead` 改为 `1` 再发送。找到同一个 `notificationId`，核对 `isRead=1` 和 `readAt` 已填写。

记录活动 ID、场次 ID、两笔订单 ID、候补 ID 和通知 ID。验收通过后，把结果登记到项目文档，再删除 backlog 对应条目。

## G 如果同时验收热点预约

另建一个单名额场次，使用新的 A、B 账号。按 README 准备 Redis Cluster 和 RabbitMQ Stream。启用 `localhub.hot-reservation.enabled`，配置可达的 Stream 节点。将此次启动配置的 `localhub.hot-reservation.session-ids` 设为 `[]`，再通过接口登记本次场次。保持 Outbox 通知处理开启。见 [热点预约配置](../../../README.md#热点预约写侧)。

管理员调用 `PUT /api/admin/hot-sessions/{{sessionId}}`。再查 `GET /api/admin/hot-sessions/{{sessionId}}`，等 `data.phase=READY`。

下面三步都发 `POST /api/hot-sessions/{{sessionId}}/commands`。每次新操作都用新的小写 UUID，可用 PowerShell 的 `[guid]::NewGuid().ToString()` 生成。

| 身份 | 请求体字段 | 最终结果 |
| --- | --- | --- |
| A | `requestId`、`type: RESERVE` | `SUCCEEDED`，`data.businessId` 是 A 的订单 ID。 |
| B | `requestId`、`type: JOIN_WAITLIST` | `SUCCEEDED`，`data.businessId` 是 B 的候补 ID。 |
| A | `requestId`、`type: CANCEL_RESERVATION`、`targetId` 为 A 的订单 ID | `SUCCEEDED`。再查 B 的候补列表，预期 `SUCCESS`。 |

HTTP `202` 表示申请已入日志。用提交时的账号请求 `GET /api/hot-sessions/{{sessionId}}/commands/{{requestId}}` 查看最终结果。遇到 `503` 且 `data.status=UNKNOWN` 时，保留原申请号查询或用相同参数重试。

B 转正后沿用第 F 节的订单、通知和已读检查。热点直约成功时，A 还会收到 `RESERVATION_CONFIRMED` 通知。
