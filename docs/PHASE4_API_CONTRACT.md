# FocusBuddy 0.4.1 HTTP API

## 1. 运行前提与通用约定

| 项 | 约定 |
|---|---|
| 基址 | 后端 `http://127.0.0.1:8123`，应用 context-path 为 `/api`，即实际路径 `${base}/api/focusbuddy/...`；前端开发代理默认转发 `/api`，**不要再叠加一层 `/api`** |
| 启动 Profile | `prod` 使用正式账户；`local` 提供本地密码登录；`local,focusbuddy-dev` 是回环限定的固定开发身份 |
| 身份 | 业务数据按服务端当前账号隔离。客户端不传可信 `userId` |
| 访问限制 | 生产网页与 API 使用同源 HTTPS。生产 CORS 拒绝跨源请求，固定开发身份仅限本机 |
| 时间 | ISO-8601 UTC 字符串（如 `2026-11-01T13:39:50.351990Z`）；后端为时间唯一权威，前端只展示 |
| 缓存 | 全部响应带 `Cache-Control: no-store`；前端不要做本地时间凭证 |
| 字段风格 | 普通接口为 **camelCase**；例外：`/events/{id}` 与 `/stats/overview` 为 **snake_case**（字段见对应小节） |
| 错误体 | `{"code": "...", "message": "..."}`，`code` ∈ `INVALID_REQUEST`(400)、`FORBIDDEN`(403)、`NOT_FOUND`(404)、`CONFLICT`(409)、`STORAGE_UNAVAILABLE`(503)、`INTERNAL_ERROR`(500) |
| 请求体 | 严格 JSON：拒绝未知字段、重复字段、尾随内容；上限 16 KB（聊天 16 KB） |
| 幂等键 | 仅"创建任务"和"一步启动会话"要求 `Idempotency-Key` 头，格式 UUID；同键同内容重放返回原资源，同键不同内容 409 |

## 2. 身份

### `GET /api/focusbuddy/me`
响应 `200`：
```json
{ "id": 1, "displayName": "FocusBuddy Local A", "identityMode": "LOCAL_DEVELOPMENT" }
```
上例适用于固定开发身份。账户模式返回 `identityMode: AUTHENTICATED`，无有效会话时返回 `401`。

账户模式下先 GET `/api/focusbuddy/auth/csrf`，读取 `headerName` 和 `token`。注册与登录分别 POST `/api/focusbuddy/auth/register` 和 `/api/focusbuddy/auth/login`，请求体提供 `username` 和 `password`，并带上令牌头与会话 Cookie。成功返回 204。退出登录 POST `/api/focusbuddy/auth/logout`。会话建立后重新获取 CSRF 令牌再写入。

## 3. 任务

### `POST /api/focusbuddy/tasks`
请求头：`Idempotency-Key: <UUID>`、`Content-Type: application/json`
```json
{ "title": "准备组会", "category": "study", "steps": ["列出要点", "写第一张幻灯片"] }
```
成功后返回 `200` 任务详情（见下）。`steps` 必须 2–5 条；同键重放返回原任务，同键不同内容 `409`。

可选 `deadlineAt` 设定任务截止时间，可选 `stepDeadlines` 按 `steps` 的位置一一对应。各时间可为 `null` 或带时区的 ISO-8601 字符串。提交时将时间统一为 UTC 毫秒精度并纳入幂等校验。省略全部截止时间兼容旧请求指纹。

### `GET /api/focusbuddy/tasks?limit=20&beforeId=123`
只读列表，仅当前用户，`id` 倒序稳定排序；`limit` 1–50（默认 20）；`beforeId` 为游标（可选）。
```json
{
  "items": [
    { "id": 6, "title": "准备组会", "category": "study", "status": "TODO",
      "version": 0, "createdAt": "...", "updatedAt": "...", "completedAt": null, "deadlineAt": null }
  ],
  "nextBeforeId": null,
  "nextCursor": null
}
```
`nextBeforeId` 为 `null` 表示没有下一页；否则下次请求带上它。

工作台和任务页用 `deadlineOrder=asc` 或 `desc` 请求数据库截止时间排序。两种方向均把空值放在最后，同一时间按 `id` 倒序。后续页带原方向和上一页的 `nextCursor`，不再发送 `beforeId`。截止时间编辑后重新从第一页读取。

### 自定义和随机顺序

