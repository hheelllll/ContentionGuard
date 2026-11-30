# 并发正确性实证 · Phase 5

在 Windows 原生 PostgreSQL 16.16、Java 21、pgJDBC 42.7.8 上实测。每轮使用独立实验 Schema、原始核心 DDL 和 Phase 4 选定的 IDX1。A1–A4 使用 `verifier` 中的独立 JDBC 事务，A5 通过真实 HTTP 访问独立运行的生产 Server JAR。正式命令共用时 30.87 秒（含 Maven 打包）。[IDX1](../database/indexes/create_group_a.sql)

## A1–A4 · JDBC 对照

A1 每轮从 2 个名额中的 1 个已确认开始。A2 用同一学生的两门重叠课程。A3 从 15 学分开始审批两门不重叠的 3 学分课程。B0 使用 READ COMMITTED，B0-SI 使用 REPEATABLE READ，B3-SSI 使用 SERIALIZABLE。这三组在审批检查完成后用屏障交错，再更新不同的申请行。B1 用 READ COMMITTED，在事务开始前同时放行，按 Course → Student 获取行锁，锁齐后重新做业务校验。

每种适用组合从干净初始态运行五次。表中计数为五轮合计。

| 场景 | 协议 | 符合预期 | 提交 | 业务拒绝 | `40001` UPDATE / COMMIT | `40P01` | I1 / I2 / I3 / I4 / I5 / I6 |
|---|---|---:|---:|---|---:|---:|---|
| A1 | B0 | 5/5 | 10 | 0 | 0 / 0 | 0 | 5 / 0 / 0 / 0 / 0 / 0 |
| A1 | B0-SI | 5/5 | 10 | 0 | 0 / 0 | 0 | 5 / 0 / 0 / 0 / 0 / 0 |
| A1 | B1 | 5/5 | 5 | 5 `COURSE_FULL` | 0 / 0 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |
| A1 | B3-SSI | 5/5 | 5 | 0 | 1 / 4 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |
| A2 | B0 | 5/5 | 10 | 0 | 0 / 0 | 0 | 0 / 5 / 0 / 0 / 0 / 0 |
| A2 | B0-SI | 5/5 | 10 | 0 | 0 / 0 | 0 | 0 / 5 / 0 / 0 / 0 / 0 |
| A2 | B1 | 5/5 | 5 | 5 `TIME_CONFLICT` | 0 / 0 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |
| A2 | B3-SSI | 5/5 | 5 | 0 | 2 / 3 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |
| A3 | B0 | 5/5 | 10 | 0 | 0 / 0 | 0 | 0 / 0 / 5 / 0 / 0 / 0 |
| A3 | B0-SI | 5/5 | 10 | 0 | 0 / 0 | 0 | 0 / 0 / 5 / 0 / 0 / 0 |
| A3 | B1 | 5/5 | 5 | 5 `CREDIT_LIMIT_EXCEEDED` | 0 / 0 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |
| A3 | B3-SSI | 5/5 | 5 | 0 | 1 / 4 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |
| A4 | 逆序加锁 | 5/5 | 5 | 0 | 0 / 0 | 5 | 0 / 0 / 0 / 0 / 0 / 0 |
| A4 | B1 | 5/5 | 10 | 0 | 0 / 0 | 0 | 0 / 0 / 0 / 0 / 0 / 0 |

A1 无保护组每轮为 **3/2** 人，受保护组为 **2/2**。A2 无保护组每轮确认两门重叠课程，受保护组只确认一门。A3 无保护组每轮达到 **21** 学分，受保护组为 **18**。A4 只对照两种锁序，事务执行加锁和提交，原 Pending 申请保持原状。逆序组的五个死锁中，四个发生在等待学生锁时，一个发生在等待课程锁时。[逐轮快照和样本键](../experiments/phase5/results/adversarial-runs.csv) · [逐事务 SQLState 与阶段](../experiments/phase5/results/adversarial-operations.csv)

70/70 轮符合预期。历史守恒与逐行效果在 70 轮均为 PASS。A1–A3 共 60 轮具有窗口校验时刻和已提交行迁移证据，I5/I6 History 均为 PASS。30 次无保护复现仍各有一项 Snapshot FAIL。A4 没有申请迁移，历史窗口与状态迁移列为 `NOT_VERIFIABLE`。[矩阵汇总](../experiments/phase5/results/adversarial-summary.csv)

### 隔离级别与锁序

