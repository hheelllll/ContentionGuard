# 实验材料

`phase4/results/` 保存提交版的查询汇总、代表性计划与 SVG 图表。每次复测的全量测量和 JSON 计划写入 Git 忽略的 `phase4/results/raw/<run_id>/`。[查询实验](../docs/QUERY_ANALYSIS.md)

`phase5/results/` 保存 A1–A4 每轮和逐事务 CSV、A5 HTTP 响应以及汇总。复测产物和独立 Server 日志位于 `phase5/results/raw/<run_id>/`。[并发实测](../docs/CONCURRENCY_VERIFICATION.md)

Phase 6 的 `phase6/results/` 和 Phase 7 的 `phase7/results/` 保存逐轮汇总、正确性记录、数据与负载指纹。同级 `charts/` 保存 SVG。单请求及事务尝试原始日志可由对应脚本生成在各自的 `results/raw/<run_id>/`。[OLTP 基线](../docs/OLTP_BENCHMARK.md) · [微批实验](../docs/MICRO_BATCH_SCHEDULER.md)
