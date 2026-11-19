# 本地开发

需要 JDK 21、Node.js 22.12 或兼容当前 Vite 的更新版本、npm 与 PostgreSQL 16。数据库可通过 Docker Engine + Compose v2 启动。后端附带 Maven 3.9.9 Wrapper，无须另外安装 Maven：在 `server/` 内，Windows 使用 `mvnw.cmd`，Linux 使用 `bash ./mvnw`。首次运行 Wrapper 或安装依赖需要访问相应依赖仓库。Windows 验证脚本需要 PowerShell 7。

## 数据库和配置

首次运行按[README](../../README.md#本地运行)复制 `.env.example`、设置数据库密码，再从根目录执行 `docker compose up -d db`。宿主机使用 `jdbc:postgresql://127.0.0.1:15432/sharkat`，容器中的 backend 使用 `db:5432`；应用本机默认 URL 的端口是 5432。`.env` 仅供 Compose 变量替换，宿主机 Maven 进程须另行设置环境变量或外置配置。首次空卷执行 V001–V008；已有卷不会重新初始化。不要对已有业务数据卷执行 `down -v`。


若使用自己安装的 PostgreSQL，则创建单独的空开发库和开发账号，按编号执行 [V001–V008](../../server/src/main/resources/db/focusbuddy) SQL，每个文件使用 `psql -X -v ON_ERROR_STOP=1 -f <文件>`。已有库先核对版本及备份。应用启动不自动执行这些迁移，不要再向已由 Compose 初始化的库重复执行。

从 [本地配置模板](../../server/config/application-local.yml.example) 复制为 `server/config/application-local.yml`，按本机开发环境填写，或设置 `PGVECTOR_URL`、`PGVECTOR_USERNAME`、`PGVECTOR_PASSWORD`。真实 Qwen 使用后端环境变量 `DASHSCOPE_API_KEY`。本机配置和实际密钥应留在 Git 之外。

## 启动

推荐的开发启动命令见 README。也可以从仓库根目录打包并启动 JAR（PowerShell）：

```powershell
$env:PGVECTOR_URL = 'jdbc:postgresql://127.0.0.1:15432/sharkat'
$env:PGVECTOR_USERNAME = 'sharkat' # 与 .env 中保持一致
$env:PGVECTOR_PASSWORD = Read-Host '输入 .env 中设置的 PGVECTOR_PASSWORD'
cd server
.\mvnw.cmd -B -DskipTests clean package
java ../scripts/CheckReleaseJar.java target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar
java -jar target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar --spring.profiles.active=local --server.address=127.0.0.1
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

## 测试

`backend` 使用明确的离线白名单，不访问真实模型。`LocalCorsTest` 和 `LocalIdentitySecurityTest` 是 [ReleaseSecurityTest.java](../../server/src/test/java/com/sharkat/aiagent/focusbuddy/auth/ReleaseSecurityTest.java) 中的顶层测试类，同文件并不表示测试不存在；验证脚本逐类检查本轮报告。


在根目录使用 PowerShell 7。

```powershell
./scripts/verify.ps1 backend
./scripts/verify.ps1 frontend
```

前端也可在 `client/` 内运行 `node --test` 和 `npm run build`。离线 Java 验证使用固定输入或模型替身。已有 Maven 缓存可用 `-Offline -MavenRepository <缓存目录>` 指定。

数据库测试只能在专用测试实例运行。`postgres` 模式仍只接受脚本固定的本机 URL：显式设置 `FOCUSBUDDY_PG_TEST=true`、`FOCUSBUDDY_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:5432/sharkat` 及测试用户名和密码，再执行 `./scripts/verify.ps1 postgres`。这与 README 的 15432 开发库不是同一连接入口，不能直接照搬。认证专项使用可销毁的本机 `fb_auth_test` 数据库和同名测试角色，并设置 `FOCUSBUDDY_AUTH_IT_URL`，在 `server/` 内执行 `.\mvnw.cmd -B -Dtest=AuthenticationPostgresTest test`。专项要求的无密码连接仅限隔离测试实例。使用测试库前先核对连接归属。

在根目录运行 [JAR 私密资源检查](../../scripts/CheckReleaseJar.java) 时，传入 server/target/ 下的 JAR 路径。后端镜像从仓库根目录构建，以便包含项目级 JAR 检查脚本。

验证入口自身可用 `./scripts/test-verify.ps1` 检查，使用假工具验证失败、跳过及缺少报告时不会误报通过。普通下载 ZIP 可以构建和本机运行；展示版快照导出和带源码版本信息的评测需要 Git 工作树。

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