- `GET /api/focusbuddy/tasks?sort=custom|random` 返回数据库持久化的顺序，待执行任务在前，终态任务在后。两种模式均用 `nextCursor` 翻页。游标包含模式和版本，版本过期返回 409，需重读第一页。截止时间与持久化顺序的列表均返回 `orderVersion`。
- `PUT /api/focusbuddy/tasks/order` 接受 `{"version":0,"action":"SHUFFLE"}` 或 `{"version":0,"action":"MOVE","id":7,"direction":-1}`。`-1` 向上，`1` 向下。提交当前列表的版本，成功返回新的 `orderVersion`。手动与随机结果各自保存。任务初始顺序按 ID 从小到大。
- `GET /api/focusbuddy/tasks/{id}/step-order` 返回 `version`、可互换边界 `links`、自定义顺序 `customIds` 和随机顺序 `randomIds`。版本只属于当前任务。未生成时 ID 顺序与原步骤一致。
- `PUT /api/focusbuddy/tasks/{id}/step-order` 支持同样的 `SHUFFLE` 和 `MOVE`，还支持 `{"version":0,"action":"FLEXIBLE","links":[1]}`，将原始列表相邻的第 1、2 步放在同一可互换组。相连边界形成一整组，编辑边界会恢复两份原始顺序。只有同组且彼此相邻的待执行步骤可交换，已完成步骤固定。成功返回新的完整步骤顺序。
- 后续日程模块可分页读取任务顺序、筛选待执行状态，再读取每项任务的具体步骤顺序及可互换范围。任务详情的截止时间排序仍是展示视图。

### `GET /api/focusbuddy/tasks/{id}`
```json
{
  "id": 6, "title": "准备组会", "category": "study", "status": "TODO", "version": 0,
  "createdAt": "...", "updatedAt": "...", "completedAt": null, "deadlineAt": null,
  "steps": [
    { "id": 7, "stepOrder": 1, "description": "列出要点", "status": "TODO", "completedAt": null, "deadlineAt": null }
  ]
}
```
`status` ∈ `TODO` / `IN_PROGRESS` / `COMPLETED` / `CANCELLED`；步骤 `status` ∈ `TODO` / `COMPLETED`。不存在或不属于当前用户统一 `404`。

### `PUT /api/focusbuddy/tasks/{id}/deadline` 和 `PUT /api/focusbuddy/tasks/{id}/steps/{stepId}/deadline`

请求体仅包含 `deadlineAt`，传 `null` 清除，传带时区的时间设定。成功返回完整任务详情。已完成、取消的任务为只读。步骤可晚于任务截止时间，界面会提示。详情接口保留原始 `stepOrder`，详情页只对当前任务的完整步骤集应用排序。

### `POST /api/focusbuddy/tasks/{id}/steps/{stepId}/complete`
无请求体。完成后返回任务详情；重复调用幂等（不重复写事件）；已取消/已完成任务 `409`。

### `POST /api/focusbuddy/tasks/{id}/complete`
无请求体。成功返回任务详情（`status=COMPLETED`、`completedAt` 非空）；重复调用幂等（版本与完成时间不变）；已取消任务 `409`；不要求步骤全部完成。

### `POST /api/focusbuddy/tasks/{id}/cancel`
无请求体。成功返回任务详情（`status=CANCELLED`）；任务仍有 `RUNNING`/`PAUSED` 会话时 `409` 且会话保持原状；重复调用幂等；已完成任务 `409`；取消后该任务不能再开新专注。

### 用户自述反馈

`POST /api/focusbuddy/tasks/{id}/feedback`
```json
{ "sessionId": 2, "reportedStarted": true }
```
`sessionId` 可省略（任务级自述），非空时必须属于当前用户与同一任务。成功 `200`：
```json
{ "id": 21, "taskId": 6, "sessionId": 2, "reportedStarted": true, "createdAt": "..." }
```
已取消/已完成任务 `409`；反馈不会自动产生，也不改任务或计时状态。

`GET /api/focusbuddy/tasks/{id}/feedback?limit=10`
```json
{ "items": [ { "id": 21, "taskId": 6, "sessionId": 2, "reportedStarted": true, "createdAt": "..." } ] }
```
`limit` 1–20（默认 10），按 `id` 倒序。

## 4. 专注会话

