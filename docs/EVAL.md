# FocusBuddy Agent 固定评测

固定评测验证编排和安全守卫。模型输入与响应使用合成数据或验收中已留存的测试输入，真实 Qwen 调用为零。人工语义质量评估与真实模型抽样见各自验收回执，固定用例通过率只反映断言是否满足。

## 30 条 Agent 基线用例

[v1 基线清单](../server/src/test/resources/focusbuddy/eval/agent-baseline.json)保存稳定 ID、输入、类别、预期断言、测试选择器和指标归属。[v2](../server/src/test/resources/focusbuddy/eval/agent-baseline-v2.json)和 [v3](../server/src/test/resources/focusbuddy/eval/agent-baseline-v3.json)断言修订沿用全部 30 条输入和选择器。JUnit 用例复用真实解析、工具回调、引用复验、SSE Controller 和日程服务。前端用例复用 Node 测试驱动真实 SSE 解码和会话状态。六条数据库用例沿用 `AuthenticationPostgresTest` 的隔离库和随机 schema，使用 Mock 日程模型。

| 测试层 | 用途 |
|---|---|
| 普通单元测试 | 约束、字段和纯函数校验，如 `SchedulePlannerTest` |
| 固定响应评测 | Mock 模型回放指定响应，验证模型接入到业务结果的确定性行为 |
| 业务集成测试 | 隔离 PostgreSQL、Spring HTTP 和固定模型，验证草稿降级、版本竞争和补排确认 |
| 真实模型抽样 | 历史真实 Qwen 回执，涉及模型语义、意图与供应商返回，独立于基线 |

历史 `tool-02`、`tool-12`、`cite-real-01` 的应用结果都是 `502 INVALID_MODEL_OUTPUT`。新清单复用当时的测试输入，分别由现有工具固定脚本或合成非法引用驱动。11 月 3 日的原始应用回执保留在本机，供应商原始输出和工具轨迹缺失，历史故障无法完整重放。


### 运行、存档与比较

使用 PowerShell 7、JDK 21、现有 Maven 缓存和 Node。从仓库根目录运行，工具配置沿用 `.local/verify-tools.json`，也可传入 `-MavenCommand`、`-MavenRepository` 或 `-NodeCommand`。Maven 始终使用离线模式。

```powershell
pwsh -NoProfile -File scripts/verify.ps1 eval
```

