# Verifier 模块

`InvariantChecker.check(connection, schema)` 在一条 SQL 的快照内检查 I1–I6。`HistoryVerifier.snapshot` 读取申请行，`HistoryVerifier.verify(initial, actual, operations)` 核对提交增量、逐行效果和可用的历史证据。调用方在并发写结束后取最终快照，或在自己的稳定事务中检查。

`AdversarialSuite` 在独立 JDBC 连接上复现审批交错。`scripts/run-verifier.ps1` 还会启动产品 Server JAR 完成 A5，再清理进程和实验 Schema。[运行命令及实测结果](../docs/CONCURRENCY_VERIFICATION.md)