### `POST /api/focusbuddy/tasks/{taskId}/sessions`（唯一开始入口）
请求头：`Idempotency-Key: <UUID>`、`Content-Type: application/json`
```json
{ "stepId": 7, "durationSeconds": 1500 }
```
`stepId` 可省略；`durationSeconds` 60–7200。成功 `200` 返回会话（见下），并原子写入 RUNNING、绝对截止时间与两条事件；同键重放返回原会话、同键不同内容 `409`；已有未到期活跃会话 `409`；已取消任务 / 禁用用户被拒绝。

### 会话对象
```json
{
  "id": 2, "taskId": 6, "stepId": 7, "status": "RUNNING", "durationSeconds": 120,
  "startAt": "...", "dueAt": "...", "remainingSeconds": 120, "serverTime": "...",
  "endedAt": null, "endReason": null, "version": 1, "createdAt": "...", "updatedAt": "..."
}
```
- `status` ∈ `CREATED` / `RUNNING` / `PAUSED` / `ENDED` / `CANCELLED`；HTTP 只会产生 `RUNNING` 起的会话（`CREATED` 为内部/测试夹具）。
- `remainingSeconds`：`RUNNING` 由服务端按 `dueAt - serverTime` 向上取整计算（可能因请求耗时略小于初始值）；`PAUSED` 为暂停时保存的剩余秒数；终态为剩余快照。
- `serverTime`：计算这些值的服务端时刻，前端可用它做倒计时基准，但**刷新/重连必须重新请求**，不能用 `setInterval` 或 localStorage 作为计时事实。

### `GET /api/focusbuddy/sessions/active`
有活跃会话（`RUNNING`/`PAUSED`）返回会话对象；没有则 `404 NOT_FOUND`。

### `GET /api/focusbuddy/sessions/{id}`
按 ID 读取当前用户的会话；不存在或越权 `404`。

### `POST /api/focusbuddy/sessions/{id}/pause` / `resume` / `end` / `cancel`
无请求体，均返回会话对象：
- `pause`：`RUNNING → PAUSED`，清空 `dueAt`、保存剩余秒数；已到期的会话直接结算为 `ENDED` + `EXPIRED` 返回（200）。
- `resume`：`PAUSED → RUNNING`，保留首次 `startAt`，按保存的剩余重算 `dueAt`。
- `end`：`RUNNING`/`PAUSED → ENDED`（`endReason=USER_ENDED`）；已到期先结算为 `EXPIRED`。
- `cancel`：`RUNNING`/`PAUSED → CANCELLED`（不结束任务）；`ENDED` 不可取消（409）。
- 重复调用对应同一状态时返回当前状态（幂等）；非法状态 `409`。

## 5. 历史证据与统计

### `GET /api/focusbuddy/events/{eventId}`（snake_case）
```json
{
  "event_id": "21", "event_time": "...", "event_type": "USER_REPORTED_STARTED",
  "task_id": "6", "task_title": "准备组会", "category": "study",
  "current_task_status": "TODO", "session_id": "2",
  "payload": { "schema_version": 1, "reported_started": true, "source": "USER" }
}
```
仅当前用户可见的事件；不存在/越权/已删除统一 `404`。ID 均为十进制字符串，`payload` 为服务端公开投影，不得由前端改写。

### `GET /api/focusbuddy/stats/overview?from=<ISO>&to=<ISO>`（snake_case）
必须且只能带 `from`、`to` 两个参数（不可加其它参数或请求体）。
```json
{
  "from": "2026-11-01T12:39:50Z", "to": "2026-11-01T14:39:50Z",
  "tasks": { "completed_count": 1 },
  "sessions": { "expired_count": 0, "user_ended_count": 1 },
  "self_reports": { "started_count": 1, "not_started_count": 0 }
}
```
三类数字分别统计，不可相加成"成功率"或"实际投入"；接口只读、不触发结算。

## 6. 偏好

### `GET /api/focusbuddy/preferences`
```json
[ { "key": "reply_style", "value": "简短", "source": "USER" } ]
```

### `PUT /api/focusbuddy/preferences`
```json
{ "key": "reply_style", "value": "简短", "source": "USER" }
```
当前仅允许 `key=reply_style`、`value` ∈ `简短`/`详细`、`source=USER`；返回 `200` 单条偏好。

### `DELETE /api/focusbuddy/preferences?key=reply_style`
仅允许一个 `key`、无请求体；成功 `204`。

## 7. 任务拆解候选与 Agent 对话

