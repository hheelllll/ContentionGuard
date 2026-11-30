# ContentionGuard 数据库与接口设计

## 关系模型

| 表 | 候选键与主要函数依赖 | 关系 |
|---|---|---|
| `users` | `user_id`、`username` 均唯一决定账户其余属性 | 学生与管理员使用同一账户表，由 `role` 区分 |
| `registration_periods` | `period_id`、`term_name` 均唯一决定起止时间和激活标志 | 一个选课窗口可包含多门课程 |
| `courses` | 全局开设编号 `course_id` 决定学期、课程资料、上课时段、学分、容量和版本 | `period_id` 外键连接选课窗口 |
| `course_applications` | `application_id` 决定学生、课程、状态、申请时间和审批信息 | `student_id`、`decided_by` 分别引用学生和审批人的账户，`course_id` 引用课程 |

按表内业务依赖，非平凡函数依赖的决定项都是超键，四表满足 BCNF，因此也满足 3NF。`course_applications` 通过课程获取窗口，省去 `application_id → course_id → period_id` 的传递依赖。`confirmed_count` 从 `Confirmed` 申请聚合得到，容量变化和申请状态由同一来源解释。`(student_id, course_id)` 仅在 `Pending` 与 `Confirmed` 范围内唯一，同课程重申保留独立的历史 ID。`users.version` 和 `courses.version` 从 0 起，由实验策略 B2 在同一事务中校验与递增。

## 申请状态

| 当前状态 | 操作 | 结果 |
|---|---|---|
| 新申请 | 学生提交，通过窗口、重复、时间、学分和名额检查 | `Pending` |
| `Pending` | 管理员批准，事务内再次通过检查 | `Confirmed`，记录 `decided_at` 与 `decided_by` |
| `Pending` | 管理员尝试批准满员课程（C-A3） | 返回 `COURSE_FULL`，保留 `Pending` 及原审批字段 |
| `Pending` | 管理员拒绝 | `Rejected`，记录 `decided_at` 与 `decided_by` |
| `Confirmed` | 学生在窗口内退课 | `Dropped`，保留既有审批信息 |
| `Rejected`、`Dropped` | 终态 | 保留历史。再次申请会创建新的 `Pending` 记录 |

`check_time_conflict.sql` 检查同一窗口、同一星期的已确认课程，课程时间使用半开区间。查询排除目标课程自身，供改课校验复用。`create_application.sql` 绑定数据库窗口校验时刻并返回新申请的 ID、状态和时间。`enrollment_statistics.sql` 分别统计已确认和待审批申请，包含空课程，接受课程 ID 数组或 SQL `NULL`（全量）。Server 和查询实验从 `database/queries/` 读取共享 SQL。按学生查全部申请、按课程查固定 Pending 或 Confirmed，以及确认学分汇总均复用实验采集的查询。

## 密码与会话契约

`password_hash` 格式为 `pbkdf2-sha256$<iterations>$<base64_salt>$<base64_hash>`。新注册与种子使用 JDK `PBKDF2WithHmacSHA256`、100000 次迭代、16 字节独立盐与 32 字节输出。登录按哈希记录中的迭代次数、盐与输出长度计算，账户响应省略密码字段。登录成功返回 `SecureRandom` 生成的不透明令牌，客户端通过 `Authorization: Bearer <token>` 发送。服务器用 `ConcurrentHashMap<String, Session>` 保存 `token → (userId, role)`，进程重启使令牌失效。

## Phase 2 REST 与 DTO 契约

| 方法与路径 | 角色 | 核心请求字段 | 成功响应 |
|---|---|---|---|
| `POST /api/users/register` | 公开 | `username, password, fullName` | 201 `User`，角色为 `STUDENT` |
| `POST /api/auth/login` | 公开 | `username, password` | 200 `{token, user: User}` |
| `PATCH /api/me` | 学生、管理员 | `tel`（`null` 清除） | 200 `User` |
| `GET /api/courses` | 学生、管理员 | 可选 `periodId` | 200 `Course[]` |
| `GET /api/courses/{courseId}` | 学生、管理员 | 路径中的 `courseId` | 200 `Course` |
| `POST /api/applications` | 学生 | `courseId`，学生身份取自会话 | 201 `{applicationId, status, createdAt}` |
| `GET /api/me/applications` | 学生 | 可选 `status`，省略时返回全部状态 | 200 `Application[]` |
| `POST /api/applications/{applicationId}/drop` | 申请者 | 路径中的 `applicationId` | 200 `Application` |
| `GET /api/admin/applications` | 管理员 | 可选 `courseId, status`，包括按课程列出 `Confirmed` | 200 `Application[]` |
| `POST /api/admin/applications/{applicationId}/decision` | 管理员 | `decision` 为 `APPROVE` 或 `REJECT` | 200 `Application` |
| `POST /api/admin/courses` | 管理员 | `courseId, periodId, title, dayOfWeek, startTime, endTime, location, credits, capacity` | 201 `Course` |
| `PATCH /api/admin/courses/{courseId}` | 管理员 | 可修改 `title, dayOfWeek, startTime, endTime, location, credits, capacity` | 200 `Course` |
| `DELETE /api/admin/courses/{courseId}` | 管理员 | 路径中的 `courseId` | 204 |
| `GET /api/admin/enrollment-statistics` | 管理员 | 可重复的可选 `courseId`，省略时全量 | 200 `{courseId, title, capacity, confirmedCount, pendingCount}[]` |

- `User` 含 `userId, username, fullName, role, tel`。
- `Course` 含课程创建字段及 `confirmedCount, pendingCount`，名额计数按查询时的申请状态聚合。
- `Application` 含 `applicationId, studentId, studentName, courseId, courseTitle, status, createdAt, decidedAt, decidedBy`。
- `startTime` 和 `endTime` 是课程当地时间，`createdAt` 与 `decidedAt` 使用带偏移的 ISO 8601。

| HTTP 状态 | 错误响应 `{"error":"CODE"}` |
|---|---|
| 400 | `INVALID_REQUEST` |
| 401 | `INVALID_CREDENTIALS`、`UNAUTHENTICATED` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND` |
| 409 | `DUPLICATE_USERNAME`、`DUPLICATE_COURSE`、`COURSE_FULL`、`TIME_CONFLICT`、`DUPLICATE_APPLICATION`、`WINDOW_CLOSED`、`CREDIT_LIMIT_EXCEEDED`、`INVALID_STATE`、`COURSE_IN_USE` |
| 500 | `INTERNAL_ERROR` |

数据库约束与 Phase 2 写事务的分工见 [完整性不变量](INVARIANTS.md)。
