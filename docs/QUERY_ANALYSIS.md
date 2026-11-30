# PostgreSQL 查询实验 · Phase 4

## 数据与固定查询参数

实测日期为 2026 年 11 月 25 日，固定种子 42，BaseDate 为 2026-11-25。三种数据规模用于比较查询选择性、索引成本及查询计划随规模的变化。[项目与数据来源](PROJECT_CONTEXT.md)

| 规模 | 学生 / 管理员 | 课程 / 学期 | 申请 | 生成耗时 | IDX0 关系总量 |
|---|---:|---:|---:|---:|---:|
| Small | 1,000 / 5 | 100 / 2 | 10,000 | 0.190 s | 1.789 MiB |
| Medium | 10,000 / 10 | 1,000 / 4 | 100,000 | 1.477 s | 18.922 MiB |
| Large | 50,000 / 20 | 5,000 / 8 | 500,000 | 7.668 s | 89.180 MiB |

生成计时包含 Schema 中的建表、批量 `COPY FROM STDIN`、序列同步和事务提交。下表中的课程申请分布涵盖所有状态和零申请课程。Large 有 49,896 名学生至少申请过一次。

| 规模 | Pending | Confirmed | Rejected | Dropped | 空课程 | 单课程申请 P50 / P95 / 最大值 |
|---|---:|---:|---:|---:|---:|---:|
| Small | 1,879 | 2,004 | 4,593 | 1,524 | 10 | 77 / 284 / 309 |
| Medium | 18,118 | 20,202 | 45,733 | 15,947 | 100 | 70 / 303 / 353 |
| Large | 89,635 | 100,414 | 230,053 | 79,898 | 496 | 69 / 302 / 355 |

生成器按学期的窗口逐条模拟申请，抽样偏向约 4% 的学生和部分热门课程。相同学生、同一学期的 Confirmed 课表和学分在生成时累加，Pending 只占活跃申请的唯一位置。Rejected 和 Dropped 保留独立历史记录。Dropped 在当前事件中经过批准与退课，退课时点在下一事件之前。验收从数据库核对 I1–I4 及 I5/I6 的可观察时间、角色和审批字段，三种规模全部为 0 违规。Schema 只有申请及审批时间，历史退课时点来自生成过程。

三次全规模运行的四表有序内容 SHA-256、状态分布及 39 组参数和真实 SELECT 结果指纹均一致。三次的原始输出目录分别以 `20261125T141008Z`、`20261125T141119Z`、`20261125T141243Z` 开头。下文的性能数据取最后一轮。[数据规模与指纹](../experiments/phase4/results/dataset-summary.csv) · [全部参数及结果指纹](../experiments/phase4/results/query-parameters.csv)

六条查询共 13 个参数场景。普通学生、课程以有记录的对象中位数确定，heavy/hot 取最大值，数量相同以 ID 排序。Q5 按最新学期的确认学分排序。下表用 Large 的真实结果说明选择性。

| 查询 | 用途 | 参数场景与实际结果 |
|---|---|---|
| Q1 | 已确认课程时间冲突 | 同一学生的两个目标，均返回 1 行，布尔值分别为 `true` 和 `false` |
| Q2 | 个人申请 | 普通 6 行、heavy 150 行 |
| Q3 | 待审批名单 | 普通 13 行、热门 77 行 |
| Q4 | 按课程聚合选课统计 | 热门课程 1 行、空课程 1 行、全量 5,000 行 |
| Q5 | 最新学期确认学分 | 各 1 行，分别为 4 学分和 21 学分 |
| Q6 | 已确认学生名单 | 普通 15 行、热门 83 行 |

Server 与 benchmark 共享 Q1–Q6 的 SQL。Q1 和 Q4 使用原有星标查询，其他场景复用学生、课程和学分查询。列表按申请主键排序，统计按课程号排序。[共享 SQL](../database/queries/)

## 测量方法

