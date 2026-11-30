# Phase 7 自适应微批事务调度

## 执行机制

生产 HTTP 仍用 B1。实验入口使用同一 `SelectionService` 和 SQL。P1 复用 B4 的课程 FIFO、有界队列与共享虚拟线程执行器。通过申请 ID 路由时，先归还路由连接，再入队。一个课程同时至多有一个物理事务，其他课程可并行调度。普通读取直接走现有读取入口。

P1 在 READ COMMITTED 中锁定课程，以单条 `ORDER BY user_id ASC FOR UPDATE` 锁定多名去重学生，再确认申请关联。每个请求按 FIFO 重读容量、状态和其他业务条件，能看到同批较早的写入。窗口用每条请求自己的 PostgreSQL `clock_timestamp()` 校验。可预期的拒绝在写入前产生，和同批合法操作一起等到事务结果确定才发布。变更应用通过原状态条件更新取得申请行锁。[PostgreSQL SELECT 加锁语义](https://www.postgresql.org/docs/16/sql-select.html#SQL-FOR-UPDATE-SHARE)

存在有效写入则提交一次，全批为业务拒绝则回滚并返回原业务结果。未预期 SQL 错误终止整个批次。提交应答丢失时记录 `UNKNOWN_COMMIT_OUTCOME`，暂存迁移不进入已确认历史，调用方不发起整批重试。一次技术失败可影响整个批次，这是减少事务次数的代价之一。[PostgreSQL SQLSTATE](https://www.postgresql.org/docs/16/errcodes-appendix.html)

## 正式实验前的参数冻结

两种策略共用执行器、锁序和业务逻辑。P1-Fixed 上限为 **8**。P1-Adaptive 冻结为 **CAUTIOUS**，等级上限为 **1 / 2 / 4 / 8**。两者聚合等待均为 **0 ms**。

```text
depth = 当前待派发 FIFO 长度
if 上次队列已排空:
    EWMA *= 0.5 ^ (空闲时间 / 50 ms)
EWMA += 0.5 * (depth - EWMA)           # 首次直接使用 depth
hot_threshold = 8.00 * (上一等级为 HOT 时取 0.72，否则取 1)
medium_threshold = 3.75 * (上一等级至少为 MEDIUM 时取 0.72，否则取 1)

if depth == 1:                         COLD,   limit=1
else if depth >= 5 and EWMA >= hot_threshold:     HOT,    limit=8
else if depth >= 3 and EWMA >= medium_threshold:  MEDIUM, limit=4
else:                                  LOW,    limit=2

立即派发 min(depth, limit) 个请求
```

固定策略直接用上限 8。自适应策略每门课保留上一等级、EWMA、最近实际批次大小及进入空闲的时间，队头等待用于诊断。已就绪的课程立即派发。队头等待还包括前序批次的完成时间、连接获取和调度，端到端延迟随负载变化。

主实验沿用 [Phase 6 冻结协议](OLTP_BENCHMARK.md#phase-7-冻结协议)。PostgreSQL 16.16、IDX1、LARGE 与活动切片、Seed 42、1,500 正式请求、160 预热请求、32 个池连接、10 秒连接获取超时、全队列上限 128、`prepareThreshold=0`、提交持久性设置以及 B1–B4 的策略配置保持一致。每组跑三个独立重复。请求历史在计时后写入磁盘，逻辑延迟涵盖路由、排队、连接及事务。报告用 nearest rank 计算单轮分位数，并汇总独立轮次的中位数和区间。

## 正确性门槛与 Pilot

真实 PostgreSQL 的 Fixed 门槛通过 14 个用例。两套 Adaptive 候选与 Fixed 一起通过 40 个用例，包含 BatchSize=1 与 B4 的机制对照。用同批末席、重复 Apply、审批与拒绝竞争、先退课后批准、双课程逆序到达的学生集合以及批次执行期间关闭窗口验证业务规则。两个批次内错误分别由真实的 `22012` 和延迟外键 `23503` 触发，已执行写入均回滚。应答丢失用测试 JDBC 代理在真实提交完成后抛出 `08006`，客户端记录不确定，Verifier 按预期拒绝把它认作已确认历史。

Fixed Pilot 用 Seed 43。测完 36 轮，包括 30 个固定批次设置和 6 个 B4 对照。θ 1.2、32 workers 时，上限 8 和 16 的 Goodput 分别为 1,162.2 和 1,164.7/s，P99 分别为 90.42 和 94.76 ms。64 workers 时分别为 1,194.9 和 1,198.1/s，P99 分别为 172.58 和 176.61 ms。选 8 限制批次失败牵连和尾延迟，保留观察到的高竞争吞吐收益。

Adaptive Pilot 用 Seed 44，比较 Fixed 8、BALANCED、CAUTIOUS 共 21 轮。两套阈值共享 0.5 的 EWMA 系数与 50 ms 空闲半衰期。BALANCED 的 MEDIUM/HOT 进入阈值为 2.25/4.5，退出比例 0.65。CAUTIOUS 取 3.75/8.0 和 0.72。在 W1、32 workers、θ 1.2 下，CAUTIOUS 的 Goodput 为 1,235.3/s、P99 为 84.83 ms，BALANCED 为 1,213.8/s、86.62 ms，Fixed 为 1,215.4/s、89.16 ms。均匀 W1 的 CAUTIOUS 派发全为 COLD 或 LOW，热点 W1 有 55 次 HOT。W4 的 Fixed 在这次 Pilot 更快，参数选择重点是热点审批的延迟和低竞争时的批次收敛。两轮 Pilot 均无快照违规及历史差异。

## 主矩阵结果

在与 Phase 6 相同的 Windows 11、Ryzen 9 9955HX、Java 21 和 PostgreSQL 16.16 环境中，实际完成 66 个条件、198 轮和 297,000 个逻辑请求。每条请求计划及初始数据指纹与 Phase 6 冻结输入一致，六种策略均在本阶段重跑。主矩阵计时窗口合计 284.37 秒，含门槛、加载、预热、重置和验证的运行总时长约 12 分 39 秒。全部快照、逐行状态、全库守恒及 I5/I6 历史均通过。

下表为 W1、32 workers、θ 1.2 的独立三轮中位数。延迟单位为 ms，速率单位为请求或提交每秒。

| 策略 | 请求吞吐 | 写 Goodput | P50 / P95 / P99 | 确认写入/轮 | 物理写尝试/轮 | 平均实际批次 |
|---|---:|---:|---:|---:|---:|---:|
| B1 | 1,084.77 | 1,084.77 | 3.67 / 89.90 / 94.02 | 1,500 | 1,500 | 1.00 |
| B2 | 1,608.36 | 1,239.51 | 5.13 / 51.55 / 58.15 | 1,158 | 3,312 | 1.00 |
| B3 | 1,022.84 | 578.58 | 26.68 / 55.99 / 60.38 | 847 | 4,614 | 1.00 |
| B4 | 993.93 | 993.93 | 3.85 / 97.40 / 103.62 | 1,500 | 1,500 | 1.00 |
| P1-Fixed | 1,200.80 | 1,200.80 | 4.16 / 82.12 / 86.53 | 1,500 | 1,056 | 1.42 |
| P1-Adaptive | 1,191.81 | 1,191.81 | 4.18 / 83.14 / 87.54 | 1,500 | 1,064 | 1.41 |

### 消融与成本

- **B1 → B4**。课程队列将每轮平均数据库事务时间的中位数从 25.83 ms 降至 3.16 ms，B4 另有 24.82 ms 的平均入队等待。Goodput 随之从 1,084.77 降到 993.93/s。
- **B4 → P1-Fixed**。三轮各提交 1,500 个逻辑写。物理尝试、显式课程锁和事务连接获取的中位数均由 1,500 降到 1,056，降幅 29.60%。数据库事务平均时间为 4.34 ms，平均排队为 14.40 ms。Goodput 相对 B4 增 20.81%、P99 降 16.49%，相对 B1 增 10.70%、P99 降 7.96%。
- **P1-Fixed → P1-Adaptive**。Adaptive 相对 B4 的物理尝试下降 29.07%，相对 B4 的 Goodput 增 19.91%、P99 降 15.52%，相对 B1 增 9.87%、P99 降 6.89%。本条件 Fixed 的中位数稍快，三轮 Goodput 范围为 1,185.03–1,279.14/s，Adaptive 为 1,171.98–1,291.02/s。两者约 90%–92% 的物理事务是单请求，双方最大实际批次为 8。
- **并发与偏斜**。W1 θ 1.2 下，Adaptive 从 8 到 64 workers，平均实际批次从 1.23 增至 1.47。64 workers 时其 Goodput 为 1,212.47/s，P99 为 170.67 ms，Fixed 分别为 1,189.67/s 和 173.28 ms。W1 均匀负载的 B1 仍最快（4,533.79/s），两种 P1 的均值批次约 1.08，Goodput 在 4,240–4,264/s。θ 0.8 和 1.2 的 P1 收益较清楚。[消融结果](../experiments/phase7/results/ablation.csv) · [三轮中位数与范围](../experiments/phase7/results/strategy-comparison.csv)

32 workers、θ 1.2 下写 Goodput 中位数如下。

| 负载 | B1 | B2 | B3 | B4 | Fixed | Adaptive |
|---|---:|---:|---:|---:|---:|---:|
| W1 | 1,084.77 | 1,239.51 | 578.58 | 993.93 | 1,200.80 | 1,191.81 |
| W2 | 452.95 | 1,347.22 | 867.68 | 440.68 | 414.46 | 446.87 |
| W3 | 1,490.47 | 1,519.62 | 1,342.51 | 1,322.09 | 1,762.96 | 1,663.03 |
| W4 | 1,314.85 | 1,191.46 | 566.04 | 1,237.85 | 1,469.59 | 1,452.44 |

W2 的竞争集中在学生，同课程 P1 批次全部为 1。Fixed 比 B4 慢 5.95%，Adaptive 的 Goodput 略高于 B4，P99 则为 83.22 ms、B4 为 82.16 ms。W2 有一轮 Adaptive 多产生一次正常业务拒绝，其他对照的提交数可在逐轮数据核查。W3 的审批和退课均可共享提交，Fixed 和 Adaptive 的物理尝试中位数分别为 1,082、1,084。W4 的物理尝试由 450 降至 325 和 331，读 P99 分别为 7.04、6.71 ms，B4 为 7.38 ms。

主矩阵每种策略各收 46,350 个写请求。B2 有 36,261 次版本冲突，4,944 个请求耗尽重试。B3 有 75,212 次序列化失败，11,934 个请求耗尽重试。B4、Fixed、Adaptive 的物理写尝试总量分别为 46,350、38,353、38,575，成功逻辑写为 43,263、43,263、43,262。两种 P1 的已确认物理回滚为 3,087 和 3,088，均来自全批正常业务拒绝。主矩阵未观测到批次技术失败、提交不确定、死锁或队列满。物理尝试计数以每个事务的首成员为准，其他成员携带相同物理 ID。事务耗时和显式资源锁各计一次，路由连接另列，写入量用实际确认的逻辑请求衡量。锁计数对应显式 `SELECT FOR UPDATE`，CAS 获取行锁的成本保留在事务时间。

这些结果来自单机、固定并发的闭环负载。不同策略的并发顺序可以改变合规请求的业务结果，基线与批处理都逐轮验证。图中误差线是三个重复的最小值和最大值。WAL 字节数与固定外部到达率下的排队表现需要独立测量。

## W5 热点迁移

W5 对 B1、B4、Fixed、Adaptive 各跑三轮，共 12 轮、54,000 个请求。每轮 32 workers，并在同一调度器内按预生成顺序经过 1,500 个均匀请求、1,500 个向课程 0000 偏斜的请求和 1,500 个向课程 0024 偏斜的请求。新增 Pending 均有不同申请 ID。各策略使用相同阶段边界、初始行和请求。阶段 Goodput 排除边界墙钟间隙，输出另记最后完成到释放之间的墙钟开销及各 worker 的累计等待。12 轮 Verifier 全部通过。

| 策略 | 均匀 Goodput / P99 | 0000 为热点 Goodput / P99 | 0024 为热点 Goodput / P99 |
|---|---:|---:|---:|
| B1 | 4,430.02 / 20.02 | 1,083.00 / 95.18 | 1,118.40 / 91.91 |
| B4 | 4,219.00 / 19.17 | 1,016.10 / 98.37 | 1,028.71 / 99.89 |
| Fixed | 4,316.19 / 18.88 | 1,223.48 / 85.62 | 1,238.56 / 84.35 |
| Adaptive | 4,200.11 / 21.79 | 1,230.33 / 85.70 | 1,228.87 / 86.56 |

Adaptive 的全阶段平均实际批次中位数依次为 1.08、1.40、1.39。P95 依次为 13.79、80.39、82.14 ms。课程 0000 的平均批次在成为热点时达到 7.16，迁移后十个请求均为 COLD 且单发。新热点课程 0024 在每轮第 3 次派发进入 HOT，距阶段开始 15.84–16.46 ms，平均批次升至 6.46。两个热点阶段 P1 均比 B4 提交更快，Fixed 与 Adaptive 的范围重叠。自适应明确跟随了热点资源，但本实验中的阶段吞吐未显示稳定的额外收益。[阶段指标](../experiments/phase7/results/dynamic-hotspot.csv) · [课程级数据](../experiments/phase7/results/dynamic-courses.csv) · [逐次等级切换](../experiments/phase7/results/dynamic-level-events.csv)

## 容量对照与证据

CAP 保持 2 个名额、64 份 Pending，六种策略各运行一轮。每种策略均提交 2 笔、返回 62 个 `COURSE_FULL`，技术失败为 0。B4 使用 64 个物理写事务，两种 P1 各用 9 个，实际平均批次 7.11，最大 8。CAP 单独汇总。正式门槛中的同批末席测试另外检查了成功审批与后续拒绝共享同一个物理提交。[CAP 结果](../experiments/phase7/results/capacity.csv) · [正式正确性门槛](../experiments/phase7/results/batch-correctness.csv)

| 图表 | SVG |
|---|---|
| 并发 vs Goodput | [并发吞吐](../experiments/phase7/charts/01-concurrency-goodput.svg) |
| 并发 vs P99 | [并发尾延迟](../experiments/phase7/charts/02-concurrency-p99.svg) |
| Zipf θ vs Goodput | [偏斜吞吐](../experiments/phase7/charts/03-zipf-goodput.svg) |
| 批次上限 vs Goodput/P99 | [固定上限 Pilot](../experiments/phase7/charts/04-fixed-limit-pilot.svg) |
| 物理事务数量 | [各负载物理尝试](../experiments/phase7/charts/05-physical-transactions.svg) |
| 实际批次大小分布 | [批次分布](../experiments/phase7/charts/06-actual-batch-size.svg) |
| W1–W4 Goodput | [负载对比](../experiments/phase7/charts/07-workload-goodput.svg) |
| W5 吞吐与批次 | [迁移阶段](../experiments/phase7/charts/08-dynamic-hotspot.svg) |
| 尾延迟与 Goodput 消融 | [机制对照](../experiments/phase7/charts/09-ablation.svg) |

汇总与相应的请求 / 事务压缩 CSV 保存在 `experiments/phase7/results/raw/`，每轮可使用 `run_id`、`request_id`、`physical_transaction_id` 复查状态与成本。保留本次五个运行目录。已从全部 273 轮的压缩记录独立复核 436,884 个请求、531,559 条尝试记录与 497,489 次物理事务尝试，含只读事务。正式、W5 和 CAP 共享同一实验源码指纹。

| 阶段 | 运行目录名 | 轮数 | 命令退出 |
|---|---|---:|---:|
| Fixed Pilot | `20261126-115530-batchpilot-a0997c8d` | 36 | 0 |
| Adaptive Pilot | `20261126-120054-adaptivepilot-919c372f` | 21 | 0 |
| 正式主矩阵 | `20261126-120623-phase7-5aee0c00` | 198 | 0 |
| W5 | `20261126-121948-dynamichotspot-ddccc501` | 12 | 0 |
| CAP | `20261126-122125-capacity-3a895522` | 6 | 0 |

可从仓库读取 [逐轮主矩阵](../experiments/phase7/results/benchmark-summary.csv)、[逐轮 Verifier](../experiments/phase7/results/invariant-results.csv)、[Fixed Pilot](../experiments/phase7/results/batch-pilot.csv)、[Adaptive Pilot](../experiments/phase7/results/adaptive-pilot.csv)、[各类延迟](../experiments/phase7/results/latency.csv)和[实测配置](../experiments/phase7/results/environment.csv)。

## 回归与交付

| 检查 | 实际结果 | 退出码 |
|---|---|---:|
| Maven 构建 | 6 个模块通过 | 0 |
| 单元测试 | 39/39，含策略升降级、W5 指纹与批次历史反向校验 | 0 |
| Phase 5 Verifier | 70/70 对抗用例，A5 HTTP 通过 | 0 |
| 数据库集成测试 | 54/54，含 Phase 6 旧门槛及 Phase 7 批次和事务计数 | 0 |
| Server 生命周期与 Smoke | 正常启动和优雅关停，5/5 探测通过 | 0 |
| 官方案例 | Example 26/26，Test Set 13/13 | 0 |
| Demo 恢复 | 选课窗口开放，A501 为 Pending | 0 |

正式参数的正确性门槛为 27/27。首次构建的冷却测试使用了另一组阈值的预期，修正为按 CAUTIOUS 的深度与迟滞运行后复跑通过。调整仅涉及回归测试输入。客户端依赖 Enforcer 与 exec JAR 检查通过，项目 JVM、实验连接和实验 Schema 已清理，Windows PostgreSQL 服务继续运行。

`server` 实现共享课程队列、批次执行和两种大小策略。`benchmark` 扩展原驱动与度量，并新增批次门槛和图表入口。`verifier` 增加物理结局和批次位置检查。`integration-tests` 覆盖真实故障、容量、窗口、跨批锁序及原始计数。`scripts/run-oltp-benchmark.ps1` 提供各阶段入口，结果与图表位于 `experiments/phase7`。

## 复现

在项目根目录使用 PowerShell、Java 21、原生 PostgreSQL 16.16 和已经配置的 `.env`。通过 `JAVA_HOME` 在当前会话选择 JDK，按本机安装路径将 PostgreSQL 的 `bin` 加入 PATH。测量阶段关闭项目 Server。

```powershell
.\scripts\stop-server.ps1
.\scripts\run-oltp-benchmark.ps1 -Mode BatchPilot -Seed 43
.\scripts\run-oltp-benchmark.ps1 -Mode AdaptivePilot -Seed 44 -BatchSize 8
.\scripts\run-oltp-benchmark.ps1 -Mode Phase7 -Repeats 3 -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
.\scripts\run-oltp-benchmark.ps1 -Mode DynamicHotspot -Repeats 3 -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
.\scripts\run-oltp-benchmark.ps1 -Mode Capacity -Seed 42 -BatchSize 8 -AdaptiveProfile Cautious
```

脚本为每个阶段新建运行目录与隔离 Schema，每轮刷新 CSV。可以用 `-Strategy P1-Fixed -Workload W1 -Workers 32 -Theta 1.2 -BatchSize 1` 运行单条件机制对照。用对应的段落路径重新生成正式图表和跨轮汇总。以下命令中的变量分别取三个阶段各自打印的 `[OLTP-OUTPUT]` 路径。

```powershell
. .\scripts\native.ps1
& (Get-Java) -cp (Get-ExecJar benchmark) io.contentionguard.benchmark.OltpBatchCharts @(
    $FormalRunDirectory, $FixedPilotRunDirectory, $DynamicRunDirectory, 'experiments/phase7'
)
```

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
