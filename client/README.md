# FocusBuddy Web

Vue 3 前端提供任务与微步骤、专注计时、日程提醒、历史、偏好、账号及 AI 助手页面。开发模式使用 Vite 将 `/api` 代理到本机后端。

```sh
npm ci --no-audit --no-fund
npm run dev
node --test
npm run build
```

浏览器访问 `http://127.0.0.1:3000/focusbuddy/login`。后端启动见 [本地开发](../docs/development/LOCAL_DEVELOPMENT.md)。正式容器和同源 HTTPS 见 [展示版部署](../deploy/showcase/README.md)。展示版构建设置 `VITE_FOCUSBUDDY_WECHAT_ENABLED=false`，这个变量只控制界面入口，服务器也关闭微信功能。密钥只由后端读取。

单独构建前端容器时，默认 Nginx 配置用于本机 HTTP，代理到宿主机 8123 端口。Linux 展示版使用上面的 Compose 部署说明及独立 HTTPS 模板。
