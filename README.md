<div align="center">

  <h2>FocusBuddy</h2>

  <p>
    <a href="https://github.com/pursuingquietness/FocusBuddy/stargazers"><img src="https://img.shields.io/github/stars/pursuingquietness/FocusBuddy?style=flat-square" alt="GitHub Stars"></a>
    <img src="https://img.shields.io/badge/Java-21-E76F00?style=flat-square" alt="Java 21">
    <img src="https://img.shields.io/badge/Spring%20Boot-3.4.4-6DB33F?style=flat-square" alt="Spring Boot 3.4.4">
    <img src="https://img.shields.io/badge/Vue-3-42B883?style=flat-square" alt="Vue 3">
    <img src="https://img.shields.io/badge/PostgreSQL-16-4169E1?style=flat-square" alt="PostgreSQL 16">
    <img src="https://img.shields.io/badge/Redis-7.4-DC382D?style=flat-square" alt="Redis 7.4">
    <img src="https://img.shields.io/badge/Spring%20AI-Alibaba-6D4AFF?style=flat-square" alt="Spring AI Alibaba">
  </p>

  <p><strong>基于 AI Agent 的个人任务规划与专注执行助手</strong></p>

</div>

面对复杂的大目标，人往往不知道从哪里下手，也很难把模糊的想法变成具体行动；即使列出了计划，也容易因为任务太重、缺少即时反馈而拖延，迟迟无法开始。

FocusBuddy 通过「智能拆解 → 日程规划 → 专注执行 → 反馈调整」四个环节，协助完成个人任务规划与专注执行，把模糊想法逐步落到具体行动上。

## 项目预览

FocusBuddy 会把不知从何开始的目标拆成可以马上动手的小步骤：先由 AI 在对话中生成多路径任务草稿，确认选择启动方式后，再围绕具体步骤展开沉浸专注、每日日程安排与行动回顾。

> 以下展示截图基于当前最新版本前端构建产物与本地隔离模拟演示数据截取（视口 `1440×900`），仅用于功能演示，不包含真实用户信息或真实大模型调用。

### 1. 对话首页与多路径拆解

在统一对话首页描述当前困扰（例如准备项目复盘与架构分享），AI 助手会给出温和回应并生成两条可选拆解路径；勾选路径后可在右侧聚焦编辑区微调步骤，并直接选择「保存并开始专注」「保存并直接做（不计时）」或「仅保存」。

![统一对话首页：自然对话、多路径拆解与右侧草稿三种启动方式](docs/images/preview-assistant.png)

### 2. 沉浸专注与动态伙伴

启动专注后自动进入低干扰沉浸模式，以闭眼专注态的动态呼吸光球、当前微步骤上下文与等宽倒计时呈现进度；支持暂停、结束本次专注及随时点击「我卡住了」携带当前步骤进入求助。

![沉浸专注模式：闭眼呼吸光球、当前步骤、等宽倒计时与控制区](docs/images/preview-focus.png)

### 3. 每日日程与双视图排程

在每日日程中通过分钟比例时间轴查看当日任务安排，红色标线标出当前时刻与绿色「进行中」任务块；右侧栏展示待安排任务与步骤，支持拖入/调整、AI 与规则草稿生成以及可用时段管理。

![每日日程页面：时间轴分布、当前进行中标线与右栏待安排任务及排程操作](docs/images/preview-schedule.png)

### 4. 历史统计与行动反馈详情

历史记录页分别统计任务完成、专注结束原因与用户自述启动次数（互不自动推导）；下方按任务查看行动反馈，右侧卡片展示已核验的记录类型、关联专注状态，并可直接发起重新尝试或根据未启动反馈局部补排。

![历史记录页面：三类独立统计概览、任务反馈列表与关联记录详情](docs/images/preview-history.png)

> AI 只提供建议与草稿，是否保存和执行由你决定；专注计时结束也不会自动代表任务已经完成。

## 为什么这样设计？

| 对比维度 | 传统番茄钟 / 待办工具 | 直接与通用大模型对话 | FocusBuddy |
| :--- | :--- | :--- | :--- |
| **任务启动** | 需自行拆分步骤与估算时长 | 输出大段文字建议，缺少结构化约束 | AI 生成 2～5 步**可编辑草稿**（复杂目标支持多条可选路径），确认后入库 |
| **计时与状态** | 专注计时与任务状态通常分开记录 | 无持久化任务库与服务端计时状态 | **后端维护番茄钟状态机**，刷新可恢复；计时结束不代表任务自动完成 |
| **动态调整** | 未完成任务需手动重新安排 | 多轮对话易偏离真实历史或产生幻觉 | 基于**真实的「未开始」反馈**生成局部补排草稿，保留需锁定的安排；引用历史须回查数据库 |

