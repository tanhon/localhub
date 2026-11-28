---
title: 谁能读 LocalHub 的会话
template: doc
lang: zh
---

Java 用登录令牌确认用户身份。Python 用已确认的用户 ID 检查会话归属，通过后才读取 LangGraph 检查点。

## A 用同一句追问比较两个账号

```sequence
账号 A -> Python: 令牌 A，POST /conversations
Python -> Java: 令牌 A，GET /api/auth/me
Java --> Python: 已确认的用户 ID A
Python -> SQLite: 写入会话 ID 与用户 ID A
Python --> 账号 A: HTTP 201，会话 ID
账号 B -> Python: 令牌 B，POST /chat，提交 A 的会话 ID
Python -> Java: 令牌 B，GET /api/auth/me
Java --> Python: 已确认的用户 ID B
Python -> SQLite: 按会话 ID 与用户 ID B 查询
SQLite --> Python: 没有匹配行
Python --> 账号 B: HTTP 404，会话不存在
```

账号 A 用自己的令牌提交同一个会话 ID 时，查询能匹配到一行。Python 此时才用会话 ID 作为 `thread_id`，进入原来的会话图。

## B 三个值从哪里来

| 值 | 来源 | 用途 |
|---|---|---|
| `accessToken` | Java 登录接口签发，客户端放进 `Authorization` | 由 Java 在每次请求中验证身份 |
| `owner_user_id` | Java `/api/auth/me` 返回的用户 ID | 创建时和会话 ID 一起写入，聊天时用于匹配归属 |
| `conversation_id` | Python 创建会话时生成 | 客户端带回，通过归属校验后用于定位检查点 |

`conversation_owners` 保存会话与用户的关系。LangGraph 的检查点保存会话状态。两份数据都在 SQLite 文件里。程序将确认过的用户 ID 用于查表，交给会话图的参数只有问题和会话 ID。

## C 在 Swagger 里验证

在 VS Code 选择「活动会话归属调试」并按 F5，打开 `http://127.0.0.1:8006/docs`。用「Authorize」填账号 A 的 `accessToken`。Swagger 会在调用时加上 `Bearer` 前缀。

先调用 `POST /conversations`，拿到会话 ID。再调用 `POST /chat`，提交这个会话 ID 和活动查询问题。换成账号 B 的令牌，用同一个会话 ID 再请求一次，预期返回 404。退出授权后再试，预期返回 401。

如果需要取得本地账号的令牌，可以在 PowerShell 输入下面的命令。登录邮箱填在凭据窗口的用户名处。命令把令牌复制到剪贴板。

```powershell
$localHubLogin = Get-Credential -Message '输入 LocalHub 本地测试账号的邮箱和密码'
$localHubBody = @{
    email = $localHubLogin.UserName
    password = $localHubLogin.GetNetworkCredential().Password
} | ConvertTo-Json
$localHubResponse = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8080/api/auth/login' -ContentType 'application/json' -Body $localHubBody
Set-Clipboard -Value $localHubResponse.data.accessToken
```

## D 登录一次后让浏览器带上会话

`_28` 是本机登录练习。停掉其他正在使用这份会话数据库的练习进程，在 `agent-learning` 目录启动它。

```powershell
uv run --locked --env-file .env.accounts --env-file ../agent-service/.env `
  python -X utf8 -m uvicorn _28_local_activity_login_api:app `
  --host 127.0.0.1 --port 8007 --no-proxy-headers
```

打开 `http://127.0.0.1:8007/docs`。向 `POST /login` 提交 `{}` 时，Python 用普通用户 A 登录 Java。提交 `{"profile":"user_b"}` 或 `{"profile":"admin"}` 可切换账号。

Java 的令牌留在 Python 内存中。浏览器收到的是含随机会话编号的 Cookie，然后自动带它请求 `/conversations` 和 `/chat`。Python 用这个编号取回令牌，并请 Java 验证身份。进程重启后需要重新登录，SQLite 中的对话可以继续使用。

[本机登录代码](/D:/Springboot/localhub/agent-learning/_28_local_activity_login_api.py) · [FastAPI 设置响应 Cookie](https://fastapi.tiangolo.com/advanced/response-cookies/)

[Python 会话归属源码](/D:/Springboot/localhub/agent-learning/_27_activity_owned_conversation_api.py) · [Java 当前用户接口](/D:/Springboot/localhub/src/main/java/com/localhub/auth/controller/AuthController.java:114) · [FastAPI HTTPBearer 文档](https://fastapi.tiangolo.com/reference/security/)
