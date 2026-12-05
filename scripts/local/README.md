# 本地运行（macOS / Linux）

Windows 用 `scripts/*.ps1`；本目录是等价的 bash 版本（问题 C-1 / C-2 / C-3）。

## 本机支付模拟

Cregis BEP20 提现和 AllPay 收付款的隔离验收，见[本机支付模拟](payment-simulators.md)。

## 前置

- JDK 17、Maven、MySQL 8.4 客户端与服务、Redis（均监听 127.0.0.1）。
- 机密放在仓库外、权限 600 的文件里，默认 `~/.nexion-local.env`（可用环境变量 `NEXION_LOCAL_ENV` 指定），至少包含：
  `NEXION_DB_URL`、`NEXION_DB_USERNAME`、`NEXION_DB_PASSWORD`、`NEXION_FINANCE_DATA_KEY`、`NEXION_JWT_SECRET`、`NEXION_ADMIN_MFA_ENCRYPTION_KEY`。
- 工具不在 PATH 上时，在同一文件里设 `JAVA_HOME`、`MYSQL_HOME`、`MAVEN_HOME`。

曾运行旧版 `3dc5196e` 的本地库在升级客服资金读取函数时需要 Python 3.9 或以上。Bash 使用 `python3`，Windows 使用 `python`。如旧脚本执行中断，使用原安装用户和该库对应的私有回执重新运行。回执缺失或与数据库不符时，先从原安装用户的备份恢复。详见 [H4 下线 PRD](../../docs/PRD/H4-持仓类活动下线-20261104.md)。

## 从空库开始

```bash
scripts/local/bootstrap_db.sh --baseline     # 建库 + seed，再跑启动迁移链（含空库前置）
scripts/local/set_superadmin_password.sh     # 设置 superadmin 随机密码（只显示一次）
scripts/local/start_backend.sh               # 每次启动前会重跑幂等迁移，然后以 dev 配置在 8110 端口启动
```

以后启动只需 `scripts/local/start_backend.sh`。

### 部署存储时区

- 生产使用 `NEXION_TIME_STORAGE_ZONE=Asia/Shanghai`。新库首装的 LEGACY 和 GROWTH_TEAM 现行业务日历均为越南时间。按越南零点切日时，MySQL 的北京时间墙钟是 01:00。已有库继续读取其原有日历版本。
- 自定义 JDBC URL 使用 `connectionTimeZone=Asia/Shanghai`。后端启动自动设置 JVM 默认时区及连接池的 MySQL 会话时区，Bash 首装和 PowerShell 启动迁移也初始化 MySQL 会话。JST、UTC 等宿主的 JVM 默认时钟和迁移会话同样按部署配置设置。
- 建议将服务器 `TZ`、JVM `-Duser.timezone` 和 MySQL `default-time-zone` 与部署时区对齐，便于查看服务日志和使用独立数据库客户端。这三项均为可选项。
- 当前 PC、App 和 Lite 客户端只支持北京时间存储。任何启用越南存储的部署都必须先完成 App 和 Lite 的 `src/api/server-time.ts`、PC 的 `support-analytics-client`、`h-client`、`g3-client` 和 `user360-client`、D1 签名对账及归档证明的兼容适配。已有库切换存储时区还需要独立的数据迁移。

用于客服资金统计的 TEST 副本需要完整的 MySQL 备份。逻辑导出沿用受管备份的 `--routines --events --triggers`，还原时保留原执行者、触发器顺序和受限账号的授权。恢复后用应用数据库账号执行 [客服验收库前置检查](check_support_analytics_restore.sql)，`funds_ready` 和 `rules_ready` 均为 `1` 时进入业务验收。已有库从对应备份恢复 `nx_support_rules.id=1` 的原版本与运营配置。全新空库按 S3 初始化该行。首份客服统计快照发布后，用授权客服查询并核对所选客户的钱包余额。

### 空库为什么需要额外步骤（C-1）