## 核心功能

按「智能拆解 → 日程规划 → 专注执行 → 反馈调整」的主线，下面前三节介绍产品功能，第四节说明工程边界与护栏：

### 🧩 AI 辅助任务拆解

> 将模糊目标拆成可编辑的小步骤，经用户确认后再保存。

- **统一对话首页、多路径拆解与重拆选择**：单次对话最多处理 4 个大目标，每个拆成 2～5 个具体微步骤（受模型输出与工具预算约束）；遇到抽象目标时，额外提供 1～3 条不同的完成路径供对比切换。追问或重拆后支持「替换原候选（保留旧稿编辑）/ 保留两版并存」，并提供时间限制的非阻断提示。
- **编辑、批量保存与三种启动路径**：生成结果先存入按用户隔离、持久化的待确认队列，刷新页面也不会丢失；单条候选支持「保存并开始专注」「保存并直接做（不计时）」「仅保存」，多选保留标题预览与批量仅保存，也可以跳过 AI 直接手动创建和整理任务。
- **幂等防重复保存与两阶段启动保护**：确认保存时由后端计算并校验请求内容指纹，并在单事务中原子落库；同键重试原样返回结果，同键异内容返回 `409` 拒绝。「保存并开始专注」先核对活跃会话并保存任务，再核对步骤启动专注，断网或丢响应不重建任务且支持刷新核对与同键重试。

```text
待确认草稿（支持多路径切换，确认前不写业务库）
任务：准备后端实习面试
├── 路径 A：简历与项目复盘（15 min 梳理幂等账本讲稿 / 20 min 整理状态机追问）
└── 路径 B：八股与手撕冲刺（20 min 复习并发与事务 / 25 min 练习高频算法题）
```

### ⏱️ 任务管理与后端番茄钟

> 任务、步骤与计时统一由服务端维护，刷新可恢复状态，计时结束不等于任务完成。

- **步骤进度、截止时间与双层持久化排序**：任务列表直接聚合展示步骤进展（如 `已完成 1/4 步`），任务与微步骤均支持独立截止时间（逾期提示与游标分页排序）；手动与随机排序分开持久化，步骤只在用户确认的可互换组内重排，已完成步骤保持固定。
- **沉浸专注与服务端唯一活跃会话**：可针对整个任务或单个步骤开始专注，自动进入低干扰沉浸模式并配合状态化呼吸光球展示进度；支持暂停、恢复、手动结束与到期自动结算，数据库约束限制同一用户最多只能有 1 个进行中或已暂停的会话，防止并发创建多个活跃会话。
- **到期与完成分离**：计时到期、任务完成和步骤完成分别独立记录，互不自动推导，避免一次倒计时结束把未完成任务误标为已完成。
- **一键行动反馈与无计时自述**：专注结束后支持一键选择「有开始／还没有／跳过」（跳过不写事件，取消不计入结束反馈）；任务详情页同时提供不依赖番茄钟会话的「直接做（不计时）」与账号隔离自述反馈（省略 `sessionId`），均支持按请求号核对与安全重试。

### 📅 日程规划、提醒与反馈回顾

> 将任务放进日程，基于真实卡壳记录生成局部补排，并用确定性规则兜底模型波动。

- **双视图日程、拖拽微调与规则降级**：提供按分钟比例的时间轴与列表双视图，支持拖入、移动、拉伸微调及冲突预览（顺延 / 缩短 / 另找空档 / 取消），正式安排与编辑草稿分离；读写拆为两段短事务（模型调用在事务外执行），在模型未启用、超时、异常或排程校验不通过时回退为确定性规则排程并明确说明实际来源。
- **基于「未开始」反馈的局部补排与阻因诊断**：从历史页选择真实「未开始」反馈发起补排，后端复验归属后生成局部补排草稿，保留需要锁定的已有安排并避开活跃专注，经用户确认后再更新日程；当无合规空档时，后端精确核对并解释前序缺失、剩余时段不足、顺序约束、截止时间或占用等具体阻因。
- **账号级站内提醒**：提供 0 / 5 / 10 / 15 分钟提前量，页面可见时按服务端时间定期检查，支持延后、跳过、关闭以及一键跳转专注确认。
- **三类独立统计与追问**：历史页将任务完成、计时结束原因与自述反馈按三类独立事实分别统计；向 AI 追问下一步建议时，涉及历史反馈的引用由后端查库核对。

