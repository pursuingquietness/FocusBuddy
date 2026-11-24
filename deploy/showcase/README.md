# FocusBuddy 0.4.1 展示版部署

> 本文为独立 Linux 主机的展示版方案，不是微信云托管配置。所需 Compose 挂载文件、快照工具和后端镜像检查脚本随仓库提供。本地构建及启动检查不等于公网 HTTPS、真实模型或云平台验收，部署前须在目标环境核对域名、证书和备份。

展示版使用单台 Linux 主机。Nginx 容器同时托管 Vue 和终止 HTTPS，按 Compose 服务名连接后端。数据库和后端没有宿主机端口映射。默认只在 `127.0.0.1:8443` 提供预发布入口。

## 生成并核对部署快照

在项目根目录使用 Python 3.11 或更新版本运行以下命令。快照需要现有 Git 工作树及其跟踪文件清单，并读取当前部署输入的工作树内容，包括已验收的未提交改动。清单包含基础 Git 提交、每个输入的 SHA-256 和快照版本。服务器应记录该版本、ZIP 校验值和实际镜像 ID。

```sh
python deploy/showcase/snapshot.py tmp/showcase-export
```

只传输快照 ZIP 及其校验文件。经批准传到服务器后，在新目录核对并解压。

```sh
sha256sum -c focusbuddy-showcase-*.zip.sha256
unzip focusbuddy-showcase-*.zip -d /path/to/new-release
cd /path/to/new-release
```

## 配置隔离预发布

1. 准备 Linux、Docker Engine、Compose 插件、可用于预发布访问的域名和证书。证书须覆盖该域名，将 `fullchain.pem`、`privkey.pem` 放在快照外的受控目录。
2. 从 `deploy/showcase/.env.example` 复制一份到快照外，设为 `0600`。将 `SHOWCASE_REVISION` 设置为清单的 `revision`，填写域名、证书绝对路径和两份独立随机数据库密码。预发布保留回环绑定，先让 Qwen Key 留空。真实值通过主机受控配置交付。
3. 使用独立 Compose 项目名和新数据卷。DB 首次初始化时依次应用 V001–V008，应用只使用 `focusbuddy_app` 的业务表权限。已有数据卷须先确认版本、角色、备份和迁移授权。初始化失败时停止并排查已执行脚本。

```sh
export SHOWCASE_ENV=/path/to/private/showcase.env
compose() { docker compose --env-file "$SHOWCASE_ENV" -p focusbuddy-preview -f compose.showcase.yml "$@"; }
compose config --quiet
compose build
compose run --no-deps --rm --entrypoint java \
  -v "$PWD/scripts/CheckReleaseJar.java:/tmp/CheckReleaseJar.java:ro" \
  backend /tmp/CheckReleaseJar.java /app/target/sharkat-ai-agent-0.4.1-SNAPSHOT.jar
compose up -d --no-build
compose ps
```

检查两镜像的 ID，以及实际容器使用的镜像 ID。后端运行层只复制在构建阶段通过扫描的 JAR。前端运行层只复制 Vite 静态产物和公开的 Nginx 配置，TLS 私钥只在运行时挂载。另核对容器端口，确认只有 Web 的回环端口发布。

Redis 基础设施默认为关闭。需要验证时，在外置配置设置 `FOCUSBUDDY_REDIS_ENABLED=true` 和独立生成的 `FOCUSBUDDY_REDIS_PASSWORD`，密码长度为 64 个十六进制字符。使用 `compose --profile redis up -d --no-build`。Redis 只加入 `data` 网络，后端通过 `redis:6379` 连接。检查 `compose --profile redis ps` 的健康状态和后端日志的 `redis_status`，升级链路仍报告 `paid_ai_upgrade_ready=false`。关闭时先撤销启用开关并重建后端，再执行 `compose --profile redis stop redis`。

默认代理网段是 `172.29.91.0/28`，容器动态地址从 `172.29.91.8/29` 分配，Nginx 固定地址是 `172.29.91.2`。后端按这个地址精确匹配可信 Nginx。如与主机路由冲突，在外置配置同时指定 `SHOWCASE_EDGE_SUBNET`、`SHOWCASE_EDGE_IP_RANGE` 和 `SHOWCASE_PROXY_IP`。动态地址池必须在网段内，Nginx 地址必须在同一网段且位于动态池外，并避开网关地址。 [Docker Compose 网络](https://docs.docker.com/compose/how-tos/networking/)

已有环境更新此网络配置时，在维护窗口用同一个 Compose 项目名执行 `compose down`，再执行 `compose up -d --no-build` 重建网络并继续使用原命名卷。保留数据库配置和卷，勿给 `down` 添加 `--volumes`。

## 验证备份和恢复

在明确的目标和授权范围内导出备份。以下命令用于上述新建预发布实例，备份文件放在快照之外。

```sh
BACKUP=/path/to/private/preview-sharkat.dump
(umask 077; set -C; compose exec -T db pg_dump -U postgres -Fc sharkat > "$BACKUP")
test -s "$BACKUP"
sha256sum "$BACKUP"
```

使用同一 PostgreSQL 镜像在单独的、无网络和无宿主机端口的测试容器恢复到空库。通过 `pg_restore --exit-on-error --single-transaction --no-owner --no-privileges` 试恢复，再核对任务、账户、会话、日程和提醒表及关键行数。已有业务数据还要核对应用角色、权限和扩展，记录恢复结果后才允许相关生产操作。 [PostgreSQL 16 恢复文档](https://www.postgresql.org/docs/16/app-pgrestore.html)

## 最低验收与开放条件

通过 SSH 端口转发访问回环入口。测试时域名和证书校验应保留，例如 `curl --resolve '<域名>:8443:127.0.0.1' 'https://<域名>:8443/api/health'`。

| 检查 | 通过条件 |
|---|---|
| HTTPS 和认证 | 正常证书链。无 CSRF 的注册被拒绝。持有效令牌可注册、登录、读取会话和登出。Cookie 带 Secure、HttpOnly、SameSite=Lax 和 Path=/api。 |
| CORS 和文档 | 未知 Origin、`null` Origin 及跨域预检失败，无授权头。匿名文档入口不可用。微信登录和绑定入口不显示，微信 API 返回 404。 |
| 业务 | 合成账号创建带微步骤的任务，计时启停且刷新后可恢复，保存日程并验证一条提醒。 |
| Qwen 和费用 | 使用独立展示 Key。优先核实所选模型有免费额度并启用「免费额度用完即停」；若不可用，先落实可强制停止的费用上限及批准的测试额度。用合成提示执行少量真实 SSE，核对响应、调用次数、用量及失败时手动流程仍可用。代理的全站 AI 请求限速为每分钟 6 次、突发 3 次。费用上限由百炼或上游受控预算执行。规则日程仍可用。 [百炼用完即停](https://help.aliyun.com/zh/model-studio/new-free-quota) |
| 旧产物与数据 | 已处理可能外发且仍有效的旧凭据。使用新的专用配置完成预发布，核对备份试恢复，后端和数据库无公网端口。 |

只有以上条件全部通过并取得明确授权后，才调整 DNS、防火墙和 `SHOWCASE_BIND_IP`。正式使用 443 时同步设置 `SHOWCASE_HTTPS_PORT=443`。保留上一个经检查的镜像 ID 和配置版本，更新镜像时保留数据库卷。