Bash 直接读取 PowerShell 的 `$migrations` 清单，新增启动必需的迁移应按依赖顺序登记在该清单。

启动迁移链（`apply_startup_schema_migrations.ps1` 中的清单）默认面对一个长期存在的开发库：部分迁移依赖清单之外的历史迁移建的表、运行时才建的客服表。`scripts/fresh_db/` 补上这些前置：

| 文件 | 作用 |
|---|---|
| `prereqs.txt` | `启动迁移|前置文件`：在指定启动迁移之前先执行的结构（只建表，不含历史种子数据） |
| `post.txt` | 启动链之后补建应用仍在查询的表，并执行依赖这些后置表的迁移 |
| `skip.txt` | 业务数据还不存在时跳过的迁移：只含数据断言（如要求商品 `stellarbox-s1` 已存在）。第三列是补跑条件，在后台建好该数据后，下次运行 `bootstrap_db.sh` / `start_backend.sh` 会自动执行 |

这些步骤须可重复执行；历史数据修复只处理仍满足修复条件的记录。

### D6 汇率配置初值

`post.txt` 登记的 `fresh_db/06_d6_fx_quote_config.sql` 在启动迁移链之后补齐 D6 必需的 `VND_USDT` 单例。表由 `prereqs.txt` 中的越南支付 DDL 前置创建；后置步骤只在主键缺失时插入原历史迁移的安装初值：基础汇率 26000、买入价差 1.50%、锁价 30 分钟、版本 0。已有运营值、版本、更新时间及软删除记录均保留，不会在启动时重置。该值是安装初值，后续汇率维护继续使用原 D6 权限、版本和审批流程。

空库安装验收应在人工测试准备前，用有权管理员读取 `GET /api/admin/finance/fx-quote` 并核对该单例；已有配置重跑前后逐字段对照。该后置只补 D6，不恢复其他历史业务种子，也不属于受管发布的 `scripts/migrations` 目录。详见 [D6 空库初始化 PRD](../../docs/PRD/D6-空库汇率配置初始化-20261109.md)。

### D5 提现 canonical 配置

`post.txt` 同时执行 `fresh_db/07_d5_withdrawal_config.sql`，只补缺失的每日次数 2、余额比例 0.80、历史费用率 0.02、费用下限 0.50／上限 20.00 USDT、聚合版本 1，以及明确关闭的 TRC20／ERC20 配置开关。六项数值来自原 D5 迁移；新空库没有已批准的默认开通证据时不自动打开通道。已有 BEP20、费用、运营值、状态和软删除行均不由该文件覆盖，后续开通仍沿原 D5 审批和服务商／资金闸规则。

D5 还依赖 H1 当前节奏：启动链已有 24 个月八拨盘，但未找到 `H1.rhythm.totalMonths`、`H1.rhythm.currentMonth`、`H1.rhythm.phaseProgressPct`、`growth.phase.current` 的初始化 INSERT，不能由旧代码中的展示默认值推断初态。本次不补 H1；完整服务验收前须核实其真实配置。分别验证新空库整链调用和单独重跑新增 D5 文件的原值保留；旧启动迁移自身的元数据 UPDATE 不属于新增补种的保留承诺。详见 [D5 空库初始化 PRD](../../docs/PRD/D5-空库提现参数初始化-20261109.md)。

## 首次登录后

- **超管 MFA**：首次登录要求绑定一次性验证码（TOTP），请保存密钥。
- **账号治理**：系统要求至少 2 名有效超级管理员；只有 1 名时，只能先创建第 2 名超管，之后才能创建其他账号或重置密码（错误码 `ADMIN_GOVERNANCE_RECOVERY_ONLY`）。新账号的密码由系统生成临时密码，不能由操作人指定。
- **F4 领导奖金池**：空库里的配置是 `__UNCONFIGURED__` 占位，结算调度保持关闭，日志提示"not configured yet"；在 F4 页面填入经审计的配置后自动启用。