### 🛡️ 受控 AI、真源隔离与成本护栏

> AI 只出草稿和建议，写库权限、事实核验、并发隔离与调用成本由后端控制。

- **工具白名单与执行预算**：仅开放 1 个草稿工具与 3 个只读查询工具，禁止模型直接写库、改偏好或控制计时，聊天口头“确认”无效；单次对话硬限 3 轮模型调用 / 4 次工具调用 / 60 秒总超时，末轮强制禁工具防止无限循环。
- **反幻觉复核、输出安检与流式观测**：历史引用按当前登录用户回查 PostgreSQL 原表逐字段复核，通过后由服务端模板生成「已核验」正文；默认开启的 `AgentOutputGuard` 与 `TaskSuggestionService` 均统一执行单一 Markdown 代码围栏清洗及脱敏日志诊断，并在预算内为 Agent 提供单次格式纠偏（未通过数据库复核的引用直接拒收）；SSE 实时推送 5 个受控阶段并在终态返回耗时、TTFT 与 Token 摘要（缺失留空不伪造 `0`）。
- **真源隔离、账户鉴权与代次保护**：密码与微信绑定共用统一用户身份并校验所有权，防止跨用户越权；持久化 AI 作业维护单调递增执行代次，按执行代次条件更新，防止租约过期后旧线程晚到覆盖新结果；用户偏好查询直接走 PostgreSQL 索引，不引入额外的 Redis 偏好缓存与一致性复杂度。
- **Redis 成本护栏与故障隔离**：通过 Lua 脚本与主节点时钟实现两级滑动窗限流（单用户 5 次 / 60 秒、全局 30 次 / 60 秒）；Redis 不可用时拒绝新的付费 AI 请求（返回 `503`），依赖 PostgreSQL 的登录、手工任务、番茄钟与规则日程不受 Redis 故障影响；独立记录 Token 消耗并支持按历史均值做断网估算。

## 系统流程

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant W as Vue 3 工作台
    participant A as Spring Boot API
    participant R as Redis 7.4 护栏
    participant G as 受控 Agent / 日程服务
    participant L as DashScope 模型
    participant P as PostgreSQL 16

    U->>W: 输入模糊目标（支持单轮多任务）
    W->>A: 发起 SSE 流式请求（带可信会话 Cookie）
    A->>R: Lua 两级滑动窗限流 + 在途去重

    alt Redis 不可用或触发限流
        R-->>A: 拒绝付费 AI（503 故障拒绝 / 429 限流）
        A-->>W: 开流前返回标准 HTTP JSON 错误（手工业务不依赖 Redis）
    else 准入通过
        A->>G: 启动受控循环（3 轮 / 4 工具 / 60s 预算）
        loop 预算内推理与只读查库
            G->>L: 事务外远程推理（SSE 推送 5 个受控阶段）
            opt 调用只读工具 / 引用历史反馈
                G->>P: 按当前用户回查真源复核，通过由服务端模板生成正文
            end
            opt Output Guard 检出纯格式异常
                G->>G: 剥离代码围栏；仍失败则在剩余预算内禁工具纠偏 1 次（非法引用直接拒收）
            end
        end
        G-->>W: 返回可编辑多路径步骤草稿（不直接落库）
    end

    U->>W: 选择路径、编辑步骤并点击确认保存
    W->>A: 提交确认（附幂等键与编辑后的任务）
    A->>P: 后端计算并校验内容指纹，单事务幂等保存确认记录与任务（同键异容返 409）
    A-->>W: 返回正式任务（支持批量部分成功安全重试）

    U->>W: 开启番茄钟专注（整任务或单步骤）
    A->>P: 后端状态机校验（单用户最多 1 个 RUNNING / PAUSED）
    U->>W: 结束或卡壳后记录「还没有」行动反馈
    A->>P: 持久化真实反馈事件

    U->>W: 从历史页基于该反馈发起日程局部补排
    A->>P: 短事务① 读取日程快照、活跃番茄钟与版本指纹
    A->>L: 事务外生成补排草稿（保留需锁定安排，避开活跃专注）
    alt 模型超时、异常或排程校验不通过
        G->>G: 回退为确定性规则排程
    end
    A->>P: 短事务② 校验版本乐观锁，保存补排草稿
    A-->>W: 展示差异预览，用户确认后原子更新日程与站内提醒
