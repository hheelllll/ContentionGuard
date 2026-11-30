# Benchmark 模块

`SyntheticData.load(Connection, Scale, seed, baseDate)` 以 pgJDBC `COPY FROM STDIN` 加载确定性数据。调用者提供已应用核心 DDL 的空 Schema，并管理事务。`QueryBenchmark` 负责创建实验 Schema、验证数据、测量四种索引配置和生成报告。实验的六条查询与 Server 共用 `database/queries/` 下的 SQL 资源。

在根目录执行 `scripts/run-query-benchmark.ps1`。[实验流程及输出](../docs/QUERY_ANALYSIS.md)

OLTP 入口调用 server 的共享事务执行层，在每轮后调用独立 verifier。B1–B4 和 P1 仅在实验入口选择。小规模命令见根目录 [Advanced experiments](../README.md#advanced-experiments)。
