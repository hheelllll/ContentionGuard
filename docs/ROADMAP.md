# 开发路线

| 阶段 | 交付范围 |
|---|---|
| 0 | Project Scaffolding，原生 Windows 工程与基础连通性 |
| 1 | System Design Specification 与数据库设计 |
| 2 | Core Business Implementation |
| 3 | Official Example and Test Set Verification, English Demo Rehearsal |
| 4 | Query Optimization and Execution Plan Analysis |
| 5 | Adversarial Concurrency and Invariant Verification |
| 6 | [B1–B4 OLTP Benchmark、正确性复核与 Phase 7 实验协议](OLTP_BENCHMARK.md) |
| 7 | [固定与自适应微批、正式矩阵与热点迁移](MICRO_BATCH_SCHEDULER.md) |
| 8.1 | 源码审计、候选包与洁净复现；实测回执随源码包交付 |

Phase 0–7 的技术与实验基线均已冻结。Phase 8.1 完成源码包的洁净复现。[验收记录](REPRODUCIBILITY.md)