```

## 架构与技术选型

```mermaid
flowchart TB
    User(["用户浏览器"]) --> Web["Vue 3 工作台<br/>任务 · 番茄钟 · 日程 · AI 助手"]
    Web -->|"REST + SSE 流式推送"| API

    subgraph Backend["Spring Boot 单体后端"]
        API["接口层<br/>登录鉴权 · 防越权 · AI 阶段推送"]
        Core["业务层<br/>确认幂等 · 番茄钟状态机 · 日程与局部补排"]
        Agent["受控 AI 助手<br/>4 个受限工具 · 轮次与超时上限<br/>输出安检 · 历史引用查库核对"]
        Guard["AI 调度<br/>执行代次隔离 · Token 记录"]
        API --> Core
        API --> Agent
        Agent --> Guard
        Agent -.->|"只出草稿<br/>用户确认后才保存"| Core
    end

    Core -->|"本地事务 + 数据库约束"| PG[("PostgreSQL 16<br/>任务、番茄钟、登录态、确认记录的唯一真源")]
    Guard -->|"作业状态 + 代次号"| PG
    Guard -->|"两级限流 + 在途去重<br/>不可用时拒绝付费 AI"| Redis[("Redis 7.4<br/>成本护栏")]
    Agent -->|"远程调用，不占数据库事务"| LLM["阿里云百炼 DashScope<br/>默认 deepseek-v4.1-flash-1017"]
```

> **为什么用单体而不拆微服务？** 保存任务、切换番茄钟状态、记录执行反馈这些核心动作，都依赖同一个数据库里的本地强一致事务。按当前体量，单体开发快、好排错，也不用承担分布式事务和额外的运维复杂度。

| 模块 | 技术 | 作用 |
| :--- | :--- | :--- |
| **前端** | Vue 3.5、Vite 8、Axios、SSE | 任务工作台、番茄钟、日程与 AI 流式进度；不把浏览器当作数据权威，刷新可恢复状态 |
| **后端** | Java 21、Spring Boot 3.4.4、Spring Security、Spring Session JDBC | 统一可信身份、防跨用户越权、业务事务与 SSE 推送 |
| **数据库** | PostgreSQL 16、Spring JDBC（迁移脚本 `V001`–`V018`） | 任务、步骤、番茄钟、登录态、确认记录与 AI 作业 |
| **限流与防重** | Redis 7.4（Lua 原子脚本 + 主节点 `TIME`） | 两级滑动窗限流与在途去重；不可用时拒绝付费 AI，依赖 PostgreSQL 的业务不受影响 |
| **AI** | Spring AI Alibaba 1.0.0.2、阿里云百炼 DashScope（默认 `deepseek-v4.1-flash-1017`，可配置 Qwen 等） | 多任务/多路径微步骤草稿、下一步建议与日程草稿；限制工具范围、预算与输出格式 |
| **工程验证** | JUnit 5、Testcontainers（PostgreSQL + Redis + Toxiproxy）、Node Test、Python | 离线单测、真实中间件故障注入与离线对照评测 |

## 本地运行

### 环境要求

| 组件 | 要求 | 说明 |
| :--- | :--- | :--- |
| JDK | 21 | 后端自带 Maven Wrapper，无需单独安装 Maven |
| Node.js | 22.12+ | 前端开发与构建 |
| Docker | Engine + Compose v2 | 启动本地 PostgreSQL 16 |
| PowerShell | 7 | 运行自动化验证脚本 |
| DashScope API Key | 可选 | 仅开启真实 AI 功能时需要 |

### 1. 基础体验

按以下步骤启动后，即可使用注册登录、手工任务、番茄钟、历史记录与规则日程：

1. **准备配置**：在项目根目录将 [.env.example](.env.example) 复制为本地 `.env`（填写 `PGVECTOR_USERNAME` / `PGVECTOR_PASSWORD`）。**密钥只放在本地 `.env` 或后端环境变量里，不要写进前端 `VITE_*`，也不要提交到 Git。**
2. **启动 PostgreSQL**：
   
   ```powershell
   docker compose up -d db
   docker compose ps
   ```
3. **启动后端（端口 `8123`，基础路径 `/api`）**：
   ```powershell
   $env:PGVECTOR_URL = 'jdbc:postgresql://127.0.0.1:15432/sharkat'
   $env:PGVECTOR_USERNAME = 'sharkat' # 需与 .env 中的 PGVECTOR_USERNAME 保持一致
   $env:PGVECTOR_PASSWORD = Read-Host '输入数据库密码'
   cd server
   .\mvnw.cmd spring-boot:run '-Dspring-boot.run.arguments=--server.address=127.0.0.1'
   ```
   另开终端检查：`Invoke-WebRequest http://127.0.0.1:8123/api/health`，返回 `200 ok` 即启动成功。