### `POST /api/focusbuddy/task-suggestions`
```json
{ "description": "明天下午要准备组会，但一直没开始" }
```
成功 `200` 返回未保存候选：
```json
{ "title": "...", "steps": ["...", "..."], "suggestedFirstStep": "...",
  "suggestedTimeboxSeconds": 120, "reason": "...", "evidenceRecordIds": [] }
```
候选**不会落库**，必须由用户确认后调用 `POST /tasks`。模型不可用/超时/输出不合法时返回错误码，前端需提供手动填写退路。

### `POST /api/focusbuddy/chat`
```json
{ "message": "帮我看看昨天那个任务现在什么状态", "conversationId": null, "category": "study" }
```
`conversationId` 可选 UUID（续聊）；`category` 可选。成功 `200`：
```json
{
  "reply": "...",
  "toolResults": [ { "toolName": "get_task_status", "result": { "code": "NOT_FOUND" } } ],
  "conversationId": "...",
  "evidence_record_ids": [],
  "evidence_status": "GENERAL_ADVICE",
  "evidence_records": []
}
```
非流式；工具只能只读或返回待确认动作，模型不能隐式创建任务或启动计时；确认保存仍走确定性 REST。

`VERIFIED_REFERENCES` 的 `reply` 由服务端用复验通过的事件编号、任务编号和用户自述生成，引用详情仍在 `evidence_records`。引用拒绝沿用 `INVALID_EVIDENCE`。`GENERAL_ADVICE` 可以包含模型建议，其自然语言未做通用语义核查。

### `POST /api/focusbuddy/chat/stream`

请求 JSON、可信身份、CSRF 与非流式入口一致。返回 `text/event-stream`，每条命名事件的 `data` 是单行 JSON。注释帧用于保活。

| 事件 | 内容 |
|---|---|
| `delta` | `{"text":"先打开资料。"}`。仅发送模型 JSON 首字段 `reply` 中的正文，作为尚未校验的预览。其他合法字段顺序仍可正常完成 |
| `tool` | `{"toolName":"get_task_status","phase":"running"}` 或 `finished`。工具名来自白名单，只包含执行阶段 |
| `done` | 与非流式入口相同的最终 DTO。工具候选与已验证历史引用以此事件为准 |
| `app_error` | 脱敏的 `code` 和 `message`。缺少 `done` 的提前断流、取消或出错均按未完成处理 |

两种入口共享模型轮次、工具预算、工具结果、引用校验与最终正文生成。预览显示「生成中，尚未核验」，合法的首个 `done` 经客户端结构校验和身份复核后才进入正式记录。拒绝、超时、取消、断流或页面卸载会清除预览。前端主动取消会中断 Fetch，服务端在连接写入失败或超时后取消模型订阅。重试由用户触发，工具候选保存继续走原确认接口。

## 8. 账户、部署与范围

**当前账户认证。** 在 `focusbuddy & (!focusbuddy-dev | prod)` 下，使用用户名和密码注册或登录会建立 Spring Security 会话。微信扫码确认后，由创建登录票据的浏览器兑换票据并建立同类会话。会话由 Spring Session JDBC 持久化，浏览器通过 `FOCUSBUDDY_SESSION` Cookie 携带会话。已绑定的微信和密码凭证对应同一个 `app_user.id`。扫码登录及绑定已通过模拟微信验收，真实微信扫码待核实。

业务接口由 `CurrentUserProvider` 从服务端会话中的认证主体获取账号 ID，并读取对应的 `ACTIVE` 用户。账户模式下 `GET /api/focusbuddy/me` 返回 `identityMode: AUTHENTICATED`，会话缺失或失效时返回 `401`。切换账号需先退出当前会话，再重新登录。

第 1、2 节的固定开发身份和 `LOCAL_DEVELOPMENT` 响应示例适用于 `focusbuddy-dev & !prod` 的本机开发模式。该模式仅允许本机回环访问，由 `FOCUSBUDDY_DEV_USER_ID` 指定身份。

- 任务/步骤删除、步骤重开、任务重开；任务编辑。
- 用户自述之外的自由文本反馈、情绪识别或任何诊断类字段。
- Linux 部署步骤见 [展示版部署](../deploy/showcase/README.md)。展示版关闭微信登录与绑定。

## 9. 最小冒烟命令（PowerShell）

```powershell
$base = "http://127.0.0.1:8123/api"
Invoke-RestMethod "$base/health"
Invoke-RestMethod "$base/focusbuddy/me"
Invoke-RestMethod -Method Post "$base/focusbuddy/tasks" -ContentType 'application/json' `
  -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() } `
  -Body '{"title":"准备组会","category":"study","steps":["列出要点","写第一张幻灯片"]}'
```

