<div align="center">

  <h2>FocusBuddy</h2>

  <p>
    <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
    <img src="https://img.shields.io/badge/Spring%20Boot-3.4.4-6DB33F?style=flat-square" alt="Spring Boot 3.4.4">
    <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
    <img src="https://img.shields.io/badge/PostgreSQL-16-4169E1?style=flat-square" alt="PostgreSQL 16">
    <img src="https://img.shields.io/badge/Qwen-AI%20Agent-6D4AFF?style=flat-square" alt="Qwen AI Agent">
    <img src="https://img.shields.io/badge/Docker-Compose-2496ED?style=flat-square" alt="Docker Compose">
  </p>

</div>

<div align="center">

面向任务启动与专注执行的 **AI Agent**。

将「不知道从哪里开始」变成可确认的小步骤，并把任务、专注、日程与反馈连接成连续的行动过程。

<!-- 仓库公开且地址确定后，可在这里增加 GitHub Stars 徽章与 Star History 图。 -->

</div>

## 项目预览

用户登录后，可以在工作台描述一项尚未开始的任务，由 AI 提出可执行的步骤和建议时长；检查、调整并确认后，任务才会真正保存。随后可以针对任务或某个步骤开始短时间专注，查看完成记录，结合个人偏好和历史反馈获取下一步建议，并生成每天的计划。AI 负责提供候选与建议，任务状态与数据写入由后端业务规则控制。

## 核心功能

对很多人来说，完成任务最困难的时刻不是执行中，而是**开始之前：目标模糊、下一步不清楚、执行过程容易中断**。FocusBuddy 围绕「任务启动 → 短时专注 → 日程安排 → 反馈调整」设计了四组能力。

### 🧩 从模糊目标到可靠任务

> AI 先提出可编辑的行动方案，用户确认后才写入任务；建议与正式业务操作有清晰边界。

- **AI 拆解与人工确认** — 将自然语言目标转成候选任务与微步骤，校验结构和时长；用户可以调整内容，再决定是否保存。
- **幂等创建与事务写入** — 重试同一保存请求不会重复创建任务；任务、步骤和创建事件由后端事务保持一致。
- **完整任务管理** — 支持任务与步骤分别完成、截止时间和顺序调整，避免把「专注结束」误认为「任务已完成」。

### ⏱️ 服务端驱动的专注执行

> 把一次专注当作可恢复的业务会话，而不是只在浏览器里运行的倒计时。

- **短时间盒** — 可以从任务或具体微步骤发起专注，支持开始、暂停、恢复、结束和取消。
- **明确的状态转换** — 由服务端记录会话状态、开始和截止时间；刷新页面后重新读取真实状态，自然到期与主动取消分别处理。
- **执行反馈沉淀** — 将专注结果与任务事件关联，为后续历史回顾、提醒和日程调整提供真实依据。

```text
目标：完成论文初稿
├── 明确论文结构          15 分钟
├── 整理相关文献          20 分钟
├── 写出方法部分提纲      15 分钟
└── 开始第一个专注时间盒  → 记录过程与反馈
```

*以上为使用场景示例，非固定的模型输出模板。*

### 🤖 有业务边界的 AI Agent

> 模型可以理解用户目标并调用受限工具，但不能把未经校验的模型描述直接当作数据库事实。

- **工具调用** — 通过 `get_task_status`、`get_user_preferences`、`get_recent_task_records` 和 `create_micro_task` 访问明确授权的业务能力。
- **可信数据边界** — 工具调用按当前登录用户读取数据；任务候选不会因为模型发出指令就直接写入正式任务。
- **历史依据校验** — 对带有结构化历史引用的结果检查证据是否存在、是否属于当前用户，避免把无法核验的引用标为已验证。
- **流式交互** — 通过 SSE 展示逐步生成的回答，支持用户主动取消；最终事实与预览输出按不同规则处理。
- **执行预算** — 限制模型轮次、工具次数及调用时间，遇到异常时返回受控错误，不让 Agent 无限执行。

### 📅 日程规划与反馈闭环

> 计划不是一次性的静态清单，新的任务状态与执行反馈都可能改变当天的安排。

- **每日计划草稿** — 基于现有任务和可用时段生成日程建议；AI 日程可按配置启用，未启用或模型失败时保留规则路径。
- **确认前校验** — 在保存正式计划前复核版本、可用时间与冲突；模型推理放在数据库事务之外，避免长时间占用事务资源。
- **反馈驱动补排** — 可根据用户对未开始任务的反馈生成调整建议，再由用户决定是否确认。
- **提醒与可恢复状态** — 在网页打开时提供站内提醒，支持查看、处理和延后；任务、日程和提醒数据持久化到 PostgreSQL。