4. **启动前端（端口 `3000`）**：
   ```powershell
   $env:VITE_FOCUSBUDDY_WECHAT_ENABLED = 'false'
   cd client
   npm ci
   npm run dev
   ```
   浏览器访问 `http://127.0.0.1:3000/focusbuddy/login`，注册后即可体验。

### 2. 启用真实 AI

如需在本地启用真实 AI，除上述基础环境外，还需满足：

1. 后端设置 `DASHSCOPE_API_KEY`；
2. 启用并连接 Redis（Redis 不可用时付费 AI 请求按设计拒绝）；
3. 按顺序执行 `V009`–`V017` 数据库迁移（本地 Compose 首次初始化执行 `V001`–`V008` 和反馈迁移 `V018`，应用启动时不自动迁移）；
4. 打开对应 AI 功能开关（`AgentOutputGuard` 已默认开启，可按需调整）。

完整环境变量、Redis 启用与迁移步骤见 [本地开发文档](docs/development/LOCAL_DEVELOPMENT.md)。

### 常见问题

| 现象 | 处理方式 |
| :--- | :--- |
| 后端启动时连不上数据库 | `docker compose ps` 确认 `db` 状态正常；核对 `PGVECTOR_URL` 端口为 `15432`，`PGVECTOR_USERNAME` / 密码与 `.env` 一致 |
| 页面提示无法连接后端 | 先访问 `http://127.0.0.1:8123/api/health`；前端开发代理固定把 `/api` 转发到 `127.0.0.1:8123` |
| AI 请求返回 `503`（如 `GLOBAL_LIMITER_UNAVAILABLE`、`ADMISSION_UNAVAILABLE`） | Redis 未启用或不可用，付费 AI 按设计拒绝；启用方式见本地开发文档「可选 Redis」 |
| AI 请求返回 `429` | 触发单用户 5 次 / 60 秒或全局 30 次 / 60 秒限流，稍后再试 |
| AI 报错，但手工任务正常 | 检查后端是否设置了 `DASHSCOPE_API_KEY`、是否执行了 `V009`–`V017` 迁移；手工任务不依赖模型 |

常用自动化验证入口（仓库根目录 PowerShell 7）：

```powershell
.\scripts\verify.ps1 backend   # 后端离线单测
.\scripts\verify.ps1 frontend  # 前端单测与构建
.\scripts\verify.ps1 eval      # 离线 Agent 评测（默认 agent 套件）
.\scripts\verify.ps1 eval -EvalSuite schedule      # 日程评测
.\scripts\verify.ps1 eval -EvalSuite output-guard  # 输出安检评测
```

## 目录结构

```text
FocusBuddy/
├── client/               # Vue 3 前端（页面、状态管理、SSE 客户端与 Node 测试）
├── server/               # Spring Boot 后端（Controller、Service、Agent、输出安检、SQL 迁移与 Lua 脚本）
├── scripts/              # 自动化验证、JAR 检查与 Python 单变量对照报告脚本
├── docs/development/     # 本地开发与验证文档
├── deploy/showcase/      # Linux HTTPS 展示版部署配置
├── docker-compose.yml    # 本地开发容器编排
└── README.md
```

## 开源许可证

FocusBuddy 采用 MIT 许可证发布，详见 [LICENSE](LICENSE)。

随附的 Maven Wrapper 材料保留 Apache-2.0 许可和声明，详见 [licenses/maven-wrapper-LICENSE.txt](licenses/maven-wrapper-LICENSE.txt) 和 [licenses/maven-wrapper-NOTICE.txt](licenses/maven-wrapper-NOTICE.txt)。