上面的写操作示例用于隔离开发身份。账户模式需要携带有效会话和 CSRF 令牌。

## 10. 每日日程

- `GET /api/focusbuddy/schedule/{YYYY-MM-DD}?zone=Asia/Shanghai` 读取当前账号的日程。首次保存后，日期沿用存档的 IANA 时区。返回可用时段 `windows`、任务与微步骤选项 `tasks`、已确认安排 `confirmed`、受保护时间块 `locked`、其他日期相交安排 `carryovers`，以及可空的 `draft` 和 `update`。未安排原因见 `unplanned`，已有安排的冲突见 `conflicts`。
- `POST /api/focusbuddy/schedule/{YYYY-MM-DD}` 发送读到的 `version`、`basis`、`zone` 和 `action`。动作包括 `WINDOWS`（附 `windows`）、`GENERATE`（可附 `ai: true`）、`EDIT` 或 `CONFIRM`（附完整 `blocks`）、`DISCARD`、`REJECT_UPDATE`。过期版本或排程依据返回 409。只有 `CONFIRM` 会改变已确认时间轴。
- 用户主动补排时，`GENERATE` 可附本账号的未启动反馈 `feedbackEventId`（正整数）。成功时 `draft.feedback` 保存原始事件来源，`draft.feedbackTarget` 标识实际新增的任务或微步骤。再次主动补排会替换上一次待确认的新增块。反馈不可用返回 404；没有合规空档返回 400 并保留原草稿。补排草稿只能在合规空档内移动新增块，保留原时长及其他时间块。`EDIT` 和 `CONFIRM` 会复验依据、已确认安排和排序；依据失效或草稿缺少补排目标时返回 409，可放弃草稿或使用普通生成重新开始。补排草稿的 `REJECT_UPDATE` 会清除该草稿，保留正式日程和提醒。
- 时段由 ISO 8601 `startsAt` 和 `endsAt` 表示，按开始包含、结束排除比较。时间块另含 `ref: {taskId, stepId}` 及 `manual`。整项任务的 `stepId` 为 null，休息的 `ref` 为 null。可用时段从本日开始，最长 24 小时并可跨午夜。未开始的安排须位于可用时段内，步骤须同时满足自身和任务 DDL。
- `PUT /api/focusbuddy/schedule/{YYYY-MM-DD}/estimate?zone=Asia/Shanghai` 发送 `ref`、`minutes`、`previousMinutes`。预计时长支持 1–720 分钟，清空时传 null。未设置时整项任务为 25 分钟，微步骤为 10 分钟。设置了任务估时后，未单独估时的待执行步骤分配该任务剩余时长，每步至少 1 分钟。
- 普通自动草稿在日程读取时按当前顺序和约束更新。已确认安排和普通手动草稿保留原样，重排差异通过 `update` 提供。已开始、已完成及与进行中的专注会话关联的时间块在确认时仍受保护。模型只生成草稿，校验失败时返回规则结果。任务与专注状态保持各自的业务入口。

## 11. 日程站内提醒

- `GET /api/focusbuddy/schedule/reminders` 返回 `leadMinutes`、ISO 8601 `serverNow`、可空的 `due` 和 `snoozeOptions`。每次返回当前最早待处理提醒。提醒包含 `id`、`version`、`taskId`、可空 `stepId`、名称、计划 `startsAt`、实际 `dueAt` 和日程时区。检查请求只读。
- `PUT /api/focusbuddy/schedule/reminders/lead` 发送 `{"minutes": 5}`，可选 0、5、10、15，作用于当前账号。已延后的提醒继续使用已保存的延后时间。
- `POST /api/focusbuddy/schedule/reminders/{id}` 发送 `version` 和 `action`。动作包括 `OPEN`、`SKIP`、`DISMISS` 和附带 `minutes`（5、10、15）的 `SNOOZE`。操作后返回新快照。提醒已变更、过期或失效时返回 409。 `OPEN` 记录从提醒进入专注页，正式计时由已有确认入口处理。
- 只在已确认执行块上创建提醒。删除、改开始时间或换执行对象会失效旧记录，仅改结束时间保留处理状态。完成或取消的对象从待提醒查询排除。未处理提醒截至计划开始后 30 分钟。