- Windows 11 x64，Build 26200。AMD Ryzen 9 9955HX，16 核 / 32 线程，可见物理内存约 15.18 GiB。Java 21.0.9、pgJDBC 42.7.8、PostgreSQL 16.16。实测 `shared_buffers=128 MiB`、`effective_cache_size=4 GiB`、`work_mem=4 MiB`、`random_page_cost=4`、`seq_page_cost=1`、`max_parallel_workers_per_gather=2`、`plan_cache_mode=auto`。顺序、索引和 Bitmap 扫描均保持开启。[实测配置](../experiments/phase4/results/environment.csv)
- 每种规模在同一个实验 Schema 中按 IDX0、IDX1、IDX2、IDX3 顺序测量。加载后执行一次 `VACUUM (ANALYZE)`，可见性映射与统计信息由该规模的四组共享。测量使用同一 JDBC 连接，READ COMMITTED、自动提交，`prepareThreshold=0`。课程 ID、学生 ID 等参数仍使用 PreparedStatement 绑定。Q1、Q3、Q5、Q6 的固定业务状态保留 SQL 字面量。[执行顺序](../experiments/phase4/results/index-order.csv)
- 每个规模、索引配置和参数场景先执行一次真实 SELECT，读取有序完整结果做 SHA-256。各配置的结果均与 IDX0 一致。随后执行 3 次预热和 10 次 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`。每轮使用种子、规模及轮次打乱查询顺序，各索引配置复用同一顺序。
- 主矩阵有 72 项，展开为 156 个参数条件。共完成 156 次结果核对、468 次预热、1,560 次正式测量。正式中位数至少 0.25 ms 且 IQR/中位数至少 0.35 的 12 组各追加 10 次，追加中位数单列。主矩阵外另保存 2 份 custom/generic 计划。最后一轮脚本总耗时 44.0 秒。
- 汇总保留执行时间的中位数、均值、最小值、最大值和 IQR，并给出规划时间、缓冲区中位数、结果行数和加速比。时长来自 JSON 顶层的毫秒字段。节点行数和移除行数按循环报告。汇总取根节点的 Shared Hit/Read，父子节点的包含值保留在 `plan-nodes.csv`。该轮所有主测量及追加测量的 Shared Read 均为 0，适合解释预热条件下的访问差异。[PostgreSQL EXPLAIN](https://www.postgresql.org/docs/16/using-explain.html)

## 性能结果

Large 中位执行时间，单位 ms。最后一列为 IDX1 / IDX2 / IDX3 各自相对 IDX0 的加速比。低于 1 表示该条件下实测更慢。

| 场景 | 返回行数 | IDX0 | IDX1 | IDX2 | IDX3 | 相对 IDX0 |
|---|---:|---:|---:|---:|---:|---:|
| Q1 conflict | 1 | 0.0740 | 0.0540 | 0.0500 | 0.0485 | 1.37 / 1.48 / 1.53 |
| Q1 clear | 1 | 0.0980 | 0.0505 | 0.0630 | 0.0820 | 1.94 / 1.56 / 1.20 |
| Q2 typical | 6 | 91.7675 | 0.0800 | 92.6040 | 0.0795 | 1147.09 / 0.99 / 1154.31 |
| Q2 heavy | 150 | 93.3470 | 0.7270 | 93.4395 | 0.7440 | 128.40 / 1.00 / 125.47 |
| Q3 typical | 13 | 4.8955 | 0.1115 | 0.1120 | 0.0760 | 43.91 / 43.71 / 64.41 |
| Q3 hot | 77 | 4.9630 | 0.2775 | 0.3585 | 0.2690 | 17.88 / 13.84 / 18.45 |
| Q4 single | 1 | 38.3440 | 0.2710 | 38.2485 | 0.2760 | 141.49 / 1.00 / 138.93 |
| Q4 empty | 1 | 37.8945 | 0.0415 | 38.1085 | 0.0380 | 913.12 / 0.99 / 997.22 |
| Q4 all | 5000 | 142.9470 | 151.5895 | 151.4905 | 148.8540 | 0.94 / 0.94 / 0.96 |
| Q5 typical | 1 | 0.0615 | 0.0465 | 0.0425 | 0.0450 | 1.32 / 1.45 / 1.37 |
| Q5 heavy | 1 | 0.2165 | 0.1870 | 0.1500 | 0.1100 | 1.16 / 1.44 / 1.97 |
| Q6 typical | 15 | 4.8970 | 0.1140 | 2.3970 | 0.1045 | 42.96 / 2.04 / 46.86 |
| Q6 hot | 83 | 5.1435 | 0.3540 | 2.6230 | 0.3105 | 14.53 / 1.96 / 16.57 |

Q2/heavy 随规模增长，IDX0 为 0.348、3.606、93.347 ms，IDX1 为 0.118、0.386、0.727 ms。Q4/all 在 IDX0 为 2.691、29.195、142.947 ms，四组仍需扫描全体申请。Q4/single 在 Large 的 IDX1 为 0.271 ms，对照 IDX0 的 38.344 ms，体现过滤范围的作用。Q3/hot 的 IDX2 首轮 0.3585 ms，追加中位数 0.1985 ms，亚毫秒级差异要结合 IQR 解释。[完整汇总与追加中位数](../experiments/phase4/results/query-summary.csv)

![Large 六类查询各索引配置的中位执行时间](../experiments/phase4/results/charts/query-times.svg)

![三种规模下的代表查询](../experiments/phase4/results/charts/scale-growth.svg)

![Large 相对 IDX0 的加速比](../experiments/phase4/results/charts/speedup.svg)

## 执行计划

**Q2/heavy · 学生前导键缩小扫描。** IDX0 的并行 Seq Scan 遍历申请表，`Gather Merge` 根节点估计 16 行、实际 150 行。IDX1 在 `idx_applications_student_status` 上做 Bitmap Index Scan，再按堆页访问匹配记录，根估计 18 行、实际仍为 150 行。采样统计低估该学生的密集记录，但前导 `student_id` 足以限制任意状态的访问范围。根节点命中从 7,460 降至 603，执行时间中位数从 93.347 降至 0.727 ms。结果较少时计划也会使用直接 Index Scan，例如课程与学生主键的单条回表连接。Bitmap 路径把多条匹配定位集中到堆页。[IDX0 代表计划](../experiments/phase4/results/plans/LARGE/IDX0/Q2-heavy-median.txt) · [IDX1 代表计划](../experiments/phase4/results/plans/LARGE/IDX1/Q2-heavy-median.txt)

**Q4/all · 全量计数保留顺序扫描。** 两次 Seq Scan 加 Hash Right Join，再做 Hash Aggregate 和排序。连接预计 500,000 行，实际 500,496 行，其中 496 个空课程各贡献一行外连接结果。根节点始终输出 5,000 行，命中 6,616 次。全量查询要读取两表的大部分数据，散列连接可按课程号匹配，顺序读取适合整张申请表。IDX1 的 151.590 ms 对应 0.94×。同样的计划与缓冲区数量不足以把耗时差异归因于索引。三次运行的 IDX0 中位数范围是 142.947–149.085 ms，IDX1 为 151.590–164.949 ms。[IDX0 代表计划](../experiments/phase4/results/plans/LARGE/IDX0/Q4-all-median.txt) · [IDX1 代表计划](../experiments/phase4/results/plans/LARGE/IDX1/Q4-all-median.txt)

**Q3/typical · 部分索引与复合索引有重叠收益。** IDX0 使用正确性索引 `uq_active_student_course`，以非前导的课程号查找活跃行，再筛 Pending。IDX1 使用以课程号领先的 `(course_id, status)`，IDX2 使用仅含 Pending 的课程号索引，两者均形成 Bitmap Heap/Index Scan 与少量 Nested Loop 主键查询。估计 19 行，实际 13 行，根命中为 1,077 / 56 / 55。IDX1 与 IDX2 中位数分别为 0.1115 和 0.1120 ms。Q6/hot 固定 Confirmed 状态并按课程号过滤。IDX2 的 Confirmed 索引以学生领先，该计划命中 722 次，IDX1 的课程前导键命中 333 次。[Q3 IDX0](../experiments/phase4/results/plans/LARGE/IDX0/Q3-typical-median.txt) · [Q3 IDX1](../experiments/phase4/results/plans/LARGE/IDX1/Q3-typical-median.txt) · [Q3 IDX2](../experiments/phase4/results/plans/LARGE/IDX2/Q3-typical-median.txt) · [B-tree 列顺序](https://www.postgresql.org/docs/16/indexes-multicolumn.html)

**Q5/heavy · Index Only Scan 体现专用索引的窄收益。** IDX2 的 Confirmed 索引覆盖学生和课程 ID，申请表节点实际返回 26 行，Heap Fetches 为 0。课程主键连接后取本学期 6 行求和，根命中从 IDX0 的 119 降至 83。该收益受可见性映射和实际写入后的页面状态影响。[IDX2 代表计划](../experiments/phase4/results/plans/LARGE/IDX2/Q5-heavy-median.txt)

**独立对照 · Q3 的状态参数化。** 在 Large/IDX2 单独把 `status = 'Pending'` 改为绑定 `$2`，以服务器 `PREPARE` 和 `EXPLAIN EXECUTE` 执行同一课程和状态，`pg_prepared_statements` 确认 custom 与 generic 各 1 次。custom 能以实际的 Pending 值证明部分索引谓词，命中 55 次，执行 0.098 ms。generic 计划的过滤条件保留 `$1`、`$2`，改用并行 Seq Scan，命中 6,638 次，执行 96.005 ms。两者均返回 13 行。该单次对照用于解释谓词和计划选择，主矩阵仍使用字面状态与原始 JDBC 设置。[custom 计划](../experiments/phase4/results/plans/supplement/force_custom_plan.txt) · [generic 计划](../experiments/phase4/results/plans/supplement/force_generic_plan.txt) · [部分索引](https://www.postgresql.org/docs/16/indexes-partial.html) · [PREPARE](https://www.postgresql.org/docs/16/sql-prepare.html)

## 存储与后续配置

下表为四张表的全部索引大小，单位 MiB。每表堆、索引、关系总量与每个索引的原始字节数分别保存在 CSV。[关系大小](../experiments/phase4/results/relation-sizes.csv) · [索引大小](../experiments/phase4/results/index-sizes.csv)

| 规模 | IDX0 | IDX1 | IDX2 | IDX3 |
|---|---:|---:|---:|---:|
| Small | 0.594 | 0.891 | 0.703 | 1.000 |
| Medium | 4.625 | 7.164 | 5.406 | 7.945 |
| Large | 23.258 | 35.516 | 26.992 | 39.250 |

![各索引配置相对于 IDX0 的额外空间](../experiments/phase4/results/charts/index-storage.svg)

**后续实验统一使用 IDX1。** 保留 IDX0 中的主键、唯一约束和活跃申请部分唯一索引，再添加 `idx_applications_course_status` 和 `idx_applications_student_status`。Large 增量为 12.258 MiB。课程前导键兼顾 Q3、Q4 指定课程及 Q6，学生前导键覆盖所有状态的 Q2。Group B 能缩小部分 Q1、Q5 路径，Q3 收益与 Group A 大体重叠。IDX3 在 Large 多占 3.734 MiB，故本次组合省去 Group B。两组都增加申请写入或状态变更时的索引维护，写入开销尚未实测。后续不同并发策略使用相同的 IDX1。官方 Demo 仍使用原核心 DDL。[IDX1 创建 SQL](../database/indexes/create_group_a.sql) · [IDX1 移除 SQL](../database/indexes/drop_group_a.sql)

## 复现与原始结果

在配置好 `.env` 的 Windows PowerShell 中运行。脚本构建 benchmark，默认清理自己创建的 Schema。`-KeepData` 保留完成的 IDX0 Schema，可在该实验 Schema 的 `search_path` 下应用独立的创建 SQL。

```powershell
.\scripts\stop-server.ps1
.\scripts\run-query-benchmark.ps1 -Scale All -Seed 42 -BaseDate '2026-11-25'
```

提交版包含参数、汇总、环境、索引大小、代表性的原始 JSON 和可读计划，以及由 Java 从 CSV 直接生成的 SVG。本文引用的全量原始结果位于 `experiments/phase4/results/raw/20261125T141243Z-7638875604275692422/`。每行 `query-measurements.csv` 的相对 `plan_file` 指向同一运行目录的 JSON，`plan-nodes.csv` 以计划文件和节点路径定位。新的运行目录独立于提交版。[提交结果目录](../experiments/phase4/results/)

Windows 回归验收为六模块构建、24/24 单测、49/49 集成测试、39/39 官方案例和 5/5 Smoke，退出码均为 0。新增的集成用例运行两次 Small，核对数据指纹、索引切换、查询结果、计划与 CSV 对应关系以及 Schema 隔离。
