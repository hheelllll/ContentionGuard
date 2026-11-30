# PowerShell 入口

在任意当前目录通过脚本路径调用即可。相对路径以脚本所在项目为基准。脚本使用当前进程或临时子进程环境。退出码 0 表示相应检查成功。

| 脚本 | 条件与作用 |
|---|---|
| check-env.ps1 | 逐项查看系统、JDK、Maven、PostgreSQL 服务与监听、psql 和实际项目连接。Git 工作副本另查 Git 版本；缺少前置条件返回 1 |
| init-db.ps1 -Seed SchemaOnly\|example\|demo | 在配置的项目库事务性重建四张核心表。可用 -BaseDate YYYY-MM-DD 固定种子日期 |
| build.ps1 | JDK 21；使用 Wrapper clean verify 并生成普通与可执行 JAR |
| start-server.ps1 | 已构建、已配置密码；后台启动项目 JVM，等待绑定成功标记，限时 20 秒 |
| start-client.ps1 [shell/health/ready/help] | 一个前台 Client JVM。shell 在内存中保持会话，health 和 ready 执行单次探测 |
| test.ps1 | 执行六模块普通 test |
| test.ps1 -Integration | 使用已构建 JAR、正在运行的 Java Server 和实际 PostgreSQL。业务测试为独立 Server JVM 配置各自的测试 Schema |
| test-official.ps1 -Suite Example\|Demo\|All | 重新构建并运行所选官方用例，汇总 Case ID 与通过数。默认 All。测试自行启停 JVM 和清理 Schema，构建前请停止手动启动的项目 Server |
| run-query-benchmark.ps1 -Scale Small\|Medium\|Large\|All | 构建 benchmark 并运行 PostgreSQL 查询矩阵。默认 All、Seed 42、BaseDate 2026-11-25。`-KeepData` 保留完成的实验 Schema（IDX0），`-OutputRoot` 可指定输出目录 |
| run-verifier.ps1 -Repeats 5 [-KeepData] | 创建 IDX1 隔离 Schema，运行 A1–A4 JDBC 对照及 A5 独立 Server HTTP 验证。默认清理实验数据，按实际结果决定退出码 |
| run-oltp-benchmark.ps1 | Phase 6 的 Check、Pilot、Full、Single 和 Phase 7 的 BatchCheck、BatchPilot、AdaptiveCheck、AdaptivePilot、Phase7、DynamicHotspot、Capacity。Single 支持 -Strategy、-Workload、-Scale、-Requests、-Workers、-Theta。默认输出所属阶段的 raw 目录，可用 -OutputRoot 或 -KeepData |
| smoke.ps1 | 本机 PostgreSQL 16、psql、运行中的服务和已构建 CLI；汇报五个子检查，任一失败返回 1 |
| stop-server.ps1 | 通过本次启动专用的 stop 文件通知 JVM 自行释放资源，限时 20 秒；也可重复调用 |
| package-source.ps1 [-Revision HEAD] | 从 Git 树导出单根源码包与复现指南，输出到 submission，并显示本次 ZIP 的 SHA-256。原课程版本的实测回执见 [可复现性记录](../docs/REPRODUCIBILITY.md) |

native.ps1 提供配置、路径、工具定位、超时和生命周期辅助函数。构建与常规测试入口的 Maven 总超时为 15 分钟，单元测试 fork 上限 90 秒，集成测试 fork 上限 180 秒。HTTP 请求限时 7 秒，Smoke 的 HTTP 请求限时 8 秒。连接池等待上限 2.5 秒。

start/stop 共用独占文件锁。启动记录包含 PID、启动时间和随机目录名。停机脚本只在该目录写入信号并等待对应启动实例退出；PostgreSQL 的生命周期由本地实例管理者负责。每次启动的日志保留在 Git 忽略的 .run 中。直接从命令行运行的 Server 用 Ctrl+C 停止。

OLTP 对模块 Java 源码、POM、SQL、PowerShell 脚本和 Wrapper 配置按项目相对路径排序，以 UTF-8、LF 计算 SHA-256。在源码 ZIP 运行时，commit 字段标为 source-archive，源码内容仍可核对。传入相对的 -OutputRoot 时，两个 benchmark 入口均以项目根目录解析路径。
