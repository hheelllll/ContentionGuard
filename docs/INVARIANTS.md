# 数据库不变量

| 编号 | 不变量 | Level 1 · Phase 1 | Level 2 · Phase 2 | Level 3 · Phase 5 |
|---|---|---|---|---|
| I1 Capacity Safety | 每门课程的 `Confirmed` 数量 ≤ `capacity`，`Pending` 单独统计 | 容量为正 | 提交和批准检查名额；降低容量时重新核对；满员批准保留 `Pending` | 并发争抢末席后，对比容量与已确认人数 |
| I2 Timetable Safety | 同一学生、同一窗口、同一天的 `Confirmed` 上课区间互不重叠 | 星期范围为 1–7，开始早于结束 | 提交与批准重查同窗口的已确认课程；编辑排课时重查受影响学生；端点相接允许 | 并发批准重叠课程后，用已确认的课程对查重叠 |
| I3 Credit Safety | 每名学生在同一窗口内的总确认学分 ≤ `max_credits`，默认 18 | 课程学分 1–12，学生额度为正 | 提交和批准核对学分；编辑课程学分时核对受影响学生 | 并发确认后按学生和窗口汇总已确认学分 |
| I4 Active Uniqueness | 每个 `(student_id, course_id)` 至多一条 `Pending` 或 `Confirmed` | 部分唯一索引 `uq_active_student_course` | 在时间检查前识别重复活跃申请；索引冲突映射到 `DUPLICATE_APPLICATION` | 并发重复提交后检查每组活跃记录数 |
| I5 Registration Window | 申请、审批和退课在课程所属且激活的窗口 `[start_at, end_at)` 内执行 | 窗口起止有效，课程引用窗口 | 加锁后以数据库当前时刻和 `is_active` 判定；关闭时返回 `WINDOW_CLOSED` | 对照操作时间、窗口状态与提交结果 |
| I6 State Transition Safety | 新申请为 `Pending`。审批只能处理 `Pending`，退课以 `Confirmed` 为起点，`Rejected` 和 `Dropped` 是终态 | 允许状态集合、默认状态、用户与课程外键 | 校验提交者与审批人角色、申请所有权及原状态，仅按 [迁移表](DESIGN.md#申请状态) 写入 | 用操作历史验证允许迁移，确认失败审批没有改变申请 |

Level 2 的 B1 写事务使用 READ COMMITTED。统一按 Course → Student → Application 加锁，同表多行按主键升序。课程与学生使用 `SELECT FOR UPDATE`，审批或退课使用带原状态的条件更新获取申请行锁。锁齐后通过独立查询重读状态、人数和学分，窗口以 `clock_timestamp()` 判定，申请与审批写入同一校验时刻作为审计时间。校验失败时回滚，成功响应在提交之后发送。

修改上课时间或学分时，课程锁固定已确认学生集合，学生锁按 ID 升序获取。事务内写入候选值后复用时段和学分查询，冲突查询排除本课程，学分汇总采用替换后的学分。任一学生校验不通过即回滚整次修改。

`BusinessIT` 检查 API 响应和持久化状态。`B1ConcurrencyIT` 用独立 JDBC 观察连接确认两个 PostgreSQL 后端确实在等待，然后释放外部观察锁，分别验证末位名额和同学生时段冲突。Phase 5 的快照检查覆盖 I1–I4、I5 已保存的时间戳，以及 I6 的审批字段和角色。窗口实际校验时刻、当时的激活标志及行状态迁移由历史验证器单独报告。[Phase 5 实测](CONCURRENCY_VERIFICATION.md)
