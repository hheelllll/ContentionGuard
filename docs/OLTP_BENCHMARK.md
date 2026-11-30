# Phase 6 OLTP 并发基线

## 共享事务

生产 Server 和 OLTP 驱动调用同一套 `SelectionService` 与 Repository。Apply、Approve、Reject 和 Drop 共用业务校验、条件写入和审计 SQL。生产入口固定使用 B1，实验入口只接受与隔离 Schema 匹配的数据源。

| 策略 | 协调与提交 |
|---|---|
| B1 | READ COMMITTED，按 Course → Student → Application 获取资源。Course 和 Student 加锁后重读业务状态，Application 通过条件写入获取行锁。 |
| B2 | READ COMMITTED，先在同一个语句快照中读 Course 和 Student 的版本。校验通过后按相同顺序 CAS，再在同一事务里写入。初步业务拒绝用另一个只读语句复核两个版本。CAS 或复核冲突回滚整笔事务。 |
| B3 | SERIALIZABLE，使用 PostgreSQL SSI。对 `40001`、`40P01` 以及并发 Apply 命中活跃申请唯一索引的情况重新执行事务，覆盖写入和提交阶段。 |
| B4 | 按课程进入 FIFO，多个课程共享虚拟线程执行器。需要用 Application ID 路由时，查询连接在进入队列之前归还。每个请求执行一个独立 B1 事务。 |

