# 运行架构

```text
Java CLI JVM  -- HTTP / JSON -->  Javalin Server JVM  -- HikariCP / pgJDBC -->  本机 PostgreSQL 16 服务
```

客户端仅依赖 common 与 Jackson，JDK HttpClient 提供传输。服务端依赖 common、Javalin、Jackson、HikariCP 和 pgJDBC。HTTP DTO 使用 Java record。verifier 使用 common 和 pgJDBC 独立验证数据库状态与操作历史。benchmark 依赖 server 以调用共享业务事务，也调用 verifier 验收每次 OLTP 运行。integration-tests 通过网络验证 HTTP，并用 ProcessBuilder 启动打包后的 CLI 和实验入口。

| 请求 | 服务端行为 | 返回值 |
|---|---|---|
| GET /health | 直接返回进程状态 | 200，status=UP |
| GET /ready | 借用连接，通过 PreparedStatement 执行 SELECT 1，检查结果并归还连接 | 200，status=READY；连接、超时或查询失败时为 503，status=UNAVAILABLE |
| 未知路由 | 返回公开错误描述 | 404，/api/ 路径返回 NOT_FOUND，其他路径返回 Route not found |

bootstrap 管理启动顺序、连接池与关闭过程，config 校验环境输入，controller 注册 HTTP 路由和错误响应。连接按需创建，数据库离线时 HTTP 进程可以继续接受探测。关闭时先停止接受 HTTP 请求，再关闭连接池。

## 共享选课事务

HTTP 控制器和 OLTP 驱动都调用 SelectionService。服务负责校验与状态修改，Repository 用同一 JDBC Connection 执行共享 SQL。JdbcTransactions 管理隔离级别、协调、提交、回滚和重试。生产 HTTP 入口固定使用 B1。实验入口在专用 Schema 中运行 B1–B4 和 P1，由独立连接池承载。P1 复用课程 FIFO，在一个物理事务内串行执行同课程的多个逻辑请求。[OLTP 实验协议](OLTP_BENCHMARK.md) · [微批事务调度](MICRO_BATCH_SCHEDULER.md)