## 系统流程

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant Web as Vue 工作台
    participant API as Spring Boot API
    participant Model as Qwen
    participant Agent as FocusBuddy Agent / Tools
    participant DB as PostgreSQL

    User->>Web: 描述需要开始的任务
    Web->>API: 请求任务拆解建议
    API->>Model: 生成结构化候选
    Model-->>API: 返回建议步骤与时长
    API-->>Web: 校验后展示可编辑草稿
    User->>Web: 修改并确认保存
    Web->>API: 创建任务（幂等请求键）
    API->>DB: 事务写入任务、步骤和事件
    DB-->>API: 返回已保存的任务
    API-->>Web: 返回任务详情

    User->>Web: 启动专注、记录执行反馈
    Web->>API: 操作专注会话
    API->>DB: 更新会话与事件状态
    API-->>Web: 返回实际状态和剩余时间

    User->>Web: 询问下一步或请求日程
    Web->>API: 发起 Agent / 日程请求
    alt Agent 对话
        API->>Model: 发送上下文与可用工具
        Model->>Agent: 选择业务工具（如有）
        Agent->>DB: 按登录用户读取任务与历史
        DB-->>Agent: 返回可信业务数据
        Agent-->>Model: 返回工具结果
        Model-->>API: 生成回答
        API-->>Web: SSE 预览与最终消息
    else 日程规划
        API->>Model: 生成日程候选（启用时）
        Model-->>API: 返回候选时间块
        API-->>Web: 校验后返回日程草稿
        User->>Web: 确认日程
        Web->>API: 提交版本与确认请求
        API->>DB: 检查冲突并保存正式日程
    end
    Web-->>User: 展示下一步行动与计划
```

## 技术栈

| 层次 | 技术 | 用途 |
| :--- | :--- | :--- |
| Web | Vue 3、Vue Router、Vite、Axios、SSE | 工作台、任务交互、日程展示与流式助手 |
| API 与安全 | Java 21、Spring Boot 3.4.4、Spring Security、Spring Session | REST API、登录会话、Cookie 与 CSRF 防护 |
| 业务与可靠性 | Spring JDBC、事务、幂等键、状态机 | 任务保存、防重复写入、专注状态与日程版本校验 |
| 数据存储 | PostgreSQL 16 | 用户、任务、微步骤、会话、事件、日程与提醒 |
| AI Agent | Spring AI、Spring AI Alibaba、阿里云百炼 Qwen | 任务拆解、受控工具调用、历史依据与 AI 日程 |
| 测试与部署 | JUnit 5、Mockito、Node 测试、Docker Compose、Nginx | 自动化回归、容器运行、HTTPS 反向代理与 SSE 转发 |

## 本地运行

### 环境要求

| 组件 | 建议版本 / 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | Spring Boot 后端 |
| Node.js | 22.12 或兼容当前 Vite 的更新版本 | 前端依赖安装与开发服务器 |
| Docker | Docker Engine + Compose v2 | 推荐用来启动隔离的 PostgreSQL 和验证容器 |
| PostgreSQL | 16 | 可通过 Docker 启动，也可以使用独立测试实例 |
| Qwen API Key | 使用百炼合法配置的专用密钥 | 仅运行真实 AI 功能时需要；需核对模型和地域 |

检查本机环境：

```powershell
java -version
node --version
docker compose version
```

### 1. 准备配置

在项目根目录创建本地环境配置（PowerShell）：

```powershell
Copy-Item .env.example .env
```

根据 `.env.example` 填写数据库用户名与密码；如需使用真实 AI，再设置 `DASHSCOPE_API_KEY`。可选的 AI 日程功能通过 `FOCUSBUDDY_SCHEDULE_QWEN_ENABLED` 控制，微信扫码登录如未部署则保持关闭。

> `.env` 用于 Docker Compose 变量替换；若直接从终端运行 Maven，仍需使用操作系统环境变量或受保护的外置 Spring 配置提供数据库和模型凭据。密钥不得写入前端 `VITE_*` 变量、提交到 Git 或打入 JAR / 镜像。

### 2. 启动数据库

在项目根目录启动本地 PostgreSQL 服务：

```powershell
docker compose up -d db
docker compose ps
```

默认开发编排使用名为 `db` 的 PostgreSQL 服务，并将容器内 5432 映射到宿主机 `127.0.0.1:15432`。首次创建**空数据卷**时会按项目 SQL 初始化所需的业务结构；已有数据卷不会自动重新执行初始化脚本。不要把初始化 SQL 直接重复执行到已有业务数据库。

如果本机 15432 端口已经被其他进程使用，请先确认冲突来源，改用独立测试环境，不要停止或清理未知业务数据。

### 3. 启动后端

新开一个 PowerShell 终端：

```powershell
$env:PGVECTOR_URL = 'jdbc:postgresql://127.0.0.1:15432/sharkat'
$env:PGVECTOR_USERNAME = 'sharkat' # 如已修改 .env，请填写相同用户名
$env:PGVECTOR_PASSWORD = Read-Host '输入 .env 中设置的 PGVECTOR_PASSWORD'
# 如需真实 AI，在本终端另行设置 DASHSCOPE_API_KEY；留空不会提供真实 AI 回答。
cd server
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.arguments=--server.address=127.0.0.1'
```

直接从宿主机运行后端时，若使用上面的 Compose 数据库，须将 `PGVECTOR_URL` 设置为 `jdbc:postgresql://127.0.0.1:15432/sharkat`，并在该终端提供与 `.env` 一致的用户名和密码；应用默认的 5432 不指向该容器映射端口。后端需要能够读取步骤 1 中配置的数据库连接信息；在 Windows 上直接运行 Maven 时，请预先配置相应环境变量或外置 Spring 配置。默认 HTTP 服务端口为 **8123**，API 基础路径为 `/api`。

