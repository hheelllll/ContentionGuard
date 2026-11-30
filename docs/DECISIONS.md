# 工程决策

## 已确定

- 父 POM 统一管理 Java release 21、依赖与构建插件。Wrapper 固定 Maven 3.9.11，Enforcer 要求在 Java 21 JVM 上构建。
- common 仅含协议记录。客户端通过网络调用 Server，Enforcer 递归禁止 PostgreSQL、HikariCP、Javalin 与 server 项目依赖。verifier 独立于 server。Phase 6 允许 benchmark 依赖 server 和 verifier，以调用同一套选课规则并在每轮运行后验证结果。集成测试通过独立 JVM 覆盖打包产物。
- 本机回环地址是默认绑定及访问地址。DB 角色、库名、端口与连接池大小可变。PowerShell 显式载入本地配置，进程环境具有优先权，真实配置与运行日志由 Git 忽略。
- 使用 Javalin 6.7.0 的 HTTP API、Jackson BOM 2.19.4 的 record 映射、HikariCP 6.3.3 与 pgJDBC 42.7.8 的标准数据源；SLF4J 2.0.17 配 Logback Classic 1.5.20，JUnit BOM 5.13.4 管理 Jupiter。这些版本作为可重复构建的兼容基线。连接池使用 DataSource 属性传递凭据。
- Surefire 与 Failsafe 固定 3.5.4，分别承担普通测试和显式运行的服务集成测试。CLI 和 Server 各有独立 Main-Class 和 exec JAR。服务端对外只返回固定错误信息，内部日志记录阶段、错误类型与生命周期。
- 项目脚本仅管理其启动的 JVM。独立 PostgreSQL 服务接收连接，管理员自行管理实例。
- Phase 0B 使用 PostgreSQL 16.x 原生 Windows 服务。以服务端 SQL 查询确认实际版本，以 psql 和应用的 JDBC 探测分别验证连接。应用使用拥有项目数据库的专用普通角色。实例管理员负责设置密码，项目角色密码由用户填入 Git 忽略的本地配置。
- Phase 6 固定生产入口为 B1，其他策略只能从隔离实验入口选择。B2 与 B3 共用完整事务的有限重试策略。B4 用按课程划分的 FIFO 队列调度独立 B1 事务。主性能矩阵统一使用 IDX1 和相同的 closed-loop 驱动。
- Phase 7 使用同一课程 FIFO 派发固定与自适应批次。两者按 Course → Students → Applications 加锁，逻辑结果在物理事务结局确定后发布。提交不确定性有独立状态，实验历史按请求和批次记录。

## 运行默认值

开发池上限 4、借用等待 2.5 秒、数据库连接超时 2 秒、查询超时 2 秒、套接字超时 3 秒、CLI 请求超时 7 秒。这些是基础设施默认值，后续如调整需记录理由。