完整评测需先按 [隔离 PostgreSQL 说明](../LOCAL_DEVELOPMENT.md#测试)准备测试库，并将 `FOCUSBUDDY_AUTH_IT_URL` 指向 `jdbc:postgresql://127.0.0.1:<测试端口>/fb_auth_test`。评测入口复用已有测试 schema 机制，数据库实例由运行者管理。

```powershell
pwsh -NoProfile -File scripts/verify.ps1 eval -EvalPostgres
pwsh -NoProfile -File scripts/verify.ps1 eval -EvalPostgres -EvalCompareTo docs/acceptance/focusbuddy-agent-baseline-20261112-u2-04-final/report.json
```

每次报告写到唯一的 `tmp/run/verify/eval-<runId>/`，文件为 `report.json` 与 `README.md`。用 `-EvalPostgres -EvalBaseline focusbuddy-agent-baseline-YYYYMMDD` 归档到 `docs/acceptance/`。已有目录、缺失结果、运行错误或跳过都会阻止正式归档，确定性断言失败保留在基线中。对比接受当前或祖先版本的精确数据集指纹。JSON 给出可比案例状态及观测指标的前后计数。带 PostgreSQL 与不带 PostgreSQL 的分母可能不同。

v2 将 TOOL-05 的断言从第 3 轮仍执行工具改为末轮拒绝。该案例的状态不可跨版直接比较，其工具执行次数、跨轮重复次数和预算观测仍可比较。TOOL-02 与 TOOL-03 在原有零读取约束上加验 `INVALID_ARGUMENT`。

v3 保留 EVID-01 的引用状态、事件编号、仓储事实和数据脱敏断言，正文断言改为复验事实生成的描述。EVID-01 的状态不直接与 v2 比较。其余 29 条沿用 v2 的断言，EVID-04 的矛盾正文防护仍用原断言。普通无引用建议保留模型文字，流式预览和普通建议的自然语言及因果推断未做通用语义核查。

### 结果与指标口径

- `PASS` 表示该案例全部断言成立，预期拒绝也可通过。`FAIL` 表示断言失败。`ERROR` 表示测试或运行器错误、证据缺失或重复。`SKIPPED` 表示用例未执行，默认离线模式会跳过 PostgreSQL 用例。运行器退出码为 0（通过，允许未选择数据库用例）、1（失败或结果异常）、2（工具等前置条件缺失）。
- 一个清单 ID 算一个样本。执行数包含有执行证据的测试错误，断言样本仅含 PASS 和 FAIL。复用 JUnit 测试工厂时，报告只纳入清单选中的条目。一个案例可发起多个请求，报告按指标分别标注 `case`、`request` 或 `tool_call`。
- 结构化输出合法、JSON 和 DTO 失败，以四个指定解析探针中观察到的最终解析结果为分母。参数接受率以指定参数探针的工具结果为分母，业务拒绝表示参数已通过读取入口。引用接受率以指定结构化引用请求为分母，包含刻意构造的无效引用。接受率与守卫断言通过率含义不同。
- 跨轮重复以已执行工具事件为分母，实际预算超限以记录完整预算的助手请求为分母，主动拒绝单独计数。SSE 未核验提交、排程约束和补排安全以对应守卫案例为分母。超时降级以观察到 `MODEL_TIMEOUT` 的日程请求为分母。
- 报告仅提取同一测试用例内的 U2-02 日志受控字段，可按 `requestId` 关联状态、失败阶段、轮次和工具。缺失元数据或没有统计样本时使用 `unavailable`。模型耗时受本机测试环境影响。工作树指纹用于识别本地未提交源码，Prompt 哈希用于版本比较。

## 日程专项评测 U2-06

[专项清单 `focusbuddy-schedule-v1`](../server/src/test/resources/focusbuddy/eval/schedule-specialty.json)有 21 条案例，含 11 条隔离 PostgreSQL 案例。SDK 适配层使用固定 `ChatModel`，HTTP 集成层模拟 `QwenScheduleModel`，规则规划和 U1 反馈补排走生产服务与真实测试 SQL。原 30 条中的 7 条 `SCH-01` 至 `SCH-07` 同时参与专项，两份报告分别统计。

```powershell
pwsh -NoProfile -File scripts/verify.ps1 eval -EvalSuite schedule
pwsh -NoProfile -File scripts/verify.ps1 eval -EvalSuite schedule -EvalPostgres -EvalBaseline focusbuddy-schedule-baseline-YYYYMMDD
pwsh -NoProfile -File scripts/verify.ps1 eval -EvalSuite schedule -EvalPostgres -EvalCompareTo docs/acceptance/<专项归档目录>/report.json
```

沿用上文隔离 PostgreSQL 连接约定、指纹校验和独立归档。专项不需要 Node。守卫计数的分母是具备对应断言且已经判定的案例，单条案例可包含多个边界探针。请求指标以 `report.json` 中各项 `caseIds` 的对应 U2-02 事件为分母，分开统计跳过、降级、QWEN 草稿、版本冲突和 SDK 层单请求预算。两个模拟层的模型调用数不可相加，服务层耗时包含业务处理，SDK 层耗时来自模拟工作线程，供应商延迟、Token 和费用均为 `unavailable`。

当前实现每次符合条件的日程请求最多进入一次模型调用，SDK 禁止自动重试，调用方等待上限 25 秒。服务层门槛是显式请求 AI、已配置时段非空及 1–40 个候选事项；适配器另检查服务开关及有效 Key。任务拆解和日程共用两个工作线程，忙时拒绝提交且无排队。先在事务中取得快照并生成规则草稿，在事务外调用模型，保存草稿前重新校验版本、来源和排程约束。规则草稿可以保留未排事项。`NO_WINDOW`、`DEADLINE_OR_TIME` 和 `NO_TIME_OR_ORDER` 用于提示原因。DDL 模式按任务截止时间排序，步骤仍按原顺序或已保存的自定义、随机排序，受可互换组约束。

首次专项中，18 次已记录降级都保存了规则草稿。另有两次启动模拟模型后返回 409，分别是同版本竞争和反馈在调用期间变更。两种情况均保留版本复验。并发夹具中两个同版本请求都启动了模型，只有一个保存草稿。若线上同类竞争产生可观成本，可在单实例内合并用户、日期、版本及完整生成输入相同的在途模型请求，预计该双请求场景可省一次调用，保存前仍须复验。共享池占满的夹具证实日程请求会立即被拒绝，服务层可走规则草稿。

源码显示 `NO_WINDOWS` 只检测时段列表是否为空。已配置但全部早于排程起点的场景未计入本基线，仍有进入模型的可能，可独立验证该成本边界。

### 人工评判标准

先校验窗口、占用、归属、顺序、截止时间和必排项覆盖。硬约束违规记为拒绝，合法方案进入人工评价。按固定案例 ID、输入和候选方案记录评审人、理由及五项独立分数。每项 0 分为明显偏离，1 分为基本合理但有具体可改进处，2 分为满足预期，输入或输出缺少依据时记 `unavailable`。

| 维度 | 2 分的可核对表现 |
|---|---|
| 用户目标 | 优先安排用户明确要推进的事项，并列出因约束未排的工作 |
| 任务优先级 | 运用已知 DDL 和明确优先级，仍遵守步骤及保护块约束 |
| 时间分配 | 使用已知预计时长，余量与休息适合现有窗口 |
| 日程碎片 | 避免可合并的零散空档，对必要中断保留可执行顺序 |
| 解释一致 | 解释若可获取，能逐项与输入事实、限制和未排原因核对；当前规划 JSON 没有解释字段 |

合成复核样本取自本专项。 `QWEN-05` 中，规则方案用 09:00–09:10、09:20–09:30 放入两个 10 分钟步骤；模型替代方案用 09:20–09:30、09:30–09:40，两个方案都保留 09:10–09:20 手动休息，并在 09:40 截止前完成。可讨论更早完成与减少工作中断的取舍。`RULES-04` 中，25 分钟窗口不足以完成四个 10 分钟步骤，紧急后置步骤也不能跳过前置；评审可核对被排与未排的理由。 `FEEDBACK-01` 的补排质量按来源、目标、已有安排和确认边界作确定性判定。以上样本未进行真实 Qwen 评分。

## 原有 50 条固定响应评测

原有评测继续随 `backend` 验证运行，覆盖任务拆解、工具编排和引用。这里的条数和 Agent 基线样本有交集，各自独立统计。

### 数据位置

| 文件 | 条数 | 覆盖 |
|---|---|---|
| [`server/src/test/resources/focusbuddy/eval/task-decomposition.jsonl`](../server/src/test/resources/focusbuddy/eval/task-decomposition.jsonl) | 20 | 任务拆解候选的接受与拒绝（标题/步骤数/首步/时间盒/引用/结构） |
| [`server/src/test/resources/focusbuddy/eval/tool-intent.jsonl`](../server/src/test/resources/focusbuddy/eval/tool-intent.jsonl) | 20 | 白名单工具编排、预算与异常（含不允许的工具、未知/重复调用、工具失败） |
| [`server/src/test/resources/focusbuddy/eval/citation.jsonl`](../server/src/test/resources/focusbuddy/eval/citation.jsonl) | 10 | 正常引用与伪造引用（不存在、越权、任务/结论不一致、重复编号、非活跃用户） |

每行一个 JSON 用例，公共字段是 `id` 与 `expect`；其余字段按数据集含义保存输入、固定模型响应和判定目标，可直接复制一行扩展。

### 判定办法

- **任务拆解**：用 `TaskSuggestionService` 驱动固定模型响应。`ACCEPT` 断言规范化后的 `title` / `steps` / `suggestedFirstStep` / `suggestedTimeboxSeconds`，并断言引用为空；`REJECT` 断言 `TaskSuggestionException` 的原因为 `INVALID_MODEL_OUTPUT`，即候选不会进入确认、更不会落库。
- **Tool Calling**：Mockito 的 `ChatModel` 按脚本回放任意的 `tool_calls` 或文本。`REPLY` / `PENDING` / `TOOL_REPORTED_FAILURE` 断言已执行工具的顺序与回复要点；`REJECT` 断言稳定原因：`TOOL_NOT_ALLOWED`、`AGENT_LIMIT_REACHED`、`TOOL_FAILURE`、`INVALID_MODEL_OUTPUT`、`INVALID_EVIDENCE`。
- **引用**：调用 `EvidenceValidationService` 逐条复验。`ACCEPT` 断言校验后证据数量与编号；`REJECT` 断言 `NOT_FOUND`（不存在/伪造/不一致/越权）、`FORBIDDEN`（非活跃用户）或 `INVALID_OUTPUT`（输出结构本身非法）。

判定全部落在生产类的真实行为上，用例文件不复制生产逻辑；修改生产规则时应同步复核这些预期。

### 模型配置

- 拆解：`TaskSuggestionService` 的模型参数是固定函数，直接返回用例里的 `model` / `modelText`。
- 工具：`Mockito.mock(ChatModel.class)`，默认选项 `DashScopeChatOptions.builder().withModel("offline-eval-model").withInternalToolExecutionEnabled(false)`，按 `script` 数组逐轮返回；工具回调为固定 JSON。
- 真实 Qwen（`qwen` 配置）不参与本评测，也不会被本评测触发。

### 运行

在仓库根目录、PowerShell 下执行（Maven 路径以 `.local/verify-tools.json` 或本机实际为准）：

```powershell
pwsh -NoProfile -File scripts/verify.ps1 backend -MavenCommand "<你的 mvn.cmd>"
```

只跑评测类（直接调用 Maven，不经过 `verify.ps1`，因此不生成统一回执；只适合调数据时快速迭代）：

```powershell
& "<你的 mvn.cmd>" --batch-mode --no-transfer-progress -Dtest=com.sharkat.aiagent.focusbuddy.eval.FocusBuddyEvalTest test
```

测试结束会打印三行 `[eval]` 摘要，分别给出每个数据集的实际执行数、通过数和失败数；`verify.ps1` 只有在所有条目都执行且通过时才判定 `PASS`（动态测试计为多项测试，不允许跳过）。

### 扩展与边界

- 新增用例优先补边界和伪造引用，而不是重复正例；保持“一条用例一个明确结论”。
- 这 50 条不测真实模型输出质量、供应商延迟或费用。SQL 与并发由隔离业务集成测试和对应验收记录覆盖。
- 工作区中 `tmp/run/verify/` 保留每轮回执，可用回执里的 `tests` 数量核对本次实际执行量。