PostgreSQL Repeatable Read 是快照隔离。事务使用固定快照，两个事务争写同一行时，后写事务如果发现先写者已提交改动，会因并发更新失败。因此经典的同一行 Lost Update 能被阻止。A1–A3 的两个事务分别写不同申请行，冲突条件来自课程人数、重叠时段或学分总和。两笔事务均从提交前的视图读到业务检查通过，避开了同一行写冲突。READ COMMITTED 每条语句取新快照，但交错保证两方的读都发生在写入之前。[PostgreSQL 事务隔离](https://www.postgresql.org/docs/16/transaction-iso.html)

SSI 在快照隔离上用 `SIReadLock` 跟踪谓词读，记录一笔事务先读、另一笔并发事务后写所形成的 rw-antidependency。谓词读锁允许写入继续，危险依赖组合会使事务以 `40001` 失败。本次 15 次真实中止分布在 UPDATE 4 次和 COMMIT 11 次。每笔只观察首次尝试。B1 让冲突事务在课程或学生行上竞争互斥锁，后取得锁的事务用 READ COMMITTED 的新快照发现业务冲突。A4 的逆序持锁制造循环等待，统一锁序消除了该资源对上的循环。[PostgreSQL SSI](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-SERIALIZABLE) · [PostgreSQL 显式加锁](https://www.postgresql.org/docs/16/explicit-locking.html)

## A5 · 独立生产 Server 的 HTTP 脉冲

通过已有的 `DB_SCHEMA` 配置启动 Server JVM，正式运行 PID 14288、环回端口 49211、连接池上限 24。40 个 Java 21 虚拟线程从同一启动闸门发送 HTTP 请求。`/ready` 检查通过，收完响应后 Server 正常关闭，日志记录连接池释放。

| 场景 | 请求 | 提交 | 业务拒绝 | 数据库终态 |
|---|---:|---:|---|---|
| 争抢剩余两个名额 | 20 | 2 | 18 `COURSE_FULL` | 3/3 人 |
| 同一学生审批重叠课程 | 5 | 1 | 4 `TIME_CONFLICT` | 确认 1 门 |
| 同一学生审批不重叠课程 | 5 | 1 | 4 `CREDIT_LIMIT_EXCEEDED` | 确认 18 学分 |
| 同一学生重复提交 | 10 | 1 | 9 `DUPLICATE_APPLICATION` | 1 条活跃申请 |
| 合计 | 40 | 5 | 35 | 4 个 HTTP 200、1 个 HTTP 201、35 个 HTTP 409 |

I1–I6 的 Snapshot 违规数均为 0。HTTP 500 为 0，Server 日志中的 `SQLSTATE 40P01` 为 0，同一数据库 `pg_stat_database.deadlocks` 在脉冲前后增量为 0。日志检查保留异常类型，数据库计数作为辅助核对。[HTTP 汇总](../experiments/phase5/results/http-b1-verification.csv) · [40 条原始 HTTP 响应](../experiments/phase5/results/http-b1-operations.csv)

历史守恒与逐行效果均为 PASS。Confirmed 从 **3 → 7**（4 笔批准、0 笔退课），Pending 从 **30 → 27**（1 笔申请、4 笔批准、0 笔拒绝迁移）。`HistoryVerifier` 按申请 ID 检查状态与可见持久化字段。失败的请求本身无已提交迁移，同一 ID 上的有效成功请求仍可改变该行。客户端可以看到提交结果和 HTTP 序列化后的行，生产事务内部窗口校验时间、当时的激活标志和加锁后行的前状态缺少证据。因此 A5 的 I5/I6 History 为 `NOT_VERIFIABLE`。该结果提供快照和可见历史的一致性检查，串行等价性超出此次观测范围。

## 反向测试与复现

使用单条 SQL 读取 I1–I6 的同一一致性快照。I5 检查已存时间戳的半开区间。I6 检查学生角色和审批人角色，以及状态、字段完整性和先后顺序。正向 fixture 覆盖接壤时间和跨窗口隔离。对 canonical Schema 实际重复写入，PostgreSQL 返回 `23505`，约束为 `uq_active_student_course`。另建只用于探测器的负向 fixture，测得 I1–I6 违规数为 **1 / 1 / 1 / 1 / 2 / 12**，I6 样本按稳定顺序截取 10 条。A5 的重复申请允许在实际唯一索引冲突前由业务校验拒绝。

六模块构建、31/31 单测、52/52 集成测试、39/39 官方案例和 5/5 Smoke 均通过，相关命令退出码为 0。新增 7 项纯历史单测和 3 项在线集成测试。

在项目根目录使用已配置本地凭据的 `.env`。运行结果写入该次 `experiments/phase5/results/raw/<run_id>/`。`-KeepData` 保留各 CSV 所列的所有隔离 Schema，实测一轮保留 15 个。默认释放进程及实验 Schema。可打开正式运行的 `20261125T145927Z-6569902323334890792/server/server.log` 核对独立 Server 日志。

```powershell
.\scripts\build.ps1
.\scripts\test.ps1
.\scripts\run-verifier.ps1 -Repeats 5
.\scripts\start-server.ps1
try {
    .\scripts\test.ps1 -Integration
    .\scripts\smoke.ps1
} finally {
    .\scripts\stop-server.ps1
}
.\scripts\test-official.ps1 -Suite All
.\scripts\init-db.ps1 -Seed demo
```

## Demo Reflection

- “Across the two unprotected isolation levels, all 30 approval races committed both transactions and broke a business rule. A repeatable snapshot still allowed writes to different rows.”
- “Ordered locks preserved all six snapshot checks in 15 approval races. Serializable isolation did so in another 15 races by aborting one transaction per race with SQLSTATE 40001.”
- “Reverse lock order caused five deadlocks in five trials. Using one order produced none. In the real server’s 40-request burst, four approvals and one application reconciled with the database.”
