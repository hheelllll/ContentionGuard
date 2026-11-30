[English](README.md) | **简体中文**

# ContentionGuard

*面向高并发 OLTP 工作负载的竞争感知事务调度与正确性验证*

![Java 21](https://img.shields.io/badge/Java-21-365e7c) ![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-336791) ![Maven 3.9.11](https://img.shields.io/badge/Maven-3.9.11-84405d) ![JUnit 5](https://img.shields.io/badge/JUnit-5-39754c)

## 项目概览

二十份审批同时争抢最后两个名额时，锁定课程可以防止超容。当同一学生的两门课时间重叠、两份申请同时进入审批时，两个事务锁定的是不同课程，还需要协调对这名学生课表的访问。ContentionGuard 用大学选课研究这两类竞争对正确性与吞吐量的影响。

学生和管理员分别通过独立的 Java CLI 会话提交和审批申请。基准驱动与 HTTP 服务端调用同一套业务服务，对比四种并发控制与调度基线，以及两种按课程组织的微批调度器。每轮实验都记录客户端观察到的结果，并与 PostgreSQL 中实际提交的状态核对。

## 主要结果

| 测量项目 | 实测结果 |
|---|---|
| 业务与验收 | 14 个业务 REST 接口。官方 39 个案例全部通过，其中 Example Set 26 个、Test Set 13 个。 |
| 源码包复现 | `phase-8.1-complete` 基线通过 39/39 个单元测试、54/54 个集成测试和 5/5 项冒烟检查。 |
| 查询负载 | LARGE 数据集含 500,000 条背景申请。六类查询在三种规模和四组索引配置下展开为 156 个参数条件，采集了 1,680 份实测执行计划，其中主测量 1,560 份、追加测量 120 份。 |
| 高选择性索引查询 | LARGE 下，Q2 查询申请记录较多的学生时获得 **128.4×** 加速。IDX0 和 IDX1 均返回相同的 150 行，执行时间中位数分别为 93.347 和 0.727 ms。 |
| 并发对抗验证 | 70 轮确定性数据库实验均观察到预期结果，包括无保护事务协议下预期出现的异常。 |
| OLTP 实验 | Phase 6 主矩阵执行 198,000 个请求，Phase 7 主矩阵执行 297,000 个。Phase 7 共 **216/216** 轮通过正确性验证，涵盖 198 轮主实验、12 轮热点迁移和 6 轮容量对照。 |

**热门课程审批 W1，32 个 worker，Zipf θ = 1.2。** 按每种策略三个独立轮次的中位数比较，P1-Fixed 的有效写吞吐量比 B4 高 **20.81%**，比 B1 高 **10.70%**。相对 B4，全请求 P99 降低 **16.49%**，物理写事务尝试次数减少 **29.60%**。这三种策略每轮都成功提交了全部 1,500 个请求。[逐轮结果](experiments/phase7/results/benchmark-summary.csv) · [分条件查询测量](experiments/phase4/results/query-summary.csv)

## 系统架构

```mermaid
flowchart LR
    cli["Student / Admin CLI"] -->|HTTP / JSON| http["Javalin server · B1"]
    http --> service["SelectionService"]
    driver["Benchmark driver"] --> service
    service --> tx["Transaction execution"]
    tx -->|JDBC / HikariCP| db[(PostgreSQL)]
    db -->|snapshot| verifier["Verifier"]
    driver -->|operation history| verifier
```

| Maven 模块 | 职责 |
|---|---|
| `common` | 共享请求与响应 record，以及角色、审批决定和申请状态枚举。 |
| `client` | 独立 CLI JVM，通过 JDK HttpClient 访问服务端，依赖中没有数据库驱动。 |
| `server` | 提供 Javalin 路由、认证、业务规则、事务执行和 JDBC 数据访问。生产 HTTP 入口使用 B1。 |
| `benchmark` | 生成数据与请求序列，执行查询实验，通过 B1–B4、P1-Fixed 和 P1-Adaptive 调用同一套写入服务。 |
| `verifier` | 通过 JDBC 独立核对数据库快照与操作历史，无需依赖服务端内部实现。 |
| `integration-tests` | 在真实 PostgreSQL Schema 上验证服务端和 CLI 进程、官方业务流程及实验策略的正确性。 |

## 数据库设计与正确性

四张 BCNF 关系表分别保存用户身份（`users`）、选课窗口（`registration_periods`）、开设课程（`courses`）和申请历史（`course_applications`）。主键、外键及行级 `CHECK` 约束保证局部规则，部分唯一索引约束活跃的学生–课程组合。已确认人数和学分从申请记录计算。[数据库定义](database/schema/001_schema.sql) · [不变量定义](docs/INVARIANTS.md)

| 规则 | 条件 |
|---|---|
| I1 · 容量 | 每门课的已确认人数不超过容量。Pending 申请不占座。 |
| I2 · 课表 | 同一学生在同一窗口、同一天的已确认课程时间不能重叠。前一门下课时后一门开始是合法的。 |
| I3 · 学分 | 学生在每个窗口的已确认学分总和不超过个人上限。 |
| I4 · 活跃申请唯一 | 一个学生对一门课至多有一条 Pending 或 Confirmed 记录。 |
| I5 · 选课窗口 | 申请、批准、拒绝和退课均要求窗口已激活，且满足 `start_at ≤ validation_time < end_at`。 |
| I6 · 状态与审计 | 新申请从 Pending 开始。管理员可批准或拒绝，所属学生可退掉 Confirmed 课程。重新申请会生成新记录，原审批记录保留。 |

B1 按 **Course → Student → Application** 的顺序锁定资源，同类资源按主键升序加锁，锁齐后重读业务状态。`InvariantChecker` 检查最终快照中的数据、已保存的时间戳和审批字段。`HistoryVerifier` 将逐条申请的状态迁移、全库计数与上报的提交结果核对。执行路径无法提供内部窗口校验时刻或迁移证据时，对应历史检查标记为 `NOT_VERIFIABLE`。

## 并发控制策略

| 策略 | 机制 |
|---|---|
| B1 | 在 READ COMMITTED 下按确定性顺序加悲观锁。 |
| B2 | 基于版本的乐观并发控制。对课程和学生执行版本比较并更新，冲突后有限重试。 |
| B3 | PostgreSQL 可串行化快照隔离（SSI），按完整事务有限重试。 |
| B4 | 按课程进行静态 FIFO 调度，每个写请求仍使用独立的 B1 事务。 |
| P1-Fixed | 固定批次上限，同一课程已排队的多个写请求共享一个事务。 |
| P1-Adaptive | 感知竞争的自适应微批，各课程根据近期队列深度调整批次上限。 |

Phase 5 还使用无保护的 B0（READ COMMITTED）和 B0-SI（REPEATABLE READ）复现并发异常。正式性能实验比较表中的六种策略。[并发验证](docs/CONCURRENCY_VERIFICATION.md)

## 微批事务调度器

当多份同课程审批已经在排队时，B4 仍需为每份审批开启并提交一次事务。P1 从同一 FIFO 取出一批请求，放入一个 READ COMMITTED 事务执行。每门课同时运行一个批次，不同课程可并行。读请求沿用原有读取路径，写请求排队时不占用数据库连接。

1. 先锁课程，再将涉及的学生去重，按 ID 升序加锁。锁齐后重新读取申请。
2. 按 FIFO 顺序用共享业务 SQL 逐请求执行。每个请求独立读取数据库时钟检查窗口，每份审批都能看到同批前序请求已经占用或释放的座位。
3. 物理事务结果确定后再向各请求返回结果。即使部分请求被业务规则拒绝，其余合法写入也能一起提交。若全批均为业务拒绝，则回滚事务。意外 SQL 错误也会导致整批回滚，提交应答丢失则记录为 `UNKNOWN_COMMIT_OUTCOME`。

**P1-Fixed** 每批最多取 **8** 个待处理请求。**P1-Adaptive** 使用 **CAUTIOUS** 策略，可选上限为 **1 / 2 / 4 / 8**，以队列深度的指数加权移动平均（EWMA）和迟滞阈值决定等级。两种策略的额外聚合等待均为 **0 ms**。下图展示各负载执行相同逻辑请求所需的物理写事务尝试次数。[调度策略与伪代码](docs/MICRO_BATCH_SCHEDULER.md)

![32 个 worker 下 W1–W4 各负载每轮的物理写事务尝试次数](experiments/phase7/charts/05-physical-transactions.svg)

## 实验评估

主实验使用闭环 worker、相同的请求序列、LARGE 背景数据、IDX1 和 32 个连接的连接池。下表每轮 W1 从相同初态执行 1,500 个请求，再验证最终状态。每个数值均取三个独立轮次的中位数。有效写吞吐量按每秒提交的逻辑写请求计算。P99 覆盖所有逻辑请求从进入到获得最终结果的延迟，包括排队与重试。[各条件中位数及范围](experiments/phase7/results/strategy-comparison.csv) · [正确性验证结果](experiments/phase7/results/invariant-results.csv)

**W1 · 32 个 worker · Zipf θ = 1.2**

| 策略 | 有效写吞吐量（次/秒） | P99（ms） | 成功写入数 | 物理写事务尝试数 |
|---|---:|---:|---:|---:|
| B1 | 1,084.77 | 94.02 | 1,500 | 1,500 |
| B2 | 1,239.51 | 58.15 | 1,158 | 3,312 |
| B3 | 578.58 | 60.38 | 847 | 4,614 |
| B4 | 993.93 | 103.62 | 1,500 | 1,500 |
| P1-Fixed | 1,200.80 | 86.53 | 1,500 | 1,056 |
| P1-Adaptive | 1,191.81 | 87.54 | 1,500 | 1,064 |

这一条件下 B2 的有效写吞吐中位数最高。它用 3,312 次物理尝试完成了 1,500 个写请求中的 1,158 个。B2 和 B3 在这种竞争下均可能耗尽重试次数。W2 的热点是跨多门课的同一学生，P1 的实际批次大小全部为 1。W5 的三次重复中，Adaptive 都在新热点课程的第三次派发时将其划为 HOT。Fixed 与 Adaptive 的有效写吞吐范围有重叠。

![随闭环 worker 数量变化的 W1 每秒成功写入数](experiments/phase7/charts/01-concurrency-goodput.svg)

<details>
<summary>请求 P99、查询加速比与热点迁移</summary>

![W1 在不同 worker 数量下的全请求 P99 延迟](experiments/phase7/charts/02-concurrency-p99.svg)

![LARGE 下各参数场景与索引配置相对 IDX0 的查询加速比](experiments/phase4/results/charts/speedup.svg)

![W5 从均匀阶段到两次热点阶段的有效写吞吐量与平均批次大小](experiments/phase7/charts/08-dynamic-hotspot.svg)

</details>

<a name="quick-start-for-tas"></a>

## 快速开始

源码已在 **Windows 11 x64**、完整 **JDK 21**、原生 **PostgreSQL 16.16** 上验证，覆盖 Windows PowerShell 5.1 与 PowerShell 7。项目自带的 Wrapper 固定 Maven 3.9.11。首次构建需要连接 Maven Central 或使用已有的依赖缓存。[洁净复现验收记录](docs/REPRODUCIBILITY.md)

**1. 选择本机工具。** 在项目根目录打开 PowerShell。若已正确配置 Java 21 和 `psql`，从版本检查开始。

```powershell
$env:JAVA_HOME = Read-Host 'Full path to JDK 21'
$pgBin = Read-Host 'Full path to the PostgreSQL 16 bin directory'
$env:Path = "$env:JAVA_HOME\bin;$pgBin;$env:Path"
java --version
javac --version
psql --version
```

**2. 创建项目数据库。** 在新实例上，以获授权的数据库管理员身份连接一次，按实际情况将 5432 改为监听端口。在 psql 提示符中执行以下 SQL 和命令。应用使用普通数据库所有者账号。[已有数据库与所有权检查](database/README.md)

```powershell
psql -X -h 127.0.0.1 -p 5432 -U postgres -d postgres -W
```

```text
CREATE ROLE contentionguard LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE;
\password contentionguard
CREATE DATABASE contentionguard OWNER contentionguard;
\q
```

**3. 配置并启动。** 在本机 `.env` 中填写普通项目角色的数据库密码，核对数据库的地址、端口、名称和用户。保持 `SERVER_PORT` 和 `CLIENT_BASE_URL` 一致。脚本显式加载此文件，同名进程环境变量优先。

```powershell
if (!(Test-Path -LiteralPath .env)) { Copy-Item .env.example .env }
notepad .env
```

保存文件后执行下一组命令。**Demo 初始化会替换配置所指向数据库的 public Schema 中四张项目表及其数据。** 请选用项目专库。

```powershell
.\scripts\check-env.ps1
.\scripts\build.ps1
.\scripts\init-db.ps1 -Seed demo
.\scripts\start-server.ps1
.\scripts\start-client.ps1 ready
```

**4. 启动两个客户端。** 在项目根目录另开两个 PowerShell 终端，选择相同 JDK，在每个终端分别执行一次启动命令。

```powershell
.\scripts\start-client.ps1 shell
```

| 会话 | CLI 登录命令 | Demo 测试密码 | 操作示例 |
|---|---|---|---|
| 学生 | `login zhen001` | `Zhen12345` | `apply C203` |
| 管理员 | `login jia001` | `Jia12345` | `admin applications C203 Pending`，再执行 `admin approve A<number>` |

密码在 CLI 提示符中输入。将 `A<number>` 替换为学生终端实际返回的申请编号。两个客户端分别输入 `exit` 退出，回到第一个终端停止服务端。[Demo 操作说明](docs/DEMO.md)

```powershell
.\scripts\stop-server.ps1
```

<a name="advanced-experiments"></a>

## 实验复现

**业务验收。** 构建完成且项目 Server 已停止时，从根目录执行以下命令。集成测试与冒烟测试需要 Server 运行。官方验收脚本会构建自己的可执行文件并启动隔离的 Server 和 Client JVM。

```powershell
.\scripts\test.ps1
.\scripts\start-server.ps1
try {
    .\scripts\test.ps1 -Integration
    if ($LASTEXITCODE) { throw 'Integration tests failed' }
    .\scripts\smoke.ps1
    if ($LASTEXITCODE) { throw 'Smoke test failed' }
} finally {
    .\scripts\stop-server.ps1
}
.\scripts\test-official.ps1 -Suite All
```

**小规模实验。** 停止项目 Server 后，下面四个独立入口可分别验证查询计划、并发验证器、B1 和 P1-Adaptive。各入口均创建独立实验 Schema。

```powershell
.\scripts\run-query-benchmark.ps1 -Scale Small -Seed 42
.\scripts\run-verifier.ps1 -Repeats 1
.\scripts\run-oltp-benchmark.ps1 -Mode Single -Strategy B1 -Workload W1 -Workers 4 -Scale Small -Requests 80
.\scripts\run-oltp-benchmark.ps1 -Mode Single -Strategy P1-Adaptive -Workload W1 -Workers 4 -Scale Small -Requests 80
```

<details>
<summary>Phase 4–7 的完整实验命令</summary>

分别执行以下命令，可复现完整查询矩阵、并发对抗实验、OLTP 基线、六策略主实验、热点迁移与容量对照。脚本会输出本次运行的新结果目录。正式工作负载使用种子 42。

```powershell
.\scripts\run-query-benchmark.ps1 -Scale All -Seed 42
.\scripts\run-verifier.ps1 -Repeats 5
.\scripts\run-oltp-benchmark.ps1 -Mode Full -Repeats 3 -Seed 42
.\scripts\run-oltp-benchmark.ps1 -Mode Phase7 -Repeats 3 -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
.\scripts\run-oltp-benchmark.ps1 -Mode DynamicHotspot -Repeats 3 -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
.\scripts\run-oltp-benchmark.ps1 -Mode Capacity -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
```

</details>

## 仓库结构

```text
ContentionGuard/
├── common/
├── client/
├── server/
├── benchmark/
├── verifier/
├── integration-tests/
├── database/        (schema, seeds, queries, indexes)
├── experiments/     (phase4, phase5, phase6, phase7)
├── scripts/
├── docs/
├── .mvn/wrapper/
├── .env.example
├── mvnw / mvnw.cmd
├── README.md
├── README.zh-CN.md
└── pom.xml
```

## 技术文档

| 文档 | 内容 |
|---|---|
| [系统设计](docs/DESIGN.md) | API 契约、规范化与状态迁移 |
| [业务不变量](docs/INVARIANTS.md) | I1–I6、约束方式和验证范围 |
| [查询分析](docs/QUERY_ANALYSIS.md) | 索引配置、执行计划与查询选择性 |
| [并发验证](docs/CONCURRENCY_VERIFICATION.md) | 确定性事务交错和实际 SQLState |
| [OLTP 基准](docs/OLTP_BENCHMARK.md) | 工作负载生成、重试成本与冻结的实验协议 |
| [微批事务评估](docs/MICRO_BATCH_SCHEDULER.md) | 调度策略、原子性、消融与热点迁移 |
| [可复现性](docs/REPRODUCIBILITY.md) | 实测环境、打包与洁净复现结果 |

## 局限性

实验使用单节点 PostgreSQL 和合成闭环负载。每个 worker 收到上一个请求的结果才发出下一个请求，固定外部到达率下的排队延迟仍待测量。多个请求落在同一课程时才有合批机会。学生级热点可能使批次始终只有一个请求，一次技术失败也可能牵连整批写入。

每个条件的三个独立轮次可以用于比较中位数与范围。现有结果尚未显示 Adaptive 持续优于 Fixed。验证器检查具体业务不变量和每轮能够观察到的操作历史。要证明任意执行历史都可串行化，还需要单独论证。

本仓库独立保存项目实现、SQL 测试数据、回归测试和实验结果。原始课程讲义由课程渠道提供。[项目与数据来源](docs/PROJECT_CONTEXT.md)
