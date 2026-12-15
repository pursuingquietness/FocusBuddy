# 本地开发

需要 JDK 21、Node.js 22.12 或兼容当前 Vite 的更新版本、npm 与 PostgreSQL 16。数据库可通过 Docker Engine + Compose v2 启动。后端附带 Maven 3.9.9 Wrapper，无须另外安装 Maven：在 `server/` 内，Windows 使用 `mvnw.cmd`，Linux 使用 `bash ./mvnw`。首次运行 Wrapper 或安装依赖需要访问相应依赖仓库。Windows 验证脚本需要 PowerShell 7。

## 数据库和配置

首次运行按[README](../../README.md#本地运行)复制 `.env.example`、设置数据库密码，再从根目录执行 `docker compose up -d db`。宿主机使用 `jdbc:postgresql://127.0.0.1:15432/sharkat`，容器中的 backend 使用 `db:5432`；应用本机默认 URL 的端口是 15432。`.env` 仅供 Compose 变量替换，宿主机 Maven 进程须另行设置环境变量或外置配置。首次空卷执行 V001–V008 和 V018；已有卷不会重新初始化。不要对已有业务数据卷执行 `down -v`。


若使用自己安装的 PostgreSQL，则创建单独的空开发库和开发账号，按编号执行 [V001–V008 和 V018](../../server/src/main/resources/db/focusbuddy) SQL，每个文件使用 `psql -X -v ON_ERROR_STOP=1 -f <文件>`。已有库先核对版本及备份。应用启动不自动执行这些迁移，不要再向已由 Compose 初始化的库重复执行。

反馈请求号依赖 [V018](../../server/src/main/resources/db/focusbuddy/V018__feedback_request_id.sql)，可直接应用于已完成 V008 的库，不要求启用 AI 作业。已有库先确认目标、备份和授权，再单独执行未应用的 V018。先迁移，再更新所有后端实例，最后启用新版页面。混用新旧后端可能使旧实例忽略请求号。回退页面时保留反馈事件和请求号。

从 [本地配置模板](../../server/config/application-local.yml.example) 复制为 `server/config/application-local.yml`，按本机开发环境填写，或设置 `PGVECTOR_URL`、`PGVECTOR_USERNAME`、`PGVECTOR_PASSWORD`。真实 Qwen 使用后端环境变量 `DASHSCOPE_API_KEY`。本机配置和实际密钥应留在 Git 之外。

## 启动

推荐的开发启动命令见 README。也可以从仓库根目录打包并启动 JAR（PowerShell）：

```powershell
$env:PGVECTOR_URL = 'jdbc:postgresql://127.0.0.1:15432/sharkat'
$env:PGVECTOR_USERNAME = 'sharkat' # 与 .env 中保持一致
$env:PGVECTOR_PASSWORD = Read-Host '输入 .env 中设置的 PGVECTOR_PASSWORD'
cd server
.\mvnw.cmd -B -DskipTests clean package
java ../scripts/CheckReleaseJar.java target/sharkat-ai-agent-0.5.0.jar
java -jar target/sharkat-ai-agent-0.5.0.jar --spring.profiles.active=local --server.address=127.0.0.1
```

在另一个终端启动前端。

```powershell
$env:VITE_FOCUSBUDDY_WECHAT_ENABLED = 'false'
cd client
npm ci --no-audit --no-fund
npm run dev
```

打开 `http://127.0.0.1:3000/focusbuddy/login`。开发代理转发 `/api` 到后端 8123 端口。用 `http://127.0.0.1:8123/api/health` 检查进程是否可达。

`local` 使用用户名密码会话。本机专用固定身份需要显式使用 `local,focusbuddy-dev`，设置从隔离开发库取得的 `FOCUSBUDDY_DEV_USER_ID`，并保持回环绑定及禁用转发头。正式 HTTPS 使用 `prod`，入口及 Cookie 要求见 [展示版部署](../../deploy/showcase/README.md)。

### 可选 Redis

默认关闭。启用时在受控的 `.env` 中设置 `FOCUSBUDDY_REDIS_ENABLED=true`，并给 `FOCUSBUDDY_REDIS_PASSWORD` 设置独立生成的随机密码，长度为 64 个十六进制字符。运行 `docker compose --profile redis up -d --build`。Compose 后端访问 `redis:6379`。宿主 Java 使用外置配置模板或设置 `FOCUSBUDDY_REDIS_HOST=127.0.0.1` 和 `FOCUSBUDDY_REDIS_PORT=16379`，并向 Java 进程单独注入启用开关和密码。展示版 Redis 只使用内部网络。

默认镜像为 `redis:7.4.12-bookworm`。镜像源无法解析该标签时，可以把 `FOCUSBUDDY_REDIS_IMAGE` 设为 `redis:7.4-bookworm`，记录实际 Redis 版本和镜像摘要。Redis 使用 64 MiB 内存上限和 `noeviction`，重启从空数据开始。连接和命令超时默认分别为 `500ms`、`1s`，可通过 `FOCUSBUDDY_REDIS_CONNECT_TIMEOUT` 和 `FOCUSBUDDY_REDIS_COMMAND_TIMEOUT` 调整。

`docker compose --profile redis ps` 显示容器的认证探针状态。应用日志用 `redis_status` 报告实际连接状态变化，`paid_ai_upgrade_ready=false` 表示升级链路尚未开放。遇到持续的 Redis 非可用状态，检查密码、网络和内存；接入现有日志告警时以探针的 WARN 状态和 Compose 的 unhealthy 状态为信号。应用启动及手工任务可继续使用 PostgreSQL，登录会话显式使用 Spring Session JDBC。回退时将启用开关设为 false，重建后端容器，再用 `docker compose --profile redis stop redis` 停止 Redis。

## 测试

`backend` 使用明确的离线白名单，不访问真实模型。`LocalCorsTest` 和 `LocalIdentitySecurityTest` 是 [ReleaseSecurityTest.java](../../server/src/test/java/com/sharkat/aiagent/focusbuddy/auth/ReleaseSecurityTest.java) 中的顶层测试类，同文件并不表示测试不存在；验证脚本逐类检查本轮报告。


在根目录使用 PowerShell 7。`frontend` 包含[跨层契约检查](../../client/test/contracts.test.js)，安装前端依赖后可单跑 `node --test client/test/contracts.test.js`。它将客户端模拟请求与 Spring 源码映射比对，并检查部分导入、请求字段、HTML 绑定、配色和迁移约束。需要完整源码树，无需启动后端。静态检查无法验证运行时鉴权、事务和实际数据库结构。

```powershell
./scripts/verify.ps1 backend
./scripts/verify.ps1 frontend
```

前端也可在 `client/` 内运行 `node --test` 和 `npm run build`。离线 Java 验证使用固定输入或模型替身。已有 Maven 缓存可用 `-Offline -MavenRepository <缓存目录>` 指定。

数据库测试只能在专用测试实例运行。`postgres` 模式仍只接受脚本固定的本机 URL：显式设置 `FOCUSBUDDY_PG_TEST=true`、`FOCUSBUDDY_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:5432/sharkat` 及测试用户名和密码，再执行 `./scripts/verify.ps1 postgres`。这与 README 的 15432 开发库不是同一连接入口，不能直接照搬。认证专项使用可销毁的本机 `fb_auth_test` 数据库和同名测试角色，并设置 `FOCUSBUDDY_AUTH_IT_URL`，在 `server/` 内执行 `.\mvnw.cmd -B -Dtest=AuthenticationPostgresTest test`。专项要求的无密码连接仅限隔离测试实例。使用测试库前先核对连接归属。

Redis 基础设施专项需要可访问的本机 Linux Docker Engine，从 `server/` 运行。此入口为每次测试创建动态回环端口的 PostgreSQL 16、Redis 和 Toxiproxy，使用仓库 DDL 初始化测试库，并在结束时清理自建容器和网络。首次运行需要取得 Maven 测试依赖和容器镜像。Docker Engine 29 可按下例为 Testcontainers 1.20.6 指定 Docker API 版本。

```powershell
# Windows Docker Desktop 使用本机 Linux 上下文时，将同一命名管道交给 Testcontainers。
$env:DOCKER_HOST = docker context inspect desktop-linux --format '{{.Endpoints.docker.Host}}'
.\mvnw.cmd -B -Pfocusbuddy-redis-it "-Dapi.version=1.44" "-Dtest=RedisInfrastructureIT" "-Dsurefire.failIfNoSpecifiedTests=true" test
```

验收检查本轮 Surefire XML 的实际用例数、失败和跳过数。专项验证 Redis 认证和 TTL、连接握手与命令超时、断线恢复，以及 Redis 不可达时的真实登录、JDBC 会话落库和手工任务读写。

### 隔离微任务生成作业

作业专项在独立 PostgreSQL 16 上应用 V001–V015，本地 Compose 另含 V018，不含 V009–V017。应用启动不执行迁移。手动验证时仅在确认归属的隔离测试库用 `psql -X -v ON_ERROR_STOP=1 -f` 按顺序执行 SQL。

后端开关 `focusbuddy.ai.task-suggestion-jobs.enabled` 默认关闭。隔离启动使用 `local`、`server.address=127.0.0.1`、`server.forward-headers-strategy=none`。设置 `spring.ai.dashscope.chat.base-url=http://127.0.0.1:<port>` 指向本地 HTTP 替身，并将 `spring.ai.dashscope.chat.api-key` 和 `spring.ai.dashscope.api-key` 均设为测试占位符 `focusbuddy-r2a-local-fixture`。HTTP 接口使用正常登录和 CSRF。Vite dev 通过原有 `/api` 代理访问，在启用后端后设置 `VITE_FOCUSBUDDY_TASK_SUGGESTION_JOBS_ENABLED=true`。使用正式环境和固定开发身份时均不注册新路由。

作业的候选结果可以重放 7 天。同键重试保留原作业，主动重新生成另用新键。到期只清除候选 JSONB，映射和作业终态继续保存。隔离阶段没有自动清理任务。确需清除隔离库中过期结果时，可在核对库名和客户端连接后运行以下限量批次。未满 7 天的结果不在清理范围内。

```sql
WITH expired AS (
    SELECT id FROM focusbuddy.ai_job
    WHERE status = 'SUCCEEDED' AND result_purged_at IS NULL
        AND result_expires_at <= statement_timestamp()
    ORDER BY result_expires_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
)
UPDATE focusbuddy.ai_job j
SET result = NULL, result_purged_at = clock_timestamp(), updated_at = clock_timestamp()
FROM expired WHERE j.id = expired.id;
```

R2-B 在隔离入口接收可选的 JSON 布尔值 `forceNew`。同用户的普通请求仅在规范化输入和实际模型配置相同且作业仍在进行时合并。主动重生成使用 `forceNew=true` 和新 UUID。结果未确认时沿用原请求快照和 UUID，终态失败或结果已清理后另起请求。

启用 Redis 时，`focusbuddy.ai.task-suggestion-jobs.redis-scope` 指定标记的部署范围，默认 `local`。`focusbuddy.ai.task-suggestion-jobs.redis-marker-ttl` 默认为 `45s`。标记缺失或命令失败时继续由 PostgreSQL 判定。数据库在同一条件更新内记录发送意图并续租 60 秒，执行线程使用剩余租期换算发送截止时间。过期作业只在有匹配输入、已有 V010 跟踪且没有发送意图时允许通过 POST 接管。已经有发送意图且结果无法确认的作业保留 `PROVIDER_OUTCOME_UNKNOWN`。V010 和 Redis 标记仅用于隔离阶段，关闭隔离作业开关即可停止使用这条链路，保留请求映射及终态供后续核对。

### 隔离日程生成作业

`focusbuddy.ai.schedule-jobs.enabled` 默认关闭。沿用上述本机登录、回环绑定和测试模型凭据，开启 `focusbuddy.schedule.qwen-enabled` 后才可提交新 AI 日程作业。模型关闭后仍可查询和重放已有作业。前端在 Vite dev 下可显式设置 `VITE_FOCUSBUDDY_SCHEDULE_JOBS_ENABLED=true`。页面原有反馈补排按钮继续走规则，隔离验收可在 `POST /api/focusbuddy/schedule/{date}` 显式传 `ai:true`、单值 UUID 格式的 `Idempotency-Key` 和反馈 ID。

`GET /api/focusbuddy/schedule/jobs/{requestId}` 查询原作业，原日程 GET 继续返回当前视图。历史草稿所引用的任务、步骤或反馈删除后，查询和同键重放返回 `410 RESULT_UNAVAILABLE`。刷新当前日程仍返回 `200`，当前版本若仍是该失效作业的草稿，则响应省略草稿内容并保留日程版本、已确认安排和可用时段。超过结果保留期则返回 `410 RESULT_EXPIRED`，对应的请求键继续防重。

### 隔离单用户新作业限流与 Token 观测（R3-A1 / R3-A2）

启用微任务拆分或日程 AI 作业后，默认由 `RedisUserJobRateLimiter` 按可信用户执行单用户限流（默认每 `60s` 滑动窗口最多受理 `5` 个新 AI 作业），并在 PostgreSQL `ai_job_user_admission` 表记录绑定 `jobId` 的一次性声明、持有者与有效期。`focusbuddy.ai.user-rate-limit.limit`（默认 `5`）、`focusbuddy.ai.user-rate-limit.window`（默认 `60s`）、`focusbuddy.ai.user-rate-limit.claim-ttl`（默认 `15s`）、`focusbuddy.ai.user-rate-limit.max-clock-skew`（默认 `5s`）和 `focusbuddy.ai.user-rate-limit.redis-scope`（默认沿用 `focusbuddy.ai.task-suggestion-jobs.redis-scope`）均提供保守默认值。Redis 关闭、断连、超时或主节点/时钟样本异常时默认 fail-closed 拒绝新付费作业（`503 ADMISSION_UNAVAILABLE`），不触发日程规则降级；超限时返回 `429 USER_RATE_LIMITED`；同键重放、进行中别名合并、查询、手工任务、专注计时与规则排程不受限。

Token 统计与断网估算（V013：`ai_job_usage_round` 与 `ai_job_usage_summary`）仅用于观测，不影响请求放行或业务事务提交。默认按该用户同操作最近 `30` 天（`focusbuddy.ai.usage.sample-window-days`）内最多 `20` 条（`focusbuddy.ai.usage.sample-limit`）完整实际用量作业计算均值；仅在已发送或结果未知且因断网/超时缺用量时对单作业估算一次（`max(0, 历史均值 - 本作业已知总量)`），无真实历史则保留 `UNKNOWN`，确认未发送记 `NOT_SENT`，估算值与残缺中断作业不参与后续均值，迟到真实用量可按作业幂等替换对应估算。

### 全局 Qwen 发送限流（R3-B1）

Agent 同步与流式、微任务拆分、普通日程和 AI 反馈补排的每次 Qwen HTTP 尝试在发送前申请全局额度。默认每 `60s` 最多 `30` 次，批准后必须在 `2s` 内开始发送。各实例须使用同一 Redis 和 `focusbuddy.ai.global-rate-limit.redis-scope`（默认沿用单用户限流范围）。窗口与上限通过同前缀下的 `window`、`send-window`、`limit` 配置。Redis 关闭或不可用时拒发。Redis 重启会开启新的限流窗口。

Agent 和微任务拆分的超限返回 `429 GLOBAL_RATE_LIMITED`，限流器不可用或发送许可过期返回 `503 GLOBAL_LIMITER_UNAVAILABLE` 或 `503 GLOBAL_PERMIT_EXPIRED`。流式 Agent 在 `app_error` 中返回错误码。微任务作业记录 `FAILED` 与未发送观测。日程作业经业务复验后可保存 `RULES` 草稿，并记录 `fallbackReason` 和 `NOT_SENT`。全局拒发保留已受理作业占用的用户层额度。公网付费升级仍处于关闭状态。

真实 PostgreSQL、Redis 和 Toxiproxy 专项复用上面的 Docker 上下文与 Maven profile。在 `server/` 使用 `.\mvnw.cmd -B -s .mvn/settings.xml` 和 `-Pfocusbuddy-redis-it`，完整白名单为 `"-Dtest=AgentTaskConfirmationIT,FocusBuddyChatCandidateIT,FocusBuddyChatJobIT,GlobalModelRateLimitIT,TokenUsagePostgresIT,UserJobRateLimitIT,ScheduleGenerationJobIT,TaskSuggestionJobCoordinationIT,TaskSuggestionJobPostgresIT,RedisInfrastructureIT"`。Windows 保留 `"-Dapi.version=1.44"`。使用回环 HTTP 模型替身和唯一 Surefire 报告后缀，逐类确认本轮用例数大于零且失败、错误、跳过均为零。

### Agent 候选持久身份（R4-A）

V016 将候选槽与作业成功结果同事务提交，且按现有 `PendingAction.requestId` 返回候选 UUID。V016 之前带临时候选 UUID 的作业保留历史记录，重放时返回 `CHAT_RESULT_UNAVAILABLE`。已过期作业的 POST 重放返回 `410 CHAT_RESULT_EXPIRED`，GET 查询返回 `resultAvailability=EXPIRED`。清理作业结果时同步清除候选快照，保留槽位和调用映射。

### Agent 候选确认和结果恢复（R4-B）

本机隔离 Agent 作业验证先按顺序应用 V001–V017。确认候选时调用 `POST /api/focusbuddy/tasks`，使用 `FocusBuddy-Task-Confirmation: CREATE_MICRO_TASK` 和槽位 UUID 作为 `Idempotency-Key`，请求体是用户编辑后的最终任务。成功返回 `operationId` 和持久化的 `toolResult`。断线后重发相同请求。摘要冲突返回 `409 CONFIRMATION_CONFLICT`，候选过期或原任务删除返回 `410 CONFIRMATION_INVALIDATED`，未找到自己可确认的槽返回 `404 CONFIRMATION_NOT_FOUND`。普通手工保存继续用原请求键规则和任务响应。

验收使用 `AgentTaskConfirmationIT`，覆盖真实任务写入、删除后结果失效、HTTP 响应丢失和聊天部分成功恢复。确认事务只使用 PostgreSQL。部署初始化范围、默认关闭的 Agent 作业开关与 PostgreSQL 登录会话保持现状。

在根目录运行 [JAR 私密资源检查](../../scripts/CheckReleaseJar.java) 时，传入 server/target/ 下的 JAR 路径。后端镜像从仓库根目录构建，以便包含项目级 JAR 检查脚本。

验证入口自身可用 `./scripts/test-verify.ps1` 检查，使用假工具验证失败、跳过及缺少报告时不会误报通过。普通下载 ZIP 可以构建和本机运行；展示版快照导出和带源码版本信息的评测需要 Git 工作树。


### 隔离 Agent 聊天作业

默认关闭 `focusbuddy.ai.agent-jobs.enabled` 和 `VITE_FOCUSBUDDY_AGENT_JOBS_ENABLED`。隔离验证沿用上面的 `local` 配置、回环假 Qwen、JDBC 会话和 CSRF，先为隔离库应用 V001–V017，再分别启用两个开关。测试套件使用动态端口的专用数据库和 Redis。本地 Compose 初始化 V001–V008 和 V018，`paid_ai_upgrade_ready=false`。

启用后，同步与 SSE 的 POST 共用 `Idempotency-Key` UUID。连接中断后可通过 `GET /api/focusbuddy/chat/jobs/{requestId}` 查询。相同请求键的跨通道复用沿用已保存结果，同键改参数返回 409。一个成功受理的作业占一次用户额度，每次模型发送分别占一次全局额度。

部分成功将已提交的可信工具结果与 `summaryFailure` 一起返回。普通对话仍只产生候选。完整和部分结果均保存 7 天，过期及引用失效的重放返回 JSON 410。Redis 暂时不可用时，手工任务、专注计时、规则排程及已持久作业查询仍走 PostgreSQL。

### Redis 联合验收与恢复

1. 从待验收提交创建独立干净检出。前端使用 `npm ci --prefer-offline --no-audit --no-fund`。给 Maven 指定独立可写缓存的绝对路径，依次运行前端、离线后端、旧 PostgreSQL 与认证日程、上文 10 类真实中间件白名单。旧 PostgreSQL 测试可在无宿主端口的容器中运行，让 Maven 容器共享其网络命名空间，沿用旧测试的回环连接。每类用例数须大于零，失败、错误和跳过均须为零。
2. 本地 Compose 的空卷初始化 V001–V008 和 V018。展示版新数据卷首次初始化时也会依次应用 V001–V008 和 V018，已有展示版数据卷仍需手动核对 V018 是否已应用。隔离验收分别对空库顺序执行 V001–V017，对 V008 测试库备份后只追加 V009–V017，逐文件检查 `psql -X -v ON_ERROR_STOP=1 -f` 的退出码。升级后核对旧记录、约束、索引及应用角色访问权。展示版的初始化授权仅覆盖当时已有对象，手工迁移后需核对新增表和序列的授权。应用启动时无需重复应用迁移。
3. 归档本轮 Surefire XML 后再用 Wrapper 执行 `-DskipTests clean package`。动态定位可执行 JAR，运行 `java scripts/CheckReleaseJar.java <JAR>`，记录它与 `client/dist` 的 SHA-256 摘要。用独立回环端口启动 JAR 和静态产物，同源代理 `/api` 并关闭 SSE 缓冲。核对 `/api/health`、Redis 探针和 PostgreSQL Session。隔离作业仅使用回环假 Qwen，默认与生产配置的升级链路保持关闭。
4. Redis 故障时查看 Compose 健康和应用 `redis_status`，核对密码、网络及命令超时。系统拒绝新付费作业和模型发送，手工路径和已持久作业查询可继续。动态发布的宿主端口在容器重新启动后可能改变，复测前用 `docker compose port redis 6379` 核对实际映射。恢复后用原键核对 PostgreSQL 状态与工具结果。Redis 重启会重置限流窗口，供应商结果未知的作业保留原记录。日志只留状态、计数和耗时。必要时关闭隔离作业开关并重启对应实例，保留数据库记录，按已验证备份处理数据库回退。验收结束只按归属清理本轮资源。

## 固定评测

先安装前端依赖（`client/` 内 `npm ci`）并完成后端构建，让固定评测所需依赖进入 Maven 缓存；评测的 Java 阶段使用离线模式。然后在 Git 克隆目录内运行 `./scripts/verify.ps1 eval`，或加 `-EvalSuite schedule` 选择日程用例。默认使用固定输入和模型替身，结果写入被忽略的 `tmp/run/verify/`。用例来源是 [Agent 数据集](../../server/src/test/resources/focusbuddy/eval/agent-baseline.json)和[日程数据集](../../server/src/test/resources/focusbuddy/eval/schedule-specialty.json)。断言通过包含预期的安全拒绝，不等于真实模型语义质量通过。不要为普通本地检查设置正式基线或数据库开关。

## 发布前检查

核对源提交、工作树、构建输入和目标，检查数据库备份及恢复；发布与推送须分别获得授权。必要构建、展示部署、验证脚本及 Maven Wrapper 许可材料随仓库提供，其余私人资料仍被忽略。交付检查使用不含私人配置、旧构建产物和依赖目录的干净副本，确认安装依赖、构建、空库初始化和核心用户路径。历史本机容器通过不等于当前版本或云端通过。微信云托管尚无本仓库可验证的部署配置和验收回执。SSE 代理应关闭缓冲并验证逐段转发，部署及真实 Qwen 调用须分别授权。

## 最近本地复现检查

2026-11-19 使用 Git 暂存清单导出的干净副本，未带入私人配置、旧 JAR、dist 或 node_modules。依赖缓存可复用，数据库使用独立 Compose 项目和新数据卷。

| 范围 | 实际结果 |
|---|---|
| 后端 | Wrapper `-DskipTests clean package` 成功；`verify.ps1 backend` 488 项通过，零失败、错误或跳过；JAR 私密资源扫描通过。 |
| 前端 | `npm ci --no-audit --no-fund` 成功；`verify.ps1 frontend` 130 项通过，零失败、错误或跳过；Vite 构建成功。 |
| 验证入口 | `test-verify.ps1` 12 项自测通过。 |
| 容器与初始化 | 后端和前端 Linux 镜像构建成功；空卷执行 V001–V008，生成 16 张业务及认证表；后端 `prod` 容器启动成功。 |
| 浏览器 | JAR + Vite + 真实 PostgreSQL：注册、手动保存任务、专注开始/暂停/恢复/主动结束、暂停与运行状态刷新恢复通过；专注结束后任务仍为 TODO。 |
| 假模型 | 候选生成和 SSE 工具回复通过最终提交；未确认候选没有入库；3 次本机假模型 HTTP 请求，真实 Qwen 0 次。 |
| 无模型容器 | 未配置真实模型的 `prod` 容器通过 HTTP 注册、会话 Cookie 属性、任务幂等重放与异参冲突、专注生命周期检查。HTTP 客户端检查 Cookie 属性不代表 HTTPS 浏览器验收。 |
| 展示部署输入 | Compose 配置解析、初始化 shell 语法、快照 ZIP 导出通过；未启动展示版 HTTPS 编排。 |
| 提交克隆 | 从 `8f30890` 本地克隆的副本核对 294 个受测交付文件（归一化文本换行）一致，公开文档链接有效，无私人应用配置，shell 保持 LF；固定 Agent 评测 24 PASS、0 FAIL/ERROR，6 个数据库用例因未选择而 SKIPPED。 |

范围限制：本轮没有执行完整 PostgreSQL 测试白名单、真实 Qwen、真实微信、公网 HTTPS、云平台部署或备份恢复验收。上述结果只证明所列本地路径，不是正式发布或对所有环境的保证。
