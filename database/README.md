# 本机 PostgreSQL 16

本项目使用专用数据库和拥有该数据库的普通角色。安装目录、服务名与端口取决于当前实例。原始实验使用 PostgreSQL 16.16。[本机验收记录](../docs/PHASE_0_REPORT.md)

## 核对安装及实例

在本机 PowerShell 中查看已有服务、进程和监听套接字。服务的安装路径可能非标准。psql 的版本说明客户端版本，登录后查询才能确认实际连接的服务器。

```powershell
Get-CimInstance Win32_Service -Filter "PathName LIKE '%pg_ctl%' OR PathName LIKE '%postgres.exe%' OR Name LIKE '%postgres%'" |
    Select-Object Name,State,PathName
Get-Command psql.exe -ErrorAction SilentlyContinue
$servers = @(Get-Process postgres -ErrorAction SilentlyContinue)
if ($servers.Count) { Get-NetTCPConnection -State Listen | Where-Object OwningProcess -in $servers.Id }
```

缺少本地实例时，从 PostgreSQL 官方 Windows 下载页进入 EDB，选择 16.x 的 Windows x86-64 交互安装程序。核对 EDB 发布的 SHA-256 和安装程序的数字签名。[PostgreSQL Windows 下载](https://www.postgresql.org/download/windows/)

安装向导中选择 PostgreSQL Server 和 Command Line Tools。pgAdmin 4 可选，取消 Stack Builder。保留默认安装目录、数据目录和 Locale。若 5432 已占用，选择可用端口并记录。管理员在 Windows UAC 和安装向导中确认，用安装向导为 `postgres` 设置密码。保存实际服务名、安装目录和端口，供下列命令使用。

若 psql 未加入 PATH，使用实际安装路径。项目脚本也可从默认安装路径定位 PostgreSQL 16 的 psql。自定义安装目录可在运行脚本前仅将该 `bin` 目录加入当前 PowerShell 会话的 PATH。运行实例的配置以 SQL 查询为准。

```powershell
$pgBin = Read-Host '实际 PostgreSQL 16 bin 目录'
$env:Path = "$pgBin;$env:Path"
psql --version
```

```powershell
$psql = (Get-Command psql.exe).Source
$dbAddress = '127.0.0.1'
$dbPort = Read-Host '实际 PostgreSQL 端口'
Test-NetConnection $dbAddress -Port $dbPort
$adminRole = Read-Host '已获授权的管理角色'
& $psql -X -h $dbAddress -p $dbPort -U $adminRole -d postgres -W
```

使用已知管理凭据交互登录。如果凭据未知，请向实例管理者申请专用数据库。也可以在 pgAdmin 的 Register Server 中填写相同的主机、端口、维护库、角色和密码，在 Query Tool 中运行下面的查询。

```sql
SELECT version(), current_setting('server_version_num'), inet_server_addr(), inet_server_port();
SHOW server_version;
SHOW port;
SHOW listen_addresses;
SELECT current_database();
SELECT rolname, rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls
FROM pg_roles WHERE rolname = 'contentionguard';
SELECT datname, pg_get_userbyid(datdba) AS owner FROM pg_database WHERE datname = 'contentionguard';
```

## 创建项目专用空库

仅在连接到预期的 16.x 实例并确认目标对象缺失后，执行该对象对应的命令。已有同名角色或数据库时，先核对用途、角色权限、数据库所有者及项目访问权。遇到归属不明或配置不匹配时，请联系实例管理员。下面是 psql 交互命令，逐行执行。`\password` 会提示输入两次新角色的密码。CREATE DATABASE 使用 psql 默认的自动提交。

```text
CREATE ROLE contentionguard LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
\password contentionguard
CREATE DATABASE contentionguard OWNER contentionguard;
\q
```

pgAdmin 也可在 Login/Group Roles 新建可登录的普通角色，在 Databases 中创建由该角色拥有的空库。只对新建项目角色设置凭据。

```powershell
& $psql -X -h $dbAddress -p $dbPort -U contentionguard -d contentionguard -W `
    -c 'SELECT current_database(), current_user, inet_server_addr(), inet_server_port()' `
    -c 'SELECT 1'
```

在项目根目录的 `.env` 填入实际 `DB_PORT` 和项目角色的 `DB_PASSWORD`，使用 UTF-8 保存。密码是等号后的字面值。启动 Server 后运行 `scripts/start-client.ps1 ready`。READY 表明服务端已经从 HikariCP 借出连接并经 pgJDBC 成功执行 `SELECT 1`。`scripts/smoke.ps1` 还使用 psql 独立核对服务端主版本、实际地址、端口和项目凭据。

## Phase 1 初始化

`init-db.ps1` 使用本地配置指向的 PostgreSQL 数据库。每次运行都会替换 `public` 下四张核心表及其中的数据。请在项目开发库使用。删除、建表和填充种子在同一事务内执行，SQL 报错时事务回滚。

```powershell
.\scripts\init-db.ps1 -Seed SchemaOnly
.\scripts\init-db.ps1 -Seed example
.\scripts\init-db.ps1 -Seed demo
```

按用途选择一个模式。`SchemaOnly` 是默认值。两套种子均以 `Asia/Shanghai` 日期 T 生成窗口 `[T-1 00:00, T+8 00:00)`，省略 `-BaseDate` 时取上海当天。Example 保留 C01 注册入口，Demo 预置正式演示账号及 A501。[项目种子与测试来源](../docs/PROJECT_CONTEXT.md)

构建并启动 Java Server 后运行 `scripts/test.ps1 -Integration`。数据库测试连接真实 PostgreSQL，逐用例在独立事务 Schema 中加载相同的 DDL 和种子文件，连接关闭时回滚。HTTP 测试同时覆盖独立 CLI。