变更业务状态后只有 COMMIT 成功才产生成功迁移证据。申请和审批记录同一次数据库窗口校验的时间，减少事务开始、加锁和写入跨越窗口边界带来的审计偏差。B2 的两个版本覆盖申请状态及其课程和学生依赖，适用条件是实验期间业务元数据稳定且所有实验写入走同一种策略。PostgreSQL 的序列化重试从事务起点开始，`READ COMMITTED` 的版本复核针对单条语句快照。[PostgreSQL 16 事务隔离](https://www.postgresql.org/docs/16/transaction-iso.html)

## 正确性门槛与 Pilot

正式计时前使用实际事务入口通过 36 个场景。四种策略各验证末席、冲突时段、学分、重复申请、重复审批、审批与拒绝竞争、申请与退课。额外测试观察到 B2 的 Course CAS、Student CAS 与只读版本复核冲突，失败的第二次 CAS 回滚了已执行的 Course CAS。B3 在 UPDATE 和 COMMIT 分别触发真实 `40001`，测试覆盖完整重试与耗尽。B4 在一个课程持锁时完成了另一课程的独立事务，且同课程入队后的连接池只保留正在执行的连接。窗口边界测试验证了校验在窗口内、写入在窗口关闭后完成时的审批审计。因非法状态提前退出的场景按实际证据把 I5 历史标为 NOT_VERIFIABLE。[正确性结果](../experiments/phase6/results/correctness.csv)

最终 Pilot 在 W1/W2、1/16/64 workers 与 θ 0.0/1.2 下完成 48 轮、19,200 个请求。每轮 400 个请求，四种策略均通过 Verifier。以下为每个策略在 12 轮中的合计，连接列取各轮连接获取 P95 的最大值。

| 策略 | 提交 | 业务拒绝 | OCC 冲突 | SSI 中止 | 重试耗尽 | 连接 P95 峰值 ms | 客户端 JVM CPU s |
|---|---:|---:|---:|---:|---:|---:|---:|
| B1 | 4,156 | 644 | 0 | 0 | 0 | 85.92 | 6.41 |
| B2 | 3,997 | 649 | 1,512 | 0 | 154 | 19.24 | 7.56 |
| B3 | 3,089 | 571 | 0 | 6,964 | 1,140 | 7.82 | 14.14 |
| B4 | 4,153 | 647 | 0 | 0 | 0 | 10.95 | 6.28 |

Pilot 的 W1 无满员业务拒绝。32 个连接槽位足以完成 64 worker 条件，连接获取高点仍低于 10 秒上限。正式实验保留池和重试参数，将每轮样本提升到 1,500，以独立三轮比较吞吐、尾延迟与耗尽成本。[Pilot 实测](../experiments/phase6/results/pilot-summary.csv)

## Phase 7 冻结协议

| 项目 | 固定值 |
|---|---|
| 背景数据与索引 | Phase 4 LARGE，50,000 学生、5,000 课程、500,000 申请，BaseDate 2026-11-25，附加一段活动窗口及各工作负载的可写切片。现有约束索引加 IDX1。 |
| 负载与随机性 | Seed 42。Zipf θ 取 0.0、0.8、1.2。相同条件共用已生成的请求、目标主键与 worker 序列。每个重复块按 `seed + repeat` 打乱条件执行顺序。 |
| 主矩阵 | W1/θ 1.2 取 worker 1、4、8、16、32、64。W1/32 worker 补 θ 0.0、0.8。W2–W4 固定 32 worker、θ 1.2。每组 B1–B4 各跑三轮，共 44 条件、132 轮。额外 CAP 子场景单独计数。 |
| 测量与预热 | 每个正式条件 1,500 个逻辑请求。每次先按同一 worker 分配预热前 160 个请求，再回到正式初始状态。正式计时从共同起跑到最后一个请求完成。每个 worker 等待上一请求完成后发送下一条。 |
| 重置 | 背景与 IDX1 每次入口调用加载一次。预热和正式运行前恢复活动申请及资源版本，清理当轮新增申请，重置申请序列，再对课程、用户和申请执行 VACUUM ANALYZE。 |
| 连接与重试 | HikariCP 32 连接上限，计时前填充，借用超时 10 秒。pgJDBC `prepareThreshold=0`。B2/B3 最多 5 次尝试，指数退避基数 0.25 ms、上限 4 ms，取当前区间上界的一半至上界均匀抖动，归还连接后退避。B4 同时排队及执行上限 128。 |
| 正确性 | `InvariantChecker` 检查全 Schema 的 I1–I6。逐行历史覆盖可写切片，全表 Confirmed、Pending 和申请数另行核对守恒。I5/I6 历史证据按 PASS、FAIL、NOT_VERIFIABLE 分列。 |

W1 对 48 门课采样，每次审批指向不同申请并预留足够容量。CAP 使用一门课、2 个名额与 64 份 Pending 申请。W2 在 256 个学生键上采样，将同一学生的事务散布到不同课程，形成时段与学分竞争。W3 使用不同的预置申请执行 50% 审批和 50% 退课。W4 由 70% 只读、15% 审批、10% 申请和 5% 退课组成。三类读取共用个人申请、课程详情与课程统计业务查询，直接借用相同连接池。拓扑、目标容量余量、申请标识和资源分布均可在原始 CSV 复查。

请求吞吐率以完成的逻辑请求为分子，Goodput 只统计成功提交的写操作。重试放大倍数为物理写尝试除以逻辑写数，读与总体倍数单独记录。P50/P95/P99 对单轮样本使用 nearest rank，每个条件报告三轮统计量的中位数和最小–最大范围。1,500 请求样本的 P99 基于第 1,485 个观测值，成功写等子集使用各自样本量。B4 的排队时间、连接取得时间、写事务时间及客户端锁查询时间单独报告。路由时间包含其连接取得时间，数据库事务时间包含锁查询时间。PostgreSQL 计数来自当前数据库的累计统计，覆盖测量连接之外的活动且受刷新时差影响。[PostgreSQL 16 累计统计](https://www.postgresql.org/docs/16/monitoring-stats.html)

闭环实验反映有限客户端并发下的服务性能。固定外部到达率、跨机器 HTTP 以及长时负载的排队尾延迟需要另外测量。Phase 7 以 B4 作为应用层排队的机制对照。

## 正式结果

2026 年 11 月 26 日在 Windows 11、Ryzen 9 9955HX（32 逻辑核）、约 15.2 GiB 内存、JBR 21.0.9、1 GiB JVM 最大堆和 PostgreSQL 16.16 上运行。PostgreSQL 的 `synchronous_commit`、`fsync` 和 `full_page_writes` 均为 on，`shared_buffers` 为 128 MB。数据加载与建索引用时 10.12 秒。50,000 名学生和 500,000 条背景申请加上活动切片，初始化后有 6,597 门课和 508,044 条申请。申请状态分布为 96,366 Pending、101,727 Confirmed、230,053 Rejected 和 79,898 Dropped。

主矩阵完成 132 轮、198,000 个请求，其中写请求 185,400 个、读请求 12,600 个。四轮有限容量对照另有 256 个请求。主矩阵各轮计时窗口合计 190.88 秒，正式脚本含门槛测试、加载、预热、重置、Verifier 和导出历时约 8 分 40 秒。136 轮均通过 I1–I6 快照、逐行历史、全库守恒及 I5/I6 历史检查。每种负载、并发度和 θ 的工作负载指纹跨策略和重复轮一致。

### 并发扩展与热点

W1 在 32 workers、θ 1.2 下的独立三轮中位数如下，速率单位为每秒，延迟单位为毫秒。

| 策略 | 请求吞吐 | 写入 Goodput | P50 | P95 | P99 | 写尝试放大 |
|---|---:|---:|---:|---:|---:|---:|
| B1 | 1,230.25 | 1,230.25 | 3.32 | 80.37 | 85.00 | 1.00 |
| B2 | 1,465.50 | 1,186.62 | 3.71 | 64.24 | 70.56 | 2.02 |
| B3 | 864.31 | 543.36 | 15.11 | 64.37 | 73.29 | 2.79 |
| B4 | 1,133.54 | 1,133.54 | 3.42 | 85.62 | 90.66 | 1.00 |

B1 从 8 到 64 workers 的吞吐中位数在 1,230–1,246 请求/s 之间，P99 从 19.10 ms 升至 268.70 ms。B2 在 64 workers 的 Goodput 达 1,455.42/s，超过同条件的 B1 1,233.13/s，但 B2 主矩阵累计有 4,240 次重试耗尽。B3 在 64 workers 的请求吞吐达 1,269.34/s，其中写入 Goodput 为 663.54/s。完整三轮范围见[条件比较 CSV](../experiments/phase6/results/strategy-comparison.csv)。

W1 在 θ 0.0、0.8、1.2 时最热门课程分别占 2.87%、15.47%、30.80%，Top-10 分别占 25.80%、56.00%、74.93%。32 workers 下，随着 θ 增加，B1 吞吐中位数从 5,213.18 降到 1,230.25 请求/s，B2 三轮 OCC 冲突数从 1,532 增至 5,393，B3 三轮 `40001` 从 8,751 增至 9,740。SSI 在均匀负载下亦发生大量中止。共享查询读取的谓词和跨行依赖可以扩大冲突足迹，实验使用真实 SQLState 定位阶段，具体的谓词锁粒度属于进一步归因。[PostgreSQL 16 Serializable 隔离](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-SERIALIZABLE)

32 workers 和 θ 1.2 下，B4 的 W1 平均排队时间按运行取中位数为 21.73 ms，数据库尝试平均 2.78 ms，路由平均 0.225 ms，实测全队列峰值 31。B1 的对应数据库尝试平均 22.81 ms，其中客户端观察的锁查询平均 20.17 ms。B4 的锁查询平均为 0.30 ms。应用层 FIFO 将等待移到连接池外，同一热点课程仍限制提交速度。

### 负载差异

下表固定 32 workers、θ 1.2，各栏为写入 Goodput 中位数（提交/s）。

| 负载 | B1 | B2 | B3 | B4 |
|---|---:|---:|---:|---:|
| W1 热门课审批 | 1,230.25 | 1,186.62 | 543.36 | 1,133.54 |
| W2 跨课程学生热点 | 499.02 | 1,442.03 | 893.38 | 492.07 |
| W3 审批与退课 | 1,719.43 | 1,365.16 | 1,247.86 | 1,512.49 |
| W4 读写混合 | 1,495.81 | 1,096.96 | 510.12 | 1,383.32 |

W2 最热门学生占 27.07%，最热门课只占 0.27%。B4 课程队列无法合并同一学生跨课程的竞争，B1 与 B4 各有 3,075 次业务拒绝。B2 的只读拒绝复核使大量学分或时间冲突在无需版本写入的情况下返回。W3 中审批与退课使用独立目标，四策略分别产生 12、10、5、12 次业务拒绝。W4 的读吞吐分别为 3,490.21、2,991.71、1,779.47、3,227.76/s，读 P99 分别为 6.38、7.34、6.97、6.44 ms。写入 Goodput 与读取速率分开记录。B4 分开记录正式业务读事务和按 Application ID 路由的自动提交查询，后者计入延迟及路由开销。主矩阵 B4 有 45,900 次路由查询，按逐请求记录可复查。CAP 每种策略均提交 2 笔、返回 62 个 `COURSE_FULL`，技术失败为 0。

### 中止与重试成本

以下仅统计 132 轮主矩阵。每种策略收到 46,350 个写请求。

| 策略 | 写提交 | 业务拒绝 | 物理写事务 | OCC 冲突 | SSI 中止 | 重试 | 耗尽 |
|---|---:|---:|---:|---:|---:|---:|---:|
| B1 | 43,263 | 3,087 | 46,350 | 0 | 0 | 0 | 0 |
| B2 | 39,021 | 3,089 | 73,137 | 31,027 | 0 | 26,787 | 4,240 |
| B3 | 33,357 | 2,998 | 98,622 | 0 | 62,267 | 52,272 | 9,995 |
| B4 | 43,263 | 3,087 | 46,350 | 0 | 0 | 0 | 0 |

B2 的 OCC 冲突分布为 Course CAS 30,587、Student CAS 386、只读复核 54。成功写入同时更新两行版本，冲突重试会重复业务读取。B3 的 `40001` 为 UPDATE 35,529、COMMIT 5,278、其他阶段 21,460。B2、B3 的客户端退避累计分别为 239.41、472.83 秒，各请求的退避可以重叠。所有正式及容量轮的 `40P01`、队列满和意外错误均为 0。结果支持在 Phase 7 同时保留 B1 主对照和 B4 机制对照，避免把排队转移和提交机制带来的差异混在一起。

## 图表与原始记录

| 测量 | SVG |
|---|---|
| 随并发数变化的吞吐 | [Request throughput](../experiments/phase6/charts/1-request_tps.svg) |
| 随并发数变化的写入提交量 | [Write goodput](../experiments/phase6/charts/2-write_goodput.svg) |
| 随并发数变化的请求尾延迟 | [P99 latency](../experiments/phase6/charts/3-all_p99_ms.svg) |
| 重试请求占比 | [Zipf θ 与重试](../experiments/phase6/charts/4-theta-retry-rate.svg) |
| W1–W4 吞吐和 Goodput | [负载对比](../experiments/phase6/charts/5-workload-sensitivity.svg) |
| B4 应用排队与数据库耗时 | [B4 时间分解](../experiments/phase6/charts/6-b4-queue-vs-database.svg) |
| 业务拒绝与技术失败 | [终态分布](../experiments/phase6/charts/7-rejection-and-failure.svg) |

正式记录见 [逐轮汇总](../experiments/phase6/results/benchmark-summary.csv)、[条件中位数与范围](../experiments/phase6/results/strategy-comparison.csv)、[Verifier](../experiments/phase6/results/invariant-results.csv)、[负载分布](../experiments/phase6/results/workload-summary.csv)、[数据集](../experiments/phase6/results/dataset.csv)和[环境](../experiments/phase6/results/environment.csv)。

## 回归验收

| 检查 | 结果 | 退出码 |
|---|---|---:|
| Maven 构建 | 六个模块全部通过 | 0 |
| 单元测试 | 35/35，含四个新增用例 | 0 |
| Phase 5 Verifier | 对抗矩阵 70/70，独立 Server 的 A5 HTTP 验证通过 | 0 |
| 集成测试 | 53/53，含一个复跑 36 个正确性场景及小规模矩阵的新增测试 | 0 |
| Smoke 及 Server 生命周期 | 5/5，Server 正常启动和优雅停止 | 0 |
| 官方案例 | Example 26/26，Test Set 13/13 | 0 |
| Demo 恢复 | 开放窗口，A501 保持 Pending | 0 |

客户端依赖 Enforcer 和 exec JAR 包检查通过。新增事务协议与队列位于 `server`，驱动、生成器、度量、SVG 和正确性门槛位于 `benchmark`。现有 `verifier` 夹具和快照检查为隔离实验复用。共享 SQL 改动集中于申请时间绑定。入口为 `scripts/run-oltp-benchmark.ps1`，归档的 CSV 与 SVG 位于 `experiments/phase6`。

## 复现

使用 Java 21、PowerShell 和本机 PostgreSQL 16，保持已有的 `.env`。正式测量期间空出项目 Server 和其他实验负载。按 [Quick Start](../README.md#quick-start-for-tas) 配置本机 JDK 和 psql。

```powershell
.\scripts\stop-server.ps1
.\scripts\build.ps1
.\scripts\test.ps1
.\scripts\run-verifier.ps1 -Repeats 5
.\scripts\run-oltp-benchmark.ps1 -Mode Pilot
.\scripts\run-oltp-benchmark.ps1 -Mode Full -Repeats 3 -Seed 42
.\scripts\run-oltp-benchmark.ps1 -Strategy B2 -Workload W1 -Workers 32 -Theta 1.2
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

运行目录为 `experiments/phase6/results/raw/<run_id>/`。默认清理当次 Schema，`-KeepData` 保留末轮实验状态。每次运行生成独立目录，已完成的轮次在失败时仍可检查。逐请求与逐事务尝试记录按 Run ID、Request ID 和 Attempt ID 关联，测量结束后写入压缩 CSV。版本复核、真实 SQLState、回退时间、窗口见证和提交状态均可追溯。环境 CSV 同时记录基线 commit 与实验源文件 SHA-256。已归档的 Full 运行目录为 `experiments/phase6/results/raw/20261126-095305-full-63c9893e/`，Pilot 为 `experiments/phase6/results/raw/20261126-095020-pilot-c1fbb6ca/`。Full 含 198,256 条请求、277,377 条事务尝试和 816 条不变量检查记录。
