# EasyMall 前端验证

本仓库包含用户端 `easymall-front-web`、管理端 `easymall-front-admin` 和共用测试目录 `tests`。使用 Node.js 22.15.0、npm 10 和已安装的 Google Chrome。浏览器测试由 playwright-core 驱动本机 Chrome。

## 新检出环境

在尚无 node_modules 的全新工作副本，从仓库根目录按三个 npm 锁文件安装。已有依赖的工作区可直接运行下方验证命令。

```powershell
npm ci --prefix easymall-front-web --no-audit --no-fund
npm ci --prefix easymall-front-admin --no-audit --no-fund
npm ci --prefix tests --ignore-scripts --no-audit --no-fund
```

## 本地与 CI 共用验证

```powershell
Set-Location tests
npm test
npm run test:e2e
# 仅分析两个应用的构建体积时运行
node build-check.mjs
```

- 单测覆盖 Worker、消息合并、登录恢复、重复提交、结算、售后和模板组件注册等。两个应用目录的 `npm test` 也可分别运行本端及共用单测。
- 浏览器测试先执行两端 Vite 生产构建，将输出保留在内存中。使用本机 HTTP、WebSocket 与模拟业务响应，不需要开发配置或真实账户。用户端覆盖导购、重连补查、重复确认和刷新恢复，管理端覆盖周报图表。
- 构建检查输出每端一行 JSON。initial 表示入口及静态依赖，routes 表示各动态路由扣除入口后的静态依赖，largest 表示最大单块。单位为字节，gzip 按文件分别压缩后加总。统计不含 CSS、图片、后续按需下载的 JS 和网络延迟。
- 开发联调时从对应的应用目录执行 `npm run dev`，使用各自 Vite 代理与本地环境配置。浏览器测试固定使用同源 API 和本机 /ws/，不会生成或覆盖 .env 或 dist。

新增 Element Plus 组件时，在对应应用的 src/main.js 中导入并注册，或在页面内局部导入。新增接口时，在后端仓库使用 `python -B -X utf8 easymall-java/scripts/check-api.py <本仓库路径>` 检查路径映射。
