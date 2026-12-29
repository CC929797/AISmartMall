# EasyMall 智能商城 · 后端验证

后端工程位于 [easymall-java](easymall-java/)。用户端、管理端及浏览器用例维护在独立的 `easymall-front` 仓库。验收范围与可复现的统计见[步骤 26](easymall-java/docs/verification/26-automation.md)。

## 先跑常规回归

使用 JDK 21、Maven 3.9 和 Python 3.13。设置 JAVA_HOME 并将 mvn、python 加入 PATH。首次下载 Maven 依赖需要网络。Windows 上文件边界用例需要创建目录链接的权限。在本仓库根目录执行

```powershell
python -B -X utf8 easymall-java/scripts/verify.py
```

四个模块执行逻辑、权限、HTTP 协议等测试，再运行评测脚本的 Python 单测。控制台输出本轮 Surefire 计数和 Python 结果。命令返回 0 才通过。缺模块、关键套件没执行、断言失败都返回非零。常规验证使用 test 配置，不要求数据库、模型 Key 或支付账户。[后端 CI](.github/workflows/backend-checks.yml) 运行相同命令。

若已有步骤 0 的本地依赖缓存，可追加 `--offline --maven-repo runtime/phase0/maven-repository`，也可通过 `--maven <mvn.cmd路径>` 指定 Maven。

## 隔离集成测试

需要 Docker Compose、PowerShell 7 和本地镜像 `mysql:8`、`redis:8.2.0`、`local/elasticsearch-analysis-ik:9.2.1`。以下命令使用独立的 baseline 项目，测试会写入合成数据。请勿指向日常库。

首次准备时，从仓库根目录进入后端，按[初始化说明](easymall-java/scripts/README.md)生成本地配置、启动服务并初始化空库。

```powershell
Set-Location easymall-java
./scripts/prepare-baseline-config.ps1
docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml up -d --wait
# 仅首次、确认目标为零表的 easymall_test 时运行
./scripts/initialize-baseline-db.ps1 -PrivateEnvFile ../runtime/phase0/baseline.env
```

初始结构只含基线表。按[迁移记录](easymall-java/db/migration/README.md)及各版本前置检查，按版本顺序补齐缺失迁移至步骤 23 的评价修订号。不要重复执行已应用的 SQL。已有环境可直接在 easymall-java 目录运行下列命令。

```powershell
docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml start --wait
python -B -X utf8 scripts/verify.py --integration
# 可单独复验步骤 24，使用本机模型替身
python -B -X utf8 evals/run.py --smoke --mode mock
```

脚本检查 MySQL 13306、Redis 16379、ES 19200 对应的 Compose 服务健康状态。集成测试包含事务、并发、可靠任务、检索与 MCP 跨进程检查。需要单独启动管理端的 BaselineSmokeIT 见[显式集成烟测](easymall-java/scripts/README.md)。若服务是自己为测试临时启动的，可在同一目录使用 `docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml stop` 停止并保留数据。

## 前后端路径核对

回到仓库根目录，传入含两个前端应用的独立仓库路径。

```powershell
python -B -X utf8 easymall-java/scripts/check-api.py <前端仓库根目录>
```

它核对 Api.js 的可识别声明、直接引用和控制器路径。HTTP 方法、权限、动态参数和响应体另由协议测试及联调验证。
