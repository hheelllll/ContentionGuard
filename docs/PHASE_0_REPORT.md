# ContentionGuard Phase 0 验收报告

**Phase 0 已完成（COMPLETE）。** 2026 年 11 月 25 日在 Windows 原生环境完成在线验收。Java Server 已正常停止，PostgreSQL 服务继续运行。

## 验收环境

- Windows 11 x64（10.0.26200）、PowerShell 7.6.9、Git 2.52.0.windows.1。
- JetBrains JDK 21.0.9、Maven 3.9.11（Wrapper）。Javalin 6.7.0、HikariCP 6.3.3、pgJDBC 42.7.8、Jackson 2.19.4、JUnit 5.13.4。
- PostgreSQL **16.16**，由 SQL 查得，服务端版本号为 160016。安装目录为 `D:\PostgreSQL\16`，数据目录为 `D:\PostgreSQL\16\data`，Windows 服务为 `postgresql-x64-16`，项目走 `127.0.0.1:5432`。
- 项目以允许登录的普通角色 `contentionguard` 连接同名数据库。该角色持有数据库，超级用户、创建数据库、创建角色、复制与绕过 RLS 权限均为 false，角色成员关系为 0。非系统表和视图为 0。

## 实测结果

| 验收项 | 状态 | 证据 |
|---|---|---|
| A01–A04 服务、认证及配置 | PASS | `check-env.ps1` 退出 0。PostgreSQL 返回 `160016\|127.0.0.1\|5432\|1`。独立 psql 查询确认实际角色、库名，`SELECT 1` 返回 1。 |
| A05–A06 JDBC / HikariCP | PASS | 调用 `/ready` 后，`pg_stat_activity` 记录同库、同角色的 PostgreSQL JDBC 会话。该会话执行 `SELECT 1` 后回到 idle。 |
| A07–A09 HTTP 与独立 CLI | PASS | `start-server.ps1` 退出 0。`GET /health` 返回 HTTP 200、`UP`，`GET /ready` 返回 HTTP 200、`READY`。独立 CLI 的 `health` 和 `ready` 均退出 0。 |
| A10 Maven 构建 | PASS | `build.ps1` 退出 0，父 POM 及 `common`、`client`、`server`、`benchmark`、`verifier`、`integration-tests` 六个模块均为 SUCCESS。 |
| A11 Unit Tests | PASS | `test.ps1` 退出 0，客户端 14 项、服务端 10 项，共 **24/24**。0 失败、0 错误、0 跳过。 |
| A12 Integration Tests | PASS | `test.ps1 -Integration` 退出 0，连接实际本机服务的 **5/5** 项通过。0 失败、0 错误、0 跳过。 |
| A13 Smoke Test | PASS | `smoke.ps1` 退出 0，**5/5**。覆盖 PostgreSQL、两个 HTTP 探测和两个独立 CLI 命令。 |
| A14 Client 依赖隔离 | PASS | Maven Enforcer 和依赖树检查通过，退出 0。运行时依赖树为 `common` 与 Jackson，打包产物中数据库驱动、连接池、Javalin 和 Server 实现条目数为 0。 |
| A15 优雅停机 | PASS | `stop-server.ps1` 退出 0。日志记录 Javalin 停止和 HikariCP `Shutdown completed`，Java Server 退出，项目 JDBC 会话数降为 0。`pg_isready` 仍退出 0。 |
| A16–A18 复现文档、凭据及范围 | PASS | 运行命令已复验。Git 索引中本地配置及运行产物条目为 0，项目密码在 Git 可见文本、Maven XML 报告和本次 Server 日志中均无匹配。原有三份课程 PDF 的 SHA-256 与基线一致。 |

Surefire 报告保存在 `client/target/surefire-reports` 和 `server/target/surefire-reports`，Failsafe 报告保存在 `integration-tests/target/failsafe-reports`。在线验收的 Server 日志位于 `.run/6fedcb7f97154095a709df568562331d/`。

## 问题与文件变更

恢复验收时，项目 `.env` 的密码项为空，先前启动留下了失效的 Server 状态记录。本机交互助手验证现有项目密码并保存到 `.env`，后续 PostgreSQL、服务端和客户端检查均通过。停止脚本清理了失效记录。

| 文件 | 本轮变更 |
|---|---|
| `README.md` | 更新 Phase 0 完成状态与在线验收摘要。 |
| `docs/DEVELOPMENT.md` | 写入适用于所有阶段的开发规范。 |
| `docs/PHASE_0_REPORT.md` | 汇总最终在线验收证据、变更和复现步骤。 |
| `.run/phase0b-install/prepare-database.ps1` | 增加仅验证已有项目角色密码的本机输入方式。 |
| `.env` | 由本机交互助手保存已验证的项目凭据。 |

Git 分支为 `main`，尚无提交。`.env`、`.run/` 和 Maven 构建产物由 Git 忽略。Phase 0 验收无剩余阻塞，业务数据库、选课逻辑、并发调度和 Benchmark Harness 留在后续阶段。

## 本机复现

先准备 PostgreSQL 服务、项目角色和本地 `.env`。下列环境变量只在当前 PowerShell 会话及其子进程生效。[数据库准备说明](../database/README.md)

```powershell

.\scripts\check-env.ps1
.\scripts\build.ps1
.\scripts\test.ps1
.\scripts\start-server.ps1
if ($LASTEXITCODE -ne 0) { throw 'Server startup failed.' }

try {
    .\scripts\start-client.ps1 health
    .\scripts\start-client.ps1 ready
    .\scripts\test.ps1 -Integration
    .\scripts\smoke.ps1
} finally {
    .\scripts\stop-server.ps1
}
```
