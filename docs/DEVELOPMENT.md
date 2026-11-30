# 本地开发

## 开发规范

以下原则适用于项目的所有阶段。

- 优先选择简洁、清晰、易维护的实现，沿用现有入口和明确的模块职责。
- 避免过度防御性编程。参数检查、校验和异常处理应针对真实的输入边界或故障，避免重复校验、无实际价值的异常捕获及过度抽象。
- 类、接口、脚本和文档须解决具体问题。新增内容应有清楚的用途。
- 保留数据库正确性所需的事务回滚、完整性约束、并发控制和异常处理。
- 避免防御性写作和重复说明。报告聚焦实际结果、关键设计决策和真实问题。

## 配置来源

优先级从高到低是当前进程环境、PowerShell 脚本载入的项目根目录 .env、程序默认值。原生 Java 入口只读取进程环境。直接启动 JAR 时需要在同一终端设置环境变量。服务端启动时校验配置，修改后需要重启。脚本不执行配置文件中的文本。

| 名称 | 默认或要求 |
|---|---|
| SERVER_HOST / SERVER_PORT | 127.0.0.1 / 8080 |
| DB_HOST / DB_PORT | 127.0.0.1 / 5432 |
| DB_NAME / DB_USER | contentionguard / contentionguard |
| DB_PASSWORD | 必填，保留字面字符；不写入版本控制、命令行参数或报告 |
| DB_POOL_MAX_SIZE | 4，允许 1–128 |
| DB_SCHEMA | public，通过 pgJDBC 的 currentSchema 生效 |
| CLIENT_BASE_URL | http://127.0.0.1:8080；允许 HTTP(S) 和可选路径前缀 |

端口须为 1–65535。CLI 支持 shell、health、ready、help，数据库凭据不参与客户端配置。若密码仅保存在密码管理器，可通过 PowerShell 交互输入并仅用于当前会话。

```powershell
$env:DB_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host 'Database password' -AsSecureString)).Password
# 完成本次服务启动或数据库检查后可清除此会话变量
Remove-Item Env:DB_PASSWORD
```

## 构建与测试边界

原生 Windows 复现环境使用 JDK 21、Maven Wrapper 3.9.11 与 PostgreSQL 16.x Windows Service。先核对运行实例版本和监听端口，再准备专用角色及空库并填写 `.env`。数据库端口随实例配置，HTTP 端口由 `SERVER_PORT` 和 `CLIENT_BASE_URL` 配对设置。[数据库准备步骤](../database/README.md)

根目录的 Wrapper 驱动完整 reactor。Surefire 运行 *Test，ClientMainTest 使用本机临时端口的 HTTP stub 校验异常响应，ServerConfigTest 检查配置边界。Failsafe 由 integration profile 显式启用，InfrastructureIT 需要已启动的真实服务和已打包的 client JAR；数据库就绪用例始终要求 HTTP 200。普通 build 与 test 不启动数据库。

```powershell
.\mvnw.cmd clean verify
.\mvnw.cmd -pl client -am package dependency:tree "-Dscope=runtime"
.\scripts\check-env.ps1
.\scripts\test.ps1
.\scripts\start-server.ps1
try {
    .\scripts\start-client.ps1 health
    .\scripts\start-client.ps1 ready
    .\scripts\test.ps1 -Integration
    .\scripts\smoke.ps1
} finally {
    .\scripts\stop-server.ps1
}
.\scripts\test-official.ps1 -Suite All
```

Enforcer 在 validate 阶段检查 Java 主版本和客户端传递依赖。普通 JAR 保留 Maven 模块边界，*-exec.jar 合并运行时依赖并保留服务提供者描述。直接用 `java -jar client/target/client-0.1.0-exec.jar health` 启动独立 CLI。

## 运行日志和恢复

查看启动脚本打印的 .run 子目录。公开响应使用固定状态或错误描述。DB 不可用时可在同一 Server 存活期间修复连接条件，再次调用 ready。端口占用时选择其他 SERVER_PORT 并同步 CLIENT_BASE_URL。不要删除活动实例的 .run 目录。确认实例已退出后可自行整理历史日志。