启动后检查：

```powershell
Invoke-WebRequest http://127.0.0.1:8123/api/health
```

正常响应为 HTTP `200`，响应正文为 `ok`。健康检查通过只代表服务可达，不代表 Qwen 和所有业务功能均已验收。

### 4. 启动前端

再打开一个 PowerShell 终端：

```powershell
$env:VITE_FOCUSBUDDY_WECHAT_ENABLED = 'false'
cd client
npm ci
npm run dev
```

浏览器访问 `http://127.0.0.1:3000/focusbuddy/login`，点击「注册新账户」创建自己的账户。开发环境通过 `/api` 代理到本机后端。未配置模型时，可手动创建任务并使用专注、历史及规则日程；AI 拆解和助手需要有效的百炼配置。上面的前端开关隐藏未配置的微信入口，与后端默认关闭微信保持一致。

### 常见问题

| 现象 | 排查方法 |
| :--- | :--- |
| 后端连接 PostgreSQL 失败 | 检查 `docker compose ps`、数据库地址、用户名和密码；宿主机连接用 15432，Compose 内部连接用 db:5432；Maven 不会自动加载根目录 .env |
| 前端能打开但 API 失败 | 先检查 `/api/health`，再核对 Vite 中的 `/api` 代理目标及后端实际端口 |
| 登录后提示 Cookie / CSRF 异常 | 检查当前 Profile、前端与 API 的 Origin、浏览器 Cookie，以及 HTTPS 反向代理的协议转发 |
| AI 返回模型不可用 | 检查后端的百炼密钥、模型 ID、地域与模型接口地址；不要将真实密钥写入日志 |
| Qwen 工具调用没有按提示触发 | 工具选择存在模型非确定性；应检查最终事实是否经过业务数据核验，而非只检查工具顺序 |
| AI 日程未调用模型 | 核对日程 AI 功能开关；关闭时可能返回规则生成的建议，而不是 Qwen 草稿 |
| SSE 一次性显示全部文本 | 检查 Nginx 代理缓冲配置、流式响应头及浏览器网络面板中的实际事件到达时序 |
| Docker 容器冷启动失败 | 检查 Compose 是否使用固定容器 IP、重复端口或共享网络；优先使用服务名通信 |

停止本地数据库：

```powershell
# 在项目根目录执行
docker compose stop db
```

该命令不会主动删除 PostgreSQL 数据卷。**不要对已有业务卷直接执行 `docker compose down -v`**；需要重置测试环境时，应先确认卷确实属于本次隔离测试。

> 演示版的前后端与数据库还支持 Docker Compose 组合部署。正式对外访问时需要额外配置 HTTPS、生产凭据、数据库备份和 Qwen 调用额度。本 README 主要介绍本地开发运行，不把本机通过的测试视为公网验收。

## 目录结构

```text
FocusBuddy/
├── client/               # Vue 3 前端应用
│   ├── src/              # 页面、组件、路由和 API 请求
│   ├── package.json
│   └── vite.config.js
├── server/               # Spring Boot 后端应用
│   ├── src/main/java/    # Controller、Service、Agent 与数据访问
│   ├── src/main/resources/ # 应用配置和数据库 SQL
│   ├── src/test/         # 后端测试
│   ├── pom.xml
│   └── mvnw.cmd
├── scripts/              # 工程验证与 JAR 检查脚本
├── docs/development/     # 本地开发与验证说明
├── deploy/showcase/      # Linux HTTPS 展示部署输入
├── licenses/             # Maven Wrapper 许可材料
├── docker-compose.yml    # 本地容器编排
├── .env.example          # 不含真实密钥的配置模板
└── README.md
```

更多启动方式和自动化验证见[本地开发](docs/development/LOCAL_DEVELOPMENT.md)，Linux HTTPS 配置见[展示部署](deploy/showcase/README.md)。仓库仅公开必要的构建、部署、验证文件及许可材料；私人配置、数据库和原始验收回执不随源码分发。公网、真实微信与真实模型质量须在对应环境单独验收。
