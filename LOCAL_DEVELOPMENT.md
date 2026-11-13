# 本地开发

需要 JDK 21、Maven 3.9、Node.js 22.12 或更新版本、npm 与 PostgreSQL 16。在 `server/` 内，Windows 可用 `mvnw.cmd`，Linux 可用 `bash ./mvnw`。首次运行 Wrapper 或安装依赖需要访问相应依赖仓库。

## 数据库和配置

创建单独的空开发库和开发账号。按编号执行 [V001–V008](server/src/main/resources/db/focusbuddy) SQL，每个文件使用 `psql -X -v ON_ERROR_STOP=1 -f <文件>`。已有库先核对版本及备份。应用启动不自动执行这些迁移。

从 [本地配置模板](server/config/application-local.yml.example) 复制为 `server/config/application-local.yml`，按本机开发环境填写，或设置 `PGVECTOR_URL`、`PGVECTOR_USERNAME`、`PGVECTOR_PASSWORD`。真实 Qwen 使用后端环境变量 `DASHSCOPE_API_KEY`。本机配置和实际密钥应留在 Git 之外。

## 启动

从仓库根目录进入后端工程，再打包和启动。

```sh
cd server
mvn -B -DskipTests clean package
java ../scripts/CheckReleaseJar.java target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar
java -jar target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar --spring.profiles.active=local --server.address=127.0.0.1
```

在另一个终端启动前端。

```sh
cd client
npm ci --no-audit --no-fund
npm run dev
```

打开 `http://127.0.0.1:3000/focusbuddy/login`。开发代理转发 `/api` 到后端 8123 端口。用 `http://127.0.0.1:8123/api/health` 检查进程是否可达。

`local` 使用用户名密码会话。本机专用固定身份需要显式使用 `local,focusbuddy-dev`，设置从隔离开发库取得的 `FOCUSBUDDY_DEV_USER_ID`，并保持回环绑定及禁用转发头。正式 HTTPS 使用 `prod`，入口及 Cookie 要求见 [展示版部署](deploy/showcase/README.md)。

## 测试

在根目录使用 PowerShell 7。

```powershell
./scripts/verify.ps1 backend
./scripts/verify.ps1 frontend
```

前端也可在 `client/` 内运行 `node --test` 和 `npm run build`。离线 Java 验证使用固定输入或模型替身。已有 Maven 缓存可用 `-Offline -MavenRepository <缓存目录>` 指定。

数据库测试只能在专用测试实例运行。标准门禁要求显式设置 `FOCUSBUDDY_PG_TEST=true`、`FOCUSBUDDY_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:5432/sharkat` 及测试用户名和密码，再执行 `./scripts/verify.ps1 postgres`。认证专项使用可销毁的本机 `fb_auth_test` 数据库和同名测试角色，并设置 `FOCUSBUDDY_AUTH_IT_URL`，在 `server/` 内执行 `mvn -B -Dtest=AuthenticationPostgresTest test`。专项要求的无密码连接仅限隔离测试实例。使用测试库前先核对连接归属。

在根目录运行 [JAR 私密资源检查](scripts/CheckReleaseJar.java) 时，传入 server/target/ 下的 JAR 路径。后端镜像从仓库根目录构建，以便包含项目级 JAR 检查脚本。

正式发布预检、展示版快照和带版本证据的固定评测需要现有 Git 工作树及提交。[API 契约](docs/PHASE4_API_CONTRACT.md)和 [固定评测](docs/EVAL.md)提供更细的检查入口。
