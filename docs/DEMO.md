# Course selection walkthrough

本演示使用两个独立 CLI 会话跟踪同一份申请。先按 [快速开始](../README.md#quick-start-for-tas) 配置 JDK、普通数据库角色和本地 `.env`。下面的初始化命令会在指定数据库的 public Schema 重建四张项目表。

```powershell
.\scripts\stop-server.ps1
.\scripts\build.ps1
.\scripts\init-db.ps1 -Seed demo
.\scripts\start-server.ps1
.\scripts\start-client.ps1 ready
```

在两个新终端进入项目根目录，各启动一个客户端。

```powershell
.\scripts\start-client.ps1 shell
```

## 跟踪一份申请

1. 学生终端使用 `login zhen001`，在提示符输入 Demo 密码 `Zhen12345`。运行 `courses` 查看课程，用 `apply C203` 提交申请并记下 CLI 返回的编号。
2. 管理员终端使用 `login jia001`，在提示符输入 Demo 密码 `Jia12345`。用 `admin applications C203 Pending` 找到该编号，再运行 `admin approve A<number>`，将占位符换成实际编号。
3. 学生运行 `applications Confirmed`，管理员运行 `admin statistics C203`，分别核对个人记录和该课程的汇总。

## 请求与事务

The CLI sends an authenticated `POST /api/admin/applications/{id}/decision` with an APPROVE decision. Javalin verifies the administrator session. Within one READ COMMITTED transaction, the service resolves the application, locks the course, then locks the student. It rereads the application and checks the active window using the database clock, plus capacity, timetable conflicts and credits. A conditional update records the decision while the application is still Pending. The service commits before returning the Confirmed response. [Schema](../database/schema/001_schema.sql) · [事务不变量](INVARIANTS.md)

The timetable query compares confirmed courses in the same period on the same day using half-open time intervals. A new application starts Pending and returns its generated key. Enrollment statistics use a left join with filtered counts, so courses with zero applications still appear. [Timetable SQL](../database/queries/check_time_conflict.sql) · [Application SQL](../database/queries/create_application.sql) · [Statistics SQL](../database/queries/enrollment_statistics.sql)

## 清理与自动化验证

在两个客户端分别输入 `exit`，回到服务端终端执行以下命令。需要重复手工操作时，可在项目专库上重新加载 Demo 种子。

```powershell
.\scripts\stop-server.ps1
.\scripts\test-official.ps1 -Suite Demo
```

Phase 3 的自动化彩排在 Windows、Java 21 和 PostgreSQL 16.16 上完成，Demo 13/13 通过。CLI 请求累计 0.716 秒，含数据库断言的流程耗时 1.592 秒，含 JVM 启停与 Schema 清理的 JUnit 用例耗时 5.898 秒。复测可查看 `[OFFICIAL-TIMING]`。
