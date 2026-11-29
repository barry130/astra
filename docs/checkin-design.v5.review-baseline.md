# Astral 定时任务中心与自动签到插件详细设计

> 版本：v5 · 详细设计；日期：2026-11-16。
> 状态：待实施。本文描述拟建设的系统，代码、数据库迁移、页面及第三方站点适配均未因本文而实现。
> 仓库核对基线：`527bc76f32a9e8e63c22d20b85471f494e57d599`。
> 本轮交付范围：完善设计文档。实施、提交、部署与运行验收分别进行。

## 目录

1. [需求、范围与设计决策](#requirements)
2. [模块架构与仓库集成](#architecture)
3. [领域模型与配置归属](#domain)
4. [时间、Cron 与触发器](#scheduling)
5. [执行状态机与并发](#execution)
6. [事务、租约与故障恢复](#recovery)
7. [重试、超时、取消与熔断](#policies)
8. [签到流水线与结果判定](#checkin)
9. [Cookie 与设备码授权](#authentication)
10. [代理池与出站请求](#proxy)
11. [数据库详细设计](#database)
12. [服务与扩展接口](#services)
13. [管理 API 与请求合同](#api)
14. [后台页面与交互](#ui)
15. [权限、凭据与审计](#permissions)
16. [通知、监控与统计](#observability)
17. [保留策略与运行管理](#operations)
18. [实施顺序与验收矩阵](#acceptance)
19. [容量目标与配置清单](#capacity)
20. [版本修订及依据](#references)

<a id="requirements"></a>
## 1. 需求、范围与设计决策

### 1.1 已确认需求

| 编号 | 需求 | 本设计中的交付定义 |
| --- | --- | --- |
| R01 | 完整的定时任务能力，Cron 为基本能力 | 独立任务中心，持久任务定义、触发器、执行实例、执行尝试、日志与监控；支持时区、漏触发、重试和恢复 |
| R02 | 拆成 `astral-job` | 新增通用 Maven 模块；签到只是其一个业务处理器；调度器及管理接口独立于签到插件 |
| R03 | 登录触发签到 | 明确目标站的登录动作与成功验证，不把“会话有效”直接视为“今日已签到” |
| R04 | 退出后重新登录触发签到，可涉及第三方认证 | 支持重登录流水线和可重新获取会话的适配器；重新授权期间有持久等待态 |
| R05 | 点击按钮触发签到 | HTTP 明确请求动作或独立浏览器上下文执行真实点击，随后验证结果 |
| R06 | 人工首登保存 Cookie、Provider 设备码流程都支持 | Cookie 导入与 RFC 8628 两条完整路径；Provider 授权与目标站会话交换分层 |
| R07 | 多账号出口配置只留代理池标识及分组 | 账号使用 `useProxyPool` 与 `proxyGroupId`；账号表无固定出口 IP、独立代理 URL |
| R08 | 熔断阈值及日志保留可自定 | 全局默认与任务覆盖；明确零值、继承、永久保留及修改后生效语义 |
| R09 | 当前先交详细设计 | 本文提供模型、算法、接口、交互、异常处理及实施验收依据 |

### 1.2 本版设计取舍

- 使用 PostgreSQL 持久化调度状态、待执行记录和跨节点协调；Spring `CronExpression` 负责时间表达式解析。`@Scheduled` 只负责周期唤醒扫描器。
- 任务配置与业务配置分离。通用内核持有 Cron、重试、并发、熔断和保留策略；签到插件持有站点、账号、会话、步骤与代理。
- 一份签到账号配置对应一个 `job_definition`。同一站点的多账号通过批量配置和筛选管理；每个账号独立失败、重试、暂停和统计。
- 签到插件支持 HTTP 和浏览器两种执行能力。浏览器部署是独立能力，页面呈现当前是否可用。
- 确定纳入 Cookie 和设备码两种授权方式。用户名密码步骤作为站点适配能力；私有扫码授权保留扩展接口，具体 Provider 适配单独列验收项，不宣称所有平台已支持。
- 通用任务只调用已注册的 `JobHandler`。管理表单配置参数，不接受任意 Java 类名、Shell 命令或动态代码。
- 单机与多实例使用同一持久协议。首版无分片广播、多上游 DAG 汇合、跨地域主主调度及通用脚本运行平台。

以上技术取舍是本版方案建议；用户已确认的产品要求见 §1.1，二者分开记录。

### 1.3 关键正确性约束

1. 触发时间推进与执行实例生成在同一数据库事务中完成。
2. 一次触发、一次执行尝试和一次业务签到使用不同身份；重试不会制造新的“当日成功”。
3. 本地数据库可去重，外部网站副作用按“可能重复、结果可能未知”设计；成功结果必须有目标站证据。
4. Cookie 的作用域、目标站账号身份、业务日期和代理链路均参与执行前校验。
5. 暂停、禁用、熔断、等待授权各有独立状态和恢复规则。
6. 运行中任务使用配置快照；撤销凭据、禁用账号等即时控制在每次外部动作前复核。

<a id="architecture"></a>
## 2. 模块架构与仓库集成

### 2.1 逻辑架构

```mermaid
flowchart TB
    UI[任务中心与签到管理页面] --> API[astral-server 管理接口]
    API --> JOB[astral-job 通用任务服务]
    UI --> CAPI[签到插件管理接口]
    CAPI --> CHECKIN[astral-plugin 签到业务]
    CHECKIN --> JOB
    JOB --> REG[JobHandlerRegistry]
    REG -. SPI 调用 .-> SIGNIN[SigninJobHandler]
    SIGNIN --> SESSION[会话服务与 Provider 适配器]
    SIGNIN --> RUNNER[HTTP / 浏览器步骤执行器]
    RUNNER --> EGRESS[代理选择与目标访问控制]
    JOB --> DB[(PostgreSQL)]
    CHECKIN --> DB
    JOB --> OUTBOX[事务事件箱]
    OUTBOX --> BRIDGE[宿主通知桥接]
    BRIDGE --> NOTIFY[现有 NotifyPublisher]
```

虚线表示运行时接口回调，不产生内核对签到插件的编译依赖。

### 2.2 Maven 与包职责

| 模块 | 负责内容 | 依赖约束 |
| --- | --- | --- |
| `astral-job`（拟新增） | 任务 API、调度计算、状态机、持久协调、执行器、资源额度、熔断、清理、事件箱 | 依赖 `astral-common`、`astral-dao` 及已有基础库；不依赖 `astral-plugin` 或签到实体 |
| `astral-dao` | 生成的 `job_*` 宿主实体与对应基础 Mapper | 维持现有生成和扫描方式，不反向依赖业务模块 |
| `astral-schema` | `job_*` 表的唯一 JSON 元数据 | 依现有 codegen 规则产出宿主实体 |
| `astral-plugin` | `com.astral.checkin` 业务包、HTTP/浏览器适配、会话、代理池、插件页面导航 | 显式依赖 `astral-job`；插件表元数据放本模块 |
| `astral-server` | `/api/v1/admin/job/**` Controller、宿主桥接、应用装配、Flyway | 组合 job、plugin、system；不把通用接口放到 checkin 路由下 |
| `astral-system` | 已有配置、字典、权限、消息规则及渠道投递 | 通过宿主桥接复用；内核无需调用签到业务类 |
| `astral-front` | 任务中心、签到业务页和共享配置组件 | API 请求经现有 axios 出口；新增 UI 沿用 shadcn/ui |

拟新增包：`com.astral.job.api/schedule/service/executor/recovery/policy/outbox`。具体 Mapper 放置遵循宿主现有生成策略；job 模块新增的自定义 SQL 通过明确 Mapper 扫描注册。

实体 ID 继续由宿主 `SequenceMetaObjectHandler` 填充。内核运行时依赖宿主完成序列能力装配，不以手工调用发号器代替自动填充。

### 2.3 独立任务中心

- 页面建议 `/dashboard/job`；通用 API `/api/v1/admin/job/**`。
- 签到页面建议 `/dashboard/plugin/checkin`；业务 API `/api/v1/admin/plugin/checkin/**`。
- 任务中心可按 `handlerType`、`ownerNamespace` 筛选；签到页面跳转到对应执行详情。
- 禁用签到插件后，其他 Handler 的调度照常工作。签到任务保留配置与历史，新增执行被业务可用性检查阻止。
- 通用菜单通过宿主菜单注册方式接入；签到导航通过实际插件导航 SPI 接入。两种菜单都依据接口权限控制。

### 2.4 引擎选择理由

本方案选择 PostgreSQL 队列加 `CronExpression`，主要因为需要把“产生执行”“配置版本”“业务等待”“外部结果未知”和已有事务体系组合。相应代价是自行实现并验证漏触发、租约、争抢、清理与监控，测试清单见 §18。

Quartz 也能承担持久触发与集群协调，但仍需要独立的业务执行账本和会话流程；若后续改用 Quartz，只替换 `TriggerPlanner/TriggerDispatcher`，本设计中的业务身份、执行状态、凭据及 API 合同保持稳定。表数量不作为选择引擎的依据。

### 2.5 已核对的仓库接入点

- 权限扩展来自 [PermissionProvider](../astral-plugin-api/src/main/java/com/astral/plugin/api/PermissionProvider.java#L31)，导航来自 [PluginFrontendExtension](../astral-plugin-api/src/main/java/com/astral/plugin/api/PluginFrontendExtension.java#L5)。`CheckinPlugin` 应分别实现实际 SPI，不把 `getPermissions()` 写成导航接口的方法。
- [SequencePlugin](../astral-sequence/src/main/java/com/astral/sequence/plugin/SequencePlugin.java#L98) 从已加载 schema 的 INPUT 主键推导 `{table}_id`；无需不存在的 `getSequenceBizKeys()` 扩展。
- [SchemaCodeGenerator](../astral-schema/src/main/java/com/astral/schema/SchemaCodeGenerator.java#L111) 当前时间类型导入以 LocalDate/LocalDateTime 为主；SQL 映射未提供 TIMESTAMPTZ，未知类型会回退到字符串。因此本版按 §11.1 明确 UTC TIMESTAMP 合同。
- 通知事件依据 [NotifyEventRegistry](../astral-system/src/main/java/com/astral/system/notify/NotifyEventRegistry.java#L38) 登记，发布依据 [NotifyPublisher](../astral-system/src/main/java/com/astral/system/notify/NotifyPublisher.java#L58) 的现有方法。事件与站内消息继续使用宿主统一存储。
- 当前仓库尚无网络代理池实体、Service 或表；本设计中的代理组、节点和粘性记录均属新增内容。现有上传回执中的 proxy 命名不作为可复用代理池。

<a id="domain"></a>
## 3. 领域模型与配置归属

### 3.1 四层任务对象

| 对象 | 生命周期 | 示例 |
| --- | --- | --- |
| Definition（任务定义） | 长期存在，可启停、修订、归档 | “站点 A／账号 B 每日签到” |
| Trigger（触发器） | 属于 Definition，可多个 | 每日 08:30、周末 09:00、指定日期执行 |
| Execution（执行实例） | 一次计划或人工触发 | 2026-11-16 08:30 的这一次任务 |
| Attempt（执行尝试） | 实际领取并执行一次 | 首次超时后，第二次尝试 |

`executionId` 是日志和人工操作主键；`attemptNo` 从 1 递增；`operationId` 是对外动作身份；`businessKey` 用于业务去重。

### 3.2 任务与账号映射

一个 `checkin_account` 关联一个 `job_definition`，其中 `handler_type=CHECKIN`、`owner_namespace=checkin`、参数只存 `accountId` 与工作流引用。内核不解释账号字段。

创建账号及其任务定义在一个事务中完成，默认 `DRAFT`；凭据验证、工作流发布和触发器验证完成后启用。批量给站点账号应用调度设置时：

1. 展示目标账号及当前配置版本差异。
2. 请求携带每个目标的 `expectedVersion`，最多 100 个账号一批。
3. 按 ID 固定顺序锁定任务定义，整批校验并提交；任一冲突则整批回滚并返回冲突账号。
4. 修改只影响提交后的新实例；已有实例保留原快照，可由管理员另行取消。

站点默认策略只是创建/批量配置的模板，不在运行时被内核隐式读取。由此保证 `astral-job` 独立。

### 3.3 配置层级

| 配置 | 归属及合并规则 |
| --- | --- |
| 全局扫描、线程/浏览器并发、租约、保留默认值 | 宿主系统配置中的 `job.*` 键；通过 job 专用服务校验和批量更新 |
| Cron、时区、漏触发、截止时间 | `job_trigger`，修改增加 `schedule_version` |
| 重试、执行超时、并发、优先级、熔断、保留覆盖值 | `job_definition`；`null` 表示继承全局默认 |
| 站点时区、每日重置时间、成功验证、工作流 | `checkin_site` 与已发布工作流版本 |
| 授权方式、凭据版本、是否启用代理及分组 | `checkin_account` |
| Provider 端点、Client、Scope、能力 | Provider 配置和注册适配器 |

实例生成时保存合并后的策略快照及版本；凭据只保存引用和版本，不放入明文快照。全局参数变更记录影响范围，运行中实例不被无提示重写。

### 3.4 三种去重身份

- **调度去重**：`trigger:{triggerId}:{scheduleVersion}:{scheduledForUtc}`，相同计划时刻只生成一个实例。
- **人工请求去重**：`manual:{definitionId}:{requestId}`；相同请求及相同参数返回已有实例，相同键不同参数返回冲突。
- **业务去重**：`checkin:{siteId}:{accountId}:{businessDate}`；只有目标站验证成功才记入当日成果表。

重试保持 `executionId` 与业务键，新增 Attempt。已终结失败后的“重新执行”创建新 Execution，并记录 `retryOfExecutionId`；仍查询相同业务日期的成果，避免重复领取。

<a id="scheduling"></a>
## 4. 时间、Cron 与触发器

### 4.1 时间基础

- 绝对时刻统一按 UTC 持久化；HTTP 返回 ISO 8601 带偏移的时间。
- 计划时区使用 IANA 标识，例如 `Asia/Shanghai`，与浏览器本地时区分别显示。
- `scheduledFor` 是计划时刻，`availableAt` 是允许进入执行池的时刻，`startedAt` 是实际启动时刻。
- 业务日期由目标站 `businessTimezone` 和 `dayResetAt` 计算；跨午夜重置例如 04:00 时，当地 03:59 仍属前一业务日。
- 所有实例保存业务日期、该日开始和结束的绝对时刻；重试沿用该日期。超过业务日结束则按过期处理，不向昨天补记今天的奖励。

### 4.2 支持的触发器

| 类型 | 参数 | 语义 |
| --- | --- | --- |
| `CRON` | `expression/timezone` | 计算日历时刻；必选基本能力 |
| `FIXED_RATE` | `intervalSeconds/anchorAt` | 计划时刻固定为 `anchor+n×interval`，不跟随执行时长漂移 |
| `FIXED_DELAY` | `delaySeconds` | 前一实例最终终结后再等待指定秒数；等待授权/结果未知期间不产生下一实例 |
| `DAILY_WINDOW` | `startLocalTime/endLocalTime/timezone` | 每个允许日期在窗口内选取一次执行时刻并持久化 |
| `ONCE` | `runAt` | 指定绝对时刻执行一次，生成后标记触发器完成 |
| `DEPENDENCY` | `upstreamDefinitionId` | 上游成功终结事件触发一次；多个触发器按 OR 独立触发 |

人工执行直接调用触发服务，不必创建永久的 MANUAL 触发器。依赖触发首版只接收单上游成功事件；建边时检查同命名空间、可见权限与环路，上游事件 ID 参与去重，不以日志轮询生成下游。

### 4.3 Cron 合同

标准存储采用 Spring 六段：`秒 分 时 日 月 周`。界面兼容常见五段输入，服务端在前面补 `0` 并返回规范化表达式。七段年份表达式返回字段校验错误，改由起止日期限定。

| 输入/规范化表达式 | 含义 |
| --- | --- |
| `30 8 * * *` → `0 30 8 * * *` | 每天 08:30 |
| `0 */30 * * * *` | 每半小时 |
| `0 0 9 * * MON-FRI` | 周一至周五 09:00 |
| `0 0 9 L * *` | 每月最后一天 09:00 |

周字段采用 Spring 语义，推荐英文星期名。保存与预览共用同一解析器，不用前端另一套解析器推导时间。

预览返回未来 10 次的 `scheduledForUtc/localTime/offset`，附过滤日历原因、随机窗口是否已固定及配置版本。查询最多扫描 400 个候选或未来 5 年；解析器确认没有后继时返回 `NO_NEXT_FIRE`，仅耗尽查询预算时返回 `PREVIEW_LIMIT_REACHED` 与已找到的结果，不把有界搜索未找到误判为永远不执行。

夏令时规则固定为：不存在的本地时间跳过；重复本地时间只取较早偏移的一次。时间计算层显式应用该规则，实施测试验证，不能只依赖库默认行为猜测。变更时区从提交时间起重新计算，历史实例保留原时区快照。

### 4.4 每日窗口与抖动

`DAILY_WINDOW` 首版要求开始时间早于结束时间，跨午夜需求通过两条触发器表达。随机值在当天第一次规划时生成并存入触发器的下一次时刻；重启和预览复用已存值。同一业务日的多触发仍由业务成果去重。

Cron 的 `jitterSeconds` 默认 0，用户开启后才加入 `0..jitterSeconds` 的延迟。随机延迟只改变 `availableAt`，不改变计划去重键；上限裁剪至执行有效期和下一计划点之前，不把当日签到推到次日。

### 4.5 日历

通用日历由 `job_calendar/job_calendar_date` 管理，支持星期排除、指定日期排除和指定日期强制允许。日期例外优先于星期规则；“补班日是否执行”按导入记录与用户选择处理，不靠“周末等于节假日”推断。

触发器引用日历及版本。修改日历重算尚未产生的触发；已入队实例保持快照。批量取消受影响实例提供单独操作。日历导入先预览重复日期与变更清单，再整批保存。

### 4.6 Misfire 与有效期

扫描超过 `scheduledFor + misfireGraceSeconds` 才算漏触发。实例已入队但执行池忙属于队列延迟，不重复进入漏触发逻辑。

| 策略 | 具体行为 |
| --- | --- |
| `SKIP` | 记录漏触发范围及数量，推进到下一未来时刻 |
| `FIRE_ONCE` | 多次漏触发合并一次，记录最新漏掉的计划时刻及 `missedCount`，以后恢复原节奏 |
| `CATCH_UP` | 按原计划顺序补入，最多 `catchUpLimit` 次并有 `catchUpAgeLimit`；超出部分明确标记跳过 |

通用默认 `SKIP`。签到模板建议 `FIRE_ONCE`，且只在原业务日有效期内执行；跨日漏签只留下漏签记录。`FIXED_DELAY` 不补造等待期间的虚构计划点。计划有效期、日历过滤和暂停优先于补跑。

旧版 `RUN_ONCE/RESCHEDULE_NOW` 合并为含义确定的 `FIRE_ONCE`。若用户主动“从现在重置间隔”，使用专门的 trigger reset 操作，增加计划版本并重置 anchor，明确区别于 misfire。

### 4.7 修改、暂停与删除

- 保存配置使用 `expectedVersion`；版本冲突返回当前版本及冲突字段提示。
- 暂停定义阻止产生和领取新实例；默认保留待跑实例并标为 `BLOCKED(PAUSED)`，运行中实例继续。界面另提供“暂停并请求取消运行实例”。
- 恢复时对过期实例先终结为 `SKIPPED(EXPIRED)`，有效实例重新就绪；暂停期间的计划按所选 misfire 策略处理。
- 禁用/删除触发器不删除历史。任务归档后停止所有新触发并保留审计；有活跃实例时先排空或取消，未确认停止的执行显示状态。
- `DEPENDENCY` 的成功含 `SUCCESS` 与 `ALREADY_DONE`，失败、取消、跳过均不触发下游；事件重复投递不重复入队。

<a id="execution"></a>
## 5. 执行状态机与并发

### 5.1 状态定义

Definition：`DRAFT / ACTIVE / PAUSED / ARCHIVED`。

| Execution 状态 | 含义 | 后续动作 |
| --- | --- | --- |
| `READY` | 等待到期/领取 | 领取后 RUNNING |
| `RUNNING` | 有有效租约的 Worker 正在执行 | 成功、失败、等待或取消 |
| `RETRY_WAIT` | 已判定可重试，等待退避时刻 | 到期回 READY |
| `WAITING_AUTH` | 等待人工导 Cookie 或完成授权 | 授权完成且未过期回 READY |
| `BLOCKED` | 被暂停、熔断、资源或插件状态阻挡 | 条件解除并未过期回 READY |
| `UNKNOWN` | 外部副作用可能已成功，结果待核 | 查询对账或人工核验 |
| `SUCCEEDED` | 已验证成功 | 终态；outcome=SUCCESS/ALREADY_DONE |
| `FAILED` | 已确认失败且无剩余自动重试 | 终态 |
| `TIMED_OUT` | 已确认执行停止且超时 | 终态 |
| `CANCELLED` | 已确认停止且无待核副作用 | 终态 |
| `SKIPPED` | 过期、并发跳过、日历等明确原因 | 终态，不计失败 |

Attempt 记录每次实际开始后的 `RUNNING/SUCCEEDED/FAILED/TIMED_OUT/CANCELLED/LOST/UNKNOWN`。等待人工授权期间释放执行线程与普通额度；恢复时创建下一 Attempt，不让工作线程阻塞等待用户。

```mermaid
stateDiagram-v2
    [*] --> READY
    READY --> RUNNING: claim 与额度成功
    READY --> BLOCKED: 运行条件变化
    BLOCKED --> READY: 条件恢复
    RUNNING --> RETRY_WAIT: 可重试且无未知副作用
    RETRY_WAIT --> READY: 退避到期
    RUNNING --> WAITING_AUTH: 需要人工授权
    WAITING_AUTH --> READY: 授权完成且仍有效
    RUNNING --> UNKNOWN: 请求结果或停止结果不确定
    UNKNOWN --> SUCCEEDED: 查询确认已成功
    UNKNOWN --> READY: 核实未执行且允许重试
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    RUNNING --> TIMED_OUT
    RUNNING --> CANCELLED
    READY --> SKIPPED: 过期或并发跳过
```

### 5.2 并发策略

| 策略 | 同一任务已有活跃实例时 |
| --- | --- |
| `SERIAL` | 新实例排队，按计划时间执行；默认策略 |
| `SKIP_IF_RUNNING` | 新实例落记录后终结为 SKIPPED，不悄悄丢弃 |
| `PARALLEL` | 允许至 `maxParallel`，受全局与资源限制 |
| `REPLACE` | 对旧实例发取消请求；确认旧实例终止且无 UNKNOWN 动作后新实例才启动 |

签到同一账号无论任务策略如何，始终使用独占 `checkin:account:{id}` 资源。不同账号可以并行，仍受同站点、同 origin 及浏览器总量限制。

人工执行遵循相同资源与幂等约束；“立即执行”仅表示立即排队，返回 `executionId`。超时和取消请求只记录请求，不伪装为已经停止。

### 5.3 资源额度与优先级

- 用 `job_resource` 定义全局 HTTP/浏览器、Handler、任务、站点和账号额度；`job_permit` 记录已领取额度。
- 按固定资源键顺序锁父行，核对有效 permit 数量后整体取得额度，部分失败整体回滚。
- 待执行排序：先过滤 `availableAt <= now`，再按有效优先级降序、计划时间升序、ID 升序；默认 0～9。
- 等待超过可配置 aging 阈值后逐级提升有效优先级，封顶 9，防止低优先级永久饥饿。
- 降低并发上限不强杀现有运行，新领取等待到占用低于新上限。扩容立即可见。

<a id="recovery"></a>
## 6. 事务、租约与故障恢复

### 6.1 触发实例化事务

扫描器每轮查询有界候选列表，每个触发器按以下次序完成短事务：

1. 锁定任务定义与触发器，复核启用状态、计划版本及 `nextFireAt`。
2. 用数据库当前时刻计算允许生成的计划点和 misfire 处理。
3. 合并策略，冻结工作流版本与非敏感业务参数，生成去重键。
4. 插入 `job_execution`；唯一键冲突时读取已有实例，不重复发出任务。
5. 在同一事务内更新 `nextFireAt`、累计漏触发摘要及计划游标。
6. 提交后实例对消费者可见。事务失败则实例和游标同时回滚。

可以用 CAS 辅助版本校验；“先推进计划，事务外再插队列”不属于本设计。大批补跑分批处理，每批仅推进已完成持久化的范围。

### 6.2 领取与续租

Worker 先只读获取少量候选 ID，再按 §6.5 锁定所需父行和资源，最后对候选 Execution 使用 `FOR UPDATE SKIP LOCKED` 并复核状态。不能先锁 Execution 再回取资源父行。该 SQL 只避免数据库争抢，不表示外部动作只执行一次。

领取事务：锁定必要父行并复核运行条件 → 按序锁资源父行 → 锁候选 Execution → 校验资源余额 → 条件更新为 RUNNING 并 `ownerEpoch+1` → 新建 Attempt 取得自动填充 ID → 写资源 permit 与 `leaseUntil`。全部提交后才开始外部调用；候选失效或资源不足时整笔领取回滚。

建议初值：租约 60 秒，10 秒续约；二者可配并强制 `leaseSeconds >= 3 × heartbeatSeconds`。Worker 身份使用每次启动新生成的 UUID，主机名/PID仅作展示。租约使用数据库时间，避免节点时钟差参与抢占判定。

后续运行、续租、日志关联和结果写回都带 `executionId + ownerEpoch + ownerId`。旧 Worker 的 epoch 失效后，写回影响行数为 0，随后停止新增动作。外部目标若不识别 fencing token，旧 Worker 已发出的网络请求仍可能完成。

### 6.3 外部动作账本

签到登录、退出、提交签到等可能产生副作用的步骤，在发送前提交 `checkin_operation(PREPARED)`，记录 operationId、业务键、请求摘要哈希及目标身份；不记录秘密正文。

发送前更新为 `SENT`。返回后根据响应与结果探测写 `CONFIRMED_SUCCESS / CONFIRMED_FAILURE / UNKNOWN`。进程在发送与记录之间退出时，恢复器把 PREPARED/SENT 一并当作可能发送处理，不以本地状态断言远端未执行。

目标站有原生幂等键时传同一个 operationId；没有时先查询签到结果。查询不可判定则保持 UNKNOWN，并占用账号的隔离 permit，等待核验；其他账号继续执行。

### 6.4 恢复分类

| 中断位置 | 恢复行为 |
| --- | --- |
| 实例化事务提交前 | 原游标仍在，下一轮重新计算 |
| 提交后尚未领取 | READY 记录被其他 Worker 领取 |
| 领取后尚无外部动作 | 原 Attempt 标 LOST；确认旧执行能力终止后允许重试 |
| 已产生 PREPARED/SENT 动作 | 进入 UNKNOWN，先对账，避免直接再提交 |
| 外部已成功，本地成功事务未提交 | 查询远端后补记成果与成功；沿用原 operationId |
| 成功落库，通知尚未发出 | outbox 补发通知，不重新执行签到 |
| 已发取消，Worker 失联 | 标记停止待确认；隔离受影响资源，不立即运行 REPLACE |
| Provider 已轮换 refresh token，本地尚未保存 | 按 Provider 可恢复能力处理；否则要求重新授权，不无限重放旧 token |

数据库事务保证内部状态一致性；对外效果的最终准确性依赖幂等接口、可查询结果或人工核验。

### 6.5 锁顺序与事务边界

跨对象写入的共同顺序为：命名空间依赖图协调锁（仅改依赖边时）→ 按 ID 排序的任务定义 → 触发器 → 签到站点 → 账号 → 按键排序的资源父行 → Execution → Attempt → 动作/日成果 → outbox。每条事务只取需要的子集，处理器不得先持有后位锁再回取前位锁。依赖边的增删和成环校验在同一图协调锁内进行，避免两条并发变更各自通过校验却合成环路。

租约续期采用携带 epoch 的条件更新，不反向获取配置锁。授权服务按账号 → 授权尝试顺序保存，再通过提交后的持久事件唤醒任务。HTTP、浏览器动作、Provider 轮询都在数据库事务外进行。

<a id="policies"></a>
## 7. 重试、超时、取消与熔断

### 7.1 错误分类

| 类别 | 例子 | 自动处理 |
| --- | --- | --- |
| `TRANSIENT_BEFORE_SEND` | DNS 临时失败、连接建立前失败 | 有剩余次数时退避重试 |
| `RATE_LIMITED` | 目标站明确返回限流 | 尊重有效 Retry-After 并裁剪至 deadline |
| `AUTH_REQUIRED` | Cookie 失效、授权撤回 | WAITING_AUTH，账号通知；不累计站点技术失败 |
| `CONFIGURATION` | 必填变量缺失、未知 Handler | 失败并提示修正配置 |
| `TEMPLATE_CHANGED` | 已登录但成功探测/按钮结构改变 | 失败并提示更新工作流 |
| `REMOTE_REJECTED` | 目标站明确拒绝业务操作 | 保存业务原因；按适配器标注决定是否重试 |
| `EFFECT_UNKNOWN` | 请求发送后的读超时、连接断开、模糊 5xx | UNKNOWN，先核验远端结果 |
| `CANCEL_REQUESTED` | 管理员请求停止 | 停止后确认结果；有待核副作用则 UNKNOWN |

HTTP 500、IOException 和 SocketTimeout 都不自动等于“可以安全重发”；必须结合请求是否已发送及动作属性分类。

### 7.2 退避与次数

`maxAttempts` 包含首次执行，建议 3；`retryBaseSeconds` 建议 30；`retryMaxSeconds` 建议 600。支持 FIXED、LINEAR、EXPONENTIAL，并可选 full jitter。

第 r 次重试从 r=1 开始：固定 `base`；线性 `base×r`；指数 `base×2^(r-1)`；先封顶再施加所选抖动。计算结果若晚于 Execution 的 deadline，则终结为过期，不安排无意义的重试。

重试从工作流声明的可恢复检查点开始，默认重新验证登录态和当日结果；已确认成功的副作用不重放。重试使用原工作流快照，若要采用新版本，创建新的人工执行并记录关联。

`maxAttempts` 约束首次尝试加技术故障后的自动重试配额。授权恢复和只读核验可以产生新的 Attempt，但不消耗技术重试配额；Execution 单独保存 `retry_count`，只有自动故障重试时增加，条件为 `retry_count < maxAttempts-1`。`attempt_count/attemptNo` 只记录实际尝试顺序，两者不混用；所有恢复仍受最终 deadline 限制。

### 7.3 时间预算

- `connectTimeout`：建立连接预算。
- `requestTimeout`：单个 HTTP 动作总预算，含读取与响应上限。
- `stepTimeout`：浏览器/等待/提取步骤预算。
- `attemptTimeout`：一次尝试总预算。
- `executionDeadline`：包含排队、重试和等待授权的最终有效期。

默认要求请求 ≤ 步骤 ≤ 尝试预算，所有步骤均受剩余 deadline 裁剪。长等待写入下一可运行时间并释放线程；浏览器保持连接的等待另受浏览器上下文总 TTL 限制。

HTTP 取消关闭请求及连接资源；浏览器取消关闭本次专属上下文/会话，必要时终止对应进程。Java interrupt 或 CDP 的 JS 执行终止本身不等于网络请求已停止。

### 7.4 熔断策略

`job_circuit` 支持任务级与业务资源级 key。签到默认账号独立；站点级只统计选定的 NETWORK/REMOTE_SERVICE 类技术故障，避免一个失效 Cookie 阻塞全站账号。

可配置：`enabled`、连续失败阈值、采样窗口、冷却秒数、半开探测数、恢复成功阈值、参与统计的错误族。建议连续 5 次、冷却 300 秒、半开 1 次；这是默认值，不是固定业务要求。

状态：CLOSED → 达阈值 OPEN → 冷却后 HALF_OPEN → 探测成功 CLOSED／失败 OPEN。半开探测额度通过数据库争抢保证。认证等待、用户取消、日历跳过和已签到均不累计技术失败。

熔断不修改用户的 PAUSED 字段。手动暂停保持到用户恢复；关闭熔断后也只释放由该熔断器阻挡的任务。手动重置熔断器记录操作者和原因，仍需通过账号授权与额度校验。

共享站点级 circuitKey 必须引用同一份公共熔断策略，独立任务不得为同一 key 保存相互矛盾的阈值。公共策略通过熔断服务加版本保存，结果统计使用该熔断器当前有效版本并记录版本；实例快照记录当时观察值，保留审计而不回写公共策略。UNKNOWN 单独计入待核指标，不直接累计普通技术失败。

<a id="checkin"></a>
## 8. 签到流水线与结果判定

### 8.1 统一流程

每次执行按以下阶段处理：`PRECHECK → SESSION → CHECK_TODAY → LOGOUT/LOGIN（按模板）→ ACTION → VERIFY → PERSIST`。

1. 校验站点、账号、插件、凭据及工作流版本；领取账号独占资源，固定本次代理路由。
2. 确认目标站账号身份；身份与配置不符时终止，不将另一个账号的 Cookie 绑定到当前账号。
3. 查询目标站当日成果；确认为已签到则返回 `SUCCEEDED/ALREADY_DONE`，保存证据。
4. 按站点模板执行登录、重新登录或点击；副作用步骤使用 operation 账本。
5. 根据站点提供的结果码、账号资料或当日记录二次验证。
6. 在同一数据库事务中更新日成果、执行结果及事件箱。会话按凭据版本 CAS 更新。

### 8.2 三类站点模板

| 类型 | 动作 | 必须有的成功依据 | 特殊处理 |
| --- | --- | --- | --- |
| `LOGIN_REWARD` | 访问登录入口或执行登录协议 | 今日奖励记录、签到日期或明确业务结果 | 只有 Cookie 有效而未发生新登录，不推断已领取 |
| `RELOGIN_REWARD` | 校验重新登录能力，再退出本站，再获取本站新会话 | 新会话身份正确且今日奖励确认 | 只退出目标站，默认不退出第三方 Provider 全局会话 |
| `BUTTON_REWARD` | HTTP 提交已知签到 API，或浏览器点击指定按钮 | 签到接口业务成功及/或页面当日成果 | 按钮消失、HTTP 200、页面跳转均不单独构成成功 |

Cookie-only 账号遇到必须重登录的站点，执行前先检查是否有可重新建立本站会话的路径。若只有一次性的现有 Cookie，则提前进入 WAITING_AUTH；流程不先注销唯一会话再期望原 Cookie 继续有效。

站点允许并存会话时，可在候选 CookieJar/浏览器上下文中先建立并验证新会话，再原子切换。站点明确要求先退出再登录才能领奖时，适配器必须声明此顺序，退出动作写入账本，并预先确认重新授权途径；后续登录失败进入 WAITING_AUTH。保留旧 Cookie 字节不代表被服务器注销的旧会话仍有效。

### 8.3 步骤 DSL

工作流采用结构化 JSON，发布前校验版本、步骤 ID 唯一性、变量、分支目标、预算及执行器能力。

| 步骤 | HTTP 模式 | 浏览器模式 |
| --- | --- | --- |
| `REQUEST` | 显式 method、URL、headers、body、响应断言 | 仅通过受控请求适配器；遵循同样出站约束 |
| `NAVIGATE` | 明确 GET 请求 | 导航并按指定加载条件等待 |
| `FILL` | 校验时报执行器不支持 | 填入表单字段，支持 secretRef |
| `CLICK` | 校验时报执行器不支持；需把真实协议写成 REQUEST | 真实点击，等待导航/响应或元素变化 |
| `WAIT_FOR` | 查询接口或有界计时 | 等待元素、文本、特定响应；固定延时仅作补充 |
| `EXTRACT` | JSON Pointer、受限正则或 HTML 选择器 | DOM 属性、文本或已捕获响应 |
| `ASSERT` | 结构化比较、字段存在性、账号身份与日期 | 同样语义，数据来源可为 DOM |
| `SET_VARIABLE` | 赋值与有限模板插值 | 同左 |
| `BRANCH` | 根据类型化条件选分支 | 同左 |
| `CLEAR_SITE_SESSION` | 只清本账号本站 CookieJar | 只清本账号隔离上下文内所选站点数据 |

不存在 CLICK 自动降级为 GET 的规则。HTTP 表单使用明确 Content-Type、编码和 CSRF 提取；浏览器提交优先真实点击，避免 `form.submit()` 跳过前端校验与事件处理。

所有步骤有 `id/name/type/timeoutMs/effect/onFailure`。`effect` 为 READ_ONLY、IDEMPOTENT_WRITE、NON_IDEMPOTENT_WRITE；登录和访问型签到即使使用 GET，也按站点协议标记副作用。`onFailure` 为 ABORT 或 CONTINUE；认证、最终 VERIFY 及关键副作用确认步骤固定 ABORT，不允许 optional 隐藏失败。

### 8.4 变量与限制

变量使用 `${name}`，分为站点常量、非敏感运行变量和 `secretRef`。仅允许固定模板插值及类型化比较，不执行 JS、SpEL、Shell 或任意表达式。URL 路径、查询、JSON 和表单分别按上下文编码。

建议约束：工作流最多 100 步、分支深度 8、实际步骤访问最多 200 次、单响应 2 MiB、变量总量 256 KiB。分支首版为无环图，发布时检测悬空引用与回路。敏感提取变量具有敏感标记，后续日志继续脱敏。

### 8.5 发布、调试与配置快照

- 工作流编辑产生 DRAFT；发布生成不可变版本并校验所有启用账号的执行器能力。
- 回滚是把“当前发布版本”切到已存在版本，不修改旧版本正文。
- 新实例冻结 workflowVersionId；运行途中发布新版本不改变其步骤。
- “检查配置”只做静态校验；“试运行”会产生真实外部动作，使用执行权限和完整账本，与正式执行同样去重。
- 工作流调试日志显示提取字段名、断言路径、状态码和摘要，不回显 Cookie、授权头、密码或完整响应。

### 8.6 浏览器隔离

每个账号使用独立浏览器上下文，Cookie、站点存储、缓存、下载目录及代理隔离；通过受控 Chrome Worker 创建。使用 CDP 连接时只连接本系统管理的实例，不共用用户个人浏览器。

若选定驱动的代理只能在进程级设置，则按代理节点分配受控进程，内部仍按账号隔离上下文；健康检查需报告该能力。首次登录引导可在专属可交互会话中完成，再由后端按站点允许列表保存会话；也支持用户自行导入 Cookie。

截图默认仅失败时采集，登录/授权输入页面默认关闭；截图属于敏感运行附件，通过鉴权接口读取，按附件保留策略删除。

<a id="authentication"></a>
## 9. Cookie 与设备码授权

### 9.1 分层与能力

| 层 | 职责 |
| --- | --- |
| `SessionAcquirer` | COOKIE_IMPORT 或 DEVICE_CODE 的授权获得流程 |
| `ProviderAdapter` | Provider 端点、Client 认证、轮询、刷新、撤销和错误归一 |
| `SiteSessionAdapter` | 将 Provider 授权用于目标站 API，或交换成目标站会话 |
| `SessionValidator` | 检查目标站账号身份、登录状态和签到所需能力 |

设备码给注册客户端授予 Provider 访问能力。目标站必须明确接受该 access token，或者提供适配器实现的会话交换流程。网页上有“使用某平台登录”按钮，并不证明该平台设备码 Token 可以直接换成本站 Cookie。

能力接口返回 `deviceFlow/refresh/revoke/directTargetApi/sessionExchange/relogin` 等布尔值及说明。未提供已验证的会话桥接时，页面保留 Cookie 导入入口，设备码方式显示缺少哪项能力，不制造“已登录目标站”的状态。

### 9.2 Cookie 导入流程

1. 新建账号草稿，选择 COOKIE_IMPORT，填写目标站地址及预期账号标识。
2. 用户在站点完成首登，导入结构化 Cookie JSON；或在系统专属浏览器会话完成首登后保存。
3. 后端解析为完整 CookieJar，检查每条 Cookie 与允许站点的域关系、路径和属性。
4. 将导入值作为候选版本加密暂存；用该候选执行只读身份探测，确认站点账号。
5. 验证通过后，按账号当前凭据版本 CAS 切换为 ACTIVE；失败保留原有效版本，返回可读错误。
6. 已在 WAITING_AUTH 的实例，仅在业务日期有效、工作流仍可用且账号未禁用时恢复。

结构化 Cookie 至少保留 `name/value/domain/path/hostOnly/secure/httpOnly/sameSite/expiresAt`，同名不同路径 Cookie 可共存。支持 Cookie 请求头形式导入，但它缺少域、路径、过期等信息：要求明确目标 origin，按 host-only、路径 `/` 保存，并在页面提示属性来源为人工补足。

没有 expires 的会话 Cookie 不承诺永久有效；Cookie 列表里一条辅助 Cookie 过期也不自动判整个会话过期。会话健康以目标站验证为准。browserStorage 仅在站点适配要求且用户选择导入时按 origin 保存。

### 9.3 Device Flow 状态机

授权尝试独立于任务线程，持久化 `checkin_auth_attempt`：

`CREATED → PENDING → PROVIDER_AUTHORIZED → EXCHANGING → VERIFIED`。

终结分支为 `DENIED / EXPIRED / CANCELLED / FAILED`。账号只在 VERIFIED 后标记 READY；PROVIDER_AUTHORIZED 仅表示 Provider 已授权。

```mermaid
sequenceDiagram
    actor User as 用户
    participant UI as Astral 页面
    participant Auth as 授权服务
    participant Provider as Provider
    participant Site as 目标站适配器
    UI->>Auth: 创建设备码授权尝试
    Auth->>Provider: device authorization request
    Provider-->>Auth: device_code、user_code、verification_uri、expires_in、interval
    Auth-->>UI: authAttemptId、验证链接、userCode、过期时间
    User->>Provider: 打开验证链接并确认
    loop 按 interval 有界轮询
        Auth->>Provider: device_code grant
        Provider-->>Auth: pending / slow_down / token / 终止错误
    end
    Auth->>Site: 直接使用 Token 或交换目标站会话
    Site-->>Auth: 已验证账号身份与会话
    Auth->>Auth: CAS 更新凭据并发布授权完成事件
    UI->>Auth: 查询授权状态
    Auth-->>UI: VERIFIED 或明确终止原因
```

### 9.4 端点与轮询合同

- device authorization 请求包含 `client_id`、所需 scope 和 Provider 规定的其他参数；是否需要客户端认证由适配器声明。
- token 请求使用 `grant_type=urn:ietf:params:oauth:grant-type:device_code`，以及 `device_code`、client 信息。
- `device_code` 仅存后端密文。前端可收到 user_code、验证 URI、到期时间；device_code、access token 和 refresh token 不进入普通 API 出参。
- `authorization_pending`：保持等待；`slow_down`：依 RFC 将轮询间隔增加至少 5 秒；无 interval 时取 RFC 默认 5 秒。
- `access_denied/expired_token`：终结尝试并提示原因；连接超时按 RFC 降低轮询频率。expires_at 到点后停止轮询。
- 后端持久 `nextPollAt` 与轮询租约，多节点只有一个领取者。用户刷新页面恢复展示同一个尝试，不另发设备码。
- 每账号只允许一个活跃授权尝试；重新授权先原子终止旧尝试，增加 auth generation；旧轮询响应无权覆盖新凭据。
- 验证 URI 来自匹配的 Provider 配置与响应，并做来源校验。可选二维码只编码 verification URI，这与“另实现一个私有扫码登录协议”是不同功能。

### 9.5 Token 刷新与凭据更新

refresh token 是可选的。Provider 没有签发、已撤回、已到期或不允许该客户端刷新时，进入 AUTH_REQUIRED；Cookie 导入本身也不生成刷新能力。

建议提前刷新量：`min(可配置上限, token原始有效期×10%)`，再给小幅随机偏移，并设最小重试间隔；不统一提前 6 小时刷新所有 Token。未知到期时间通过低频验证或 Provider 的明确响应判断。

刷新按账号 single-flight：持久刷新租约 + credentialVersion CAS；只有一个实例消费可旋转 refresh token。响应省略 refresh token 时保留原值，返回新值时原子替换访问令牌、刷新令牌、过期时刻及版本。

每次外部调用前检查凭据撤销版本。运行中取得的新 Cookie 只在来源版本仍有效且账号未撤销时合并保存；较晚返回的旧响应不会覆盖人工重新导入的会话。

### 9.6 授权与任务恢复

WAITING_AUTH 释放普通执行额度；账号若有未核实副作用则继续保持 UNKNOWN 隔离，重新授权不会自动重放它。授权成功事件只唤醒当前业务日期仍有效的实例，过期实例标为 SKIPPED 并创建/等待今天的正常计划。

停止授权只结束 Astral 的轮询与候选会话；Provider 侧的授权撤销是另一个明确操作，依据 revoke 能力执行。账号删除按凭据清理协议处理，并保留不含凭据的操作审计。

<a id="proxy"></a>
## 10. 代理池与出站请求

### 10.1 用户配置

账号只展示：

```json
{
  "useProxyPool": true,
  "proxyGroupId": "1000101"
}
```

- `useProxyPool=false`：有效 `proxyGroupId=null`，执行直连。
- `useProxyPool=true`：必须选择启用且可用的代理池分组。
- 服务端完整保存关闭开关时明确清空 groupId；局部更新只传 false 时也按此合同清空。
- 新账号可以从站点表单预填这两个默认值，但保存后成为账号自身配置。运行时无“null 继承还是直连”的双重语义。
- 账号不保存固定出口 IP、原始代理 URL 或多账号 IP 列表；代理地址只存在代理池条目中。

### 10.2 选择、粘性与失败

分组选择策略为 ROUND_ROBIN、WEIGHTED_RANDOM；粘性是所有策略都必须满足的运行约束，不与轮询策略互斥。

本次登录、重定向、会话交换、签到与验证使用相同 nodeId。默认粘性粒度为 Execution；需要与持久会话绑定的站点选择 SESSION 粒度，保存单独的 `checkin_proxy_lease`，引用 nodeId 而非账号出口 IP。

第一次请求发送前节点失效，可换组内节点重试。登录后或副作用发出后节点失效，先判定会话/外部动作状态；不会在一条认证链中静默换 IP。需要重新绑定时使旧路由失效，并重新验证或建立会话。

组内无健康节点时进入 `BLOCKED(PROXY_UNAVAILABLE)` 并告警；代理开关开启时不会自动回退直连。人工改组对新执行生效，当前路由被停用时停止发起新请求并进入明确恢复流程。

### 10.3 健康检查

健康检查地址按分组配置，无硬编码公共站点。检查项区分 TCP/CONNECT 连通、TLS、允许的 HTTP 响应、延迟和认证失败；探测失败只说明该检查路径失败，不一概断定代理对所有站点不可用。

建议间隔 300 秒、连续失败阈值 3、恢复成功阈值 2，均可配置。状态为 UNKNOWN、HEALTHY、UNHEALTHY、DISABLED；人工停用状态不被探测自动改回。

### 10.4 目标约束与凭据隔离

目标 URL、所有重定向和浏览器子资源统一校验协议、允许 origin、DNS 结果、端口、TLS、响应大小与超时。跨 origin 默认移除 Authorization 与手工 Cookie 头，按 CookieJar 作用域重新组装。重定向方法转换遵守 HTTP 标准与适配器显式声明。

代理端点和目标站是两个对象：内部部署代理可由管理员登记，但不因此允许目标 URL 访问任意内部服务。远端代理解析 DNS 时，本机解析结果不足以证明实际目标；使用支持目标校验和 DNS 固定的受控出站网关，或在代理侧施加等价的目标策略。浏览器网络路径也必须覆盖同样检查，不能只检查首次导航 URL。

业务域名限流独立于代理节点选择，按 origin 汇总；切换代理不刷新域名额度。Provider 授权和目标站请求分别计入各自 origin。跨节点额度由资源父行的令牌桶状态协调，不使用每进程各算一份的全局额度。

<a id="database"></a>
## 11. 数据库详细设计

### 11.1 通用约定

以下是逻辑字段设计，实施时转换为新增 Flyway 迁移与唯一 schema JSON，并核对生成实体。本文不预占迁移版本号。

- `B`＝BIGINT；`I`＝INTEGER；`S(n)`＝VARCHAR(n)；`T`＝TEXT；`U`＝按 UTC 约定保存的 TIMESTAMP；`D`＝DATE；`J`＝存合法 JSON 的 TEXT；`?`＝可空。
- 为兼容现有生成路径，新表 `U` 使用 `LocalDateTime` 表达 UTC 数值，DTO 显式转换为带偏移时间；数据库取时使用 `CURRENT_TIMESTAMP AT TIME ZONE 'UTC'`。不依赖 JVM 默认时区，也不改全项目既有时间语义。
- 若实施阶段改用 TIMESTAMPTZ/Instant，须同时补齐生成器、JDBC、JSON 和测试，作为明确的类型合同变更；本版不声称已有完整支持。
- JSON 首版采用 TEXT 加应用 schema 校验；查询、唯一约束和排序所需字段独立成列。后续 JSONB 优化需同步生成器与 TypeHandler。
- 本地窗口和每日重置时刻用 `S(8)` 保存 `HH:mm:ss`，在 Service 中以显式导入的 LocalTime 解析；生成实体仍用 String，避免引入未验证的 LocalTime 自动导入路径。
- 全部新业务表有 `id B PRIMARY KEY`，实体 `@TableId(INPUT)`，自动填充触发字段按表提供。配置表含 `create_time/update_time U`、`create_by/update_by B?`、`version I`；日志等追加表至少有 INSERT fill 时间字段。
- JavaScript 出入参的 BIGINT ID 使用十进制字符串。密文使用版本化信封，包含 `keyId/nonce/ciphertext/tag`；每次加密新 nonce。
- 配置对象默认归档而非物理删除。当前关联使用外键与 RESTRICT；历史可选关联清理时 SET NULL，同时保留不可变名称、业务键和引用摘要。

### 11.2 宿主表：定义与触发

| 表 | 主要字段（除通用字段） | 约束、索引与说明 |
| --- | --- | --- |
| `job_definition` | `job_code S(96)`、`name S(128)`、`owner_namespace S(64)`、`handler_type S(64)`、`status S(24)`、`params_json J`、`policy_json J`、`priority I`、`concurrency_policy S(32)`、`max_parallel I`、`description S(1000)?` | UNIQUE(owner_namespace,job_code)；索引(status,handler_type)；params 通过 Handler 参数 schema 校验；policy 保留 null 继承语义 |
| `job_trigger` | `definition_id B`、`name S(128)`、`type S(32)`、`enabled BOOL`、`expression S(256)?`、`timezone S(64)`、`interval_seconds I?`、`anchor_at U?`、`window_start/end S(8)?`、`once_at U?`、`upstream_definition_id B?`、`calendar_id B?`、`start_at/end_at U?`、`next_fire_at U?`、`schedule_version I`、`misfire_policy S(24)`、`misfire_grace_seconds I`、`catch_up_limit I`、`catch_up_age_seconds I`、`jitter_seconds I`、`last_materialized_at U?`、`misfire_summary_json J?` | 索引(enabled,next_fire_at,id)；条件字段由类型决定；变更计划增加 schedule_version；条件 CHECK 保证正间隔和合理窗口 |
| `job_calendar` | `name S(128)`、`timezone S(64)`、`excluded_weekdays J`、`enabled BOOL`、`description S(1000)?` | 名称唯一；版本随规则或日期变更增加 |
| `job_calendar_date` | `calendar_id B`、`local_date D`、`action S(16)`、`remark S(256)?` | UNIQUE(calendar_id,local_date)；action=ALLOW/DENY；导入在父日历锁内整体处理 |

`policy_json` 结构版本固定，内部包括 retry、timeout、circuit、retention、resourceKeys；保存只接收 schema 允许字段。全局默认使用宿主系统配置，不另造 `job_config` 表。

### 11.3 宿主表：执行与去重

| 表 | 主要字段 | 约束、索引与说明 |
| --- | --- | --- |
| `job_execution` | `definition_id B`、`trigger_id B?`、`dedup_key S(256)`、`source S(24)`、`scheduled_for/available_at/deadline_at U`、`business_key S(256)?`、`business_date D?`、`state S(24)`、`outcome S(32)?`、`reason_code S(64)?`、`definition_version/schedule_version I`、`snapshot_json J`、`priority I`、`attempt_count/retry_count I`、`owner_id S(64)?`、`owner_epoch B`、`lease_until/heartbeat_at U?`、`cancel_requested_at U?`、`started_at/finished_at U?`、`retry_of_execution_id B?`、`result_json J?`、`retention_snapshot_json J` | UNIQUE(dedup_key)；待领取部分索引(state,available_at,priority,id)；租约索引(state,lease_until)；历史索引(definition_id,scheduled_for DESC,id DESC)；无秘密快照 |
| `job_attempt` | `execution_id B`、`attempt_no I`、`owner_id S(64)`、`owner_epoch B`、`state S(24)`、`started_at/finished_at U?`、`duration_ms B?`、`error_category S(64)?`、`error_code S(64)?`、`summary S(1000)?`、`checkpoint_json J?` | UNIQUE(execution_id,attempt_no)；Attempt 只保存脱敏上下文，不作为 businessKey 去重表 |
| `job_run_log` | `execution_id/attempt_id B`、`sequence_no B`、`phase S(32)`、`step_id S(96)?`、`level S(16)`、`event_code S(64)`、`elapsed_ms B?`、`detail_json J`、`artifact_ref S(512)?`、`expires_at U?` | UNIQUE(attempt_id,sequence_no)；索引(execution_id,id)、(expires_at,id)；大日志分页读取，严格大小上限 |
| `job_dedup` | `dedup_key S(256)`、`request_hash S(64)`、`execution_id B?`、`execution_ref S(64)`、`expires_at U?`、`summary_json J?` | UNIQUE(dedup_key)；手动请求默认去重窗口 30 天，独立于详细日志保留；过窗口复用同键视为新请求，API 明示窗口 |

计划实例创建同时写去重记录；计划去重记录至少保存到触发器的可补跑范围和相关实例结束以后。更改日志保留天数不提前删除仍有效的去重身份。

### 11.4 宿主表：资源、熔断与消息

| 表 | 主要字段 | 约束、索引与说明 |
| --- | --- | --- |
| `job_resource` | `resource_key S(192)`、`kind S(32)`、`max_concurrent I?`、`rate_capacity I?`、`rate_per_minute I?`、`tokens DECIMAL?`、`refilled_at U?`、`enabled BOOL` | UNIQUE(resource_key)；父行是跨节点额度的共同锁；按 DB 时间补充令牌 |
| `job_permit` | `resource_id/execution_id/attempt_id B`、`owner_epoch B`、`state S(24)`、`lease_until U?`、`released_at U?`、`reason S(256)?` | 状态 ACTIVE/QUARANTINED/RELEASED；活跃状态下 UNIQUE(resource_id,attempt_id)；占用计数为 ACTIVE+QUARANTINED；租约过期不直接删除 UNKNOWN 隔离 |
| `job_circuit` | `circuit_key S(192)`、`state S(24)`、`consecutive_failures I`、`window_started_at U?`、`opened_at/next_probe_at U?`、`probe_owner S(64)?`、`probe_lease_until U?`、`success_count I`、`policy_snapshot_json J`、`last_reason S(256)?` | UNIQUE(circuit_key)；探测领取采用版本/租约条件更新 |
| `job_outbox` | `event_id S(64)`、`aggregate_type S(32)`、`aggregate_id B`、`event_type S(64)`、`payload_json J`、`state S(24)`、`next_attempt_at U`、`attempt_count I`、`lease_owner S(64)?`、`lease_until U?`、`delivery_result_json J?`、`finished_at U?` | UNIQUE(event_id)；索引(state,next_attempt_at,id)；无凭据，业务状态事务内写入 |
| `job_node` | `node_id S(64)`、`host_label S(128)`、`process_id S(32)`、`started_at/heartbeat_at U`、`state S(24)`、`capabilities_json J`、`build_version S(64)` | UNIQUE(node_id)；节点显示和能力诊断用，Execution 租约才是任务所有权依据 |

### 11.5 插件表：站点、账号与工作流

| 表 | 主要字段 | 约束与说明 |
| --- | --- | --- |
| `checkin_site` | `site_code S(96)`、`name S(128)`、`base_url S(1024)`、`allowed_origins_json J`、`template_type S(32)`、`executor_type S(16)`、`business_timezone S(64)`、`day_reset_at S(8)`、`published_workflow_id B?`、`default_job_template_json J?`、`default_use_proxy_pool BOOL`、`default_proxy_group_id B?`、`enabled BOOL`、`archived_at U?` | UNIQUE(site_code)；代理默认字段只给新账号预填；配对开关 CHECK；业务类型是初始模板，不是三套重复引擎 |
| `checkin_account` | `site_id B`、`label S(128)`、`expected_subject S(256)?`、`job_definition_id B?`、`auth_type S(32)`、`provider_id B?`、`site_adapter_type S(64)`、`cookie_jar_cipher T?`、`browser_storage_cipher T?`、`access_token_cipher T?`、`refresh_token_cipher T?`、`extra_secrets_cipher T?`、`credential_version B`、`token_expires_at U?`、`session_health S(32)`、`last_verified_at U?`、`use_proxy_pool BOOL`、`proxy_group_id B?`、`user_agent S(512)?`、`enabled BOOL`、`archived_at U?` | UNIQUE(site_id,label)、UNIQUE(job_definition_id)；创建草稿可暂未绑定 job；ACTIVE 必须绑定；false 要求 groupId NULL；凭据仅写入，读取 DTO 返回 hasCredential 等状态 |
| `checkin_workflow_version` | `site_id B`、`version_no I`、`state S(24)`、`executor_type S(16)`、`steps_json J`、`input_schema_json J`、`capabilities_json J`、`content_hash S(64)`、`published_at U?`、`published_by B?` | UNIQUE(site_id,version_no)；发布后内容不可变；引用保留至相关执行快照过期 |

账号表中的健康状态不承担任务状态，也不保存可在管理页直接读取的 Token。连签天数从日成果计算，可缓存派生值；修正历史成果时重算，不通过“每成功一次就加一”累计。

### 11.6 插件表：Provider、授权与业务账本

| 表 | 主要字段 | 约束与说明 |
| --- | --- | --- |
| `checkin_provider` | `provider_code S(64)`、`name S(128)`、`adapter_type S(64)`、`issuer S(1024)?`、`device_endpoint/token_endpoint/revoke_endpoint S(1024)?`、`client_id S(256)`、`client_secret_cipher T?`、`scopes_json J`、`capabilities_json J`、`enabled BOOL` | UNIQUE(provider_code)；capabilities 由已注册适配器和实配共同计算，不由客户端任意宣称 |
| `checkin_auth_attempt` | `account_id B`、`generation B`、`kind S(32)`、`state S(32)`、`device_code_cipher T?`、`user_code_cipher T?`、`verification_uri S(2048)?`、`candidate_credentials_cipher T?`、`expires_at/next_poll_at U?`、`poll_interval_seconds I?`、`lease_owner S(64)?`、`lease_until U?`、`base_credential_version B`、`requested_by B`、`failure_code S(64)?` | 每账号活跃尝试唯一的部分索引；终态立即清除短期 device/candidate 明文可恢复材料，保留脱敏摘要 |
| `checkin_operation` | `operation_id S(64)`、`execution_id B?`、`execution_ref S(64)`、`attempt_no I`、`site_id/account_id B`、`business_date D`、`step_id S(96)`、`effect_type S(32)`、`state S(32)`、`request_hash S(64)`、`remote_reference S(256)?`、`evidence_json J?`、`sent_at/confirmed_at U?` | UNIQUE(operation_id)；索引(account_id,business_date,state)；UNKNOWN 保留至核验完成，清理运行日志不删除它 |
| `checkin_daily_result` | `site_id/account_id B`、`business_date D`、`status S(32)`、`execution_id B?`、`execution_ref S(64)`、`operation_id S(64)?`、`remote_subject S(256)`、`verified_at U`、`evidence_json J`、`reward_summary_json J?` | UNIQUE(site_id,account_id,business_date)；仅 VERIFIED_SUCCESS/VERIFIED_ALREADY_DONE；写入需要可解释的目标站证据 |

### 11.7 插件表：代理池

| 表 | 主要字段 | 约束与说明 |
| --- | --- | --- |
| `checkin_proxy_group` | `name S(128)`、`strategy S(32)`、`sticky_scope S(24)`、`enabled BOOL`、`health_check_url S(2048)?`、`health_policy_json J`、`selection_cursor B` | 名称唯一；轮询游标原子增加；无节点时显示明确不可用状态 |
| `checkin_proxy_node` | `group_id B`、`scheme S(16)`、`host S(256)`、`port I`、`username_cipher/password_cipher T?`、`weight I`、`enabled BOOL`、`health_state S(24)`、`last_checked_at U?`、`last_latency_ms I?`、`consecutive_failures/successes I` | 端点与凭据分别存储；列表只返回脱敏端点与状态；校验协议、端口及组内重复配置 |
| `checkin_proxy_lease` | `account_id B`、`execution_id B?`、`credential_version B?`、`group_id/node_id B`、`scope S(24)`、`state S(24)`、`expires_at U?`、`last_used_at U` | EXECUTION 粘性按 execution 唯一；SESSION 粘性按 account+credentialVersion 唯一；不保存账号固定出口 IP |

### 11.8 ID、迁移与生成

1. `job_*` JSON 放宿主 schema 目录，只有一份真源；实体按生成器当前包规则输出至宿主 dao。
2. `checkin_*` JSON 放插件 schema 目录，实体与 Mapper 放签到业务包并保持 DDL 一致，单独注册 Mapper 扫描。
3. 所有 INSERT 经现有自动填充链生成实体 ID。直接 Flyway SQL 不经过 `SequenceMetaObjectHandler`，不会自动取得业务主键。
4. 字典/菜单等种子按当前受控迁移范式使用业务键守卫。需要显式分配 ID 时锁定相关序列/目标表、避开发号区间并在同一事务抬高序列高水位；不把 `MAX(id)+1` 单独作为并发可靠发号器。
5. 保留历史迁移 checksum；新迁移按实施当天可用版本编号。验证空库、已有库升级、重复启动和双节点启动。
6. 数据字典至少覆盖：任务/触发/实例/尝试/熔断/授权/会话/代理状态、并发与重试策略、步骤类型、模板类型、保留模式和布尔展示。具体键用 `job_*`、`checkin_*` 命名，前端从字典获取文案。

<a id="services"></a>
## 12. 服务与扩展接口

下表为拟新增接口合同，名称不代表仓库已存在相应实现。

| 接口/服务 | 关键操作 | 合同 |
| --- | --- | --- |
| `JobHandler` | `type / parameterSchema / capabilities / validate / execute / reconcile` | type 唯一且稳定；validate 无外部副作用；execute 返回结构化结果；reconcile 只查询/核验已有动作 |
| `JobContext` | executionId、attemptId、epoch、deadline、params、资源句柄、取消信号、日志入口 | 不暴露调度表任意写能力；关键动作前验证 lease、取消与 owner 可用性 |
| `JobResult` | outcome、errorCategory、reason、retryHint、checkpoint、evidenceRefs | outcome 可为成功、待授权、可重试失败、最终失败或未知；日志说明与机器状态分离 |
| `JobDefinitionService` | create、update、transition、archive | 统一校验、版本冲突、字段白名单与事务；Controller/批量入口共用 |
| `TriggerPlanner` | normalize、preview、next、misfirePlan | 保存、预览和扫描同源时间算法；预览不推进游标 |
| `JobDispatchService` | materialize、manualTrigger、dependencyTrigger | 统一去重、实例快照、事务入队；人工执行不绕过校验 |
| `JobExecutionService` | claim、heartbeat、complete、requestCancel、reconcile | 统一 epoch 条件写与资源释放，不允许任意更新 state |
| `JobOwnerPolicy` | authorize、isAvailable、validateParams、beforeExternalAction | 由命名空间提供业务权限和即时状态检查；通用接口也调用 |
| `CheckinSessionService` | importCandidate、startAuthorization、validate、refresh、revoke | 候选凭据验证后 CAS 激活；返回会话句柄，不返回明文秘密 |
| `ProviderAdapter` | capabilities、beginDeviceFlow、poll、refresh、revoke | Provider 特殊协议收敛，统一错误与有效期 |
| `SiteSessionAdapter` | verifySubject、exchangeGrant、prepareRelogin、probeToday | 明确是否可由 Provider Token 建立本站会话及是否有可靠成功探测 |
| `StepRunner` | validateSteps、runStep、cancelContext | HTTP/浏览器能力显式声明；所有网络经同一目标策略入口 |
| `ProxyRoutingService` | acquireRoute、validateRoute、releaseRoute、probe | 返回路由句柄和 nodeId，禁止日志输出凭据 |
| `JobEventBridge` | deliverOutboxEvent | 宿主组合通知与依赖触发，业务事务中不直接访问外部消息渠道 |

注册时检查 Handler/Provider 类型重复，报告冲突 Bean 并阻止相关任务启用。未知类型的持久任务进入 BLOCKED(HANDLER_UNAVAILABLE)，保留数据供重新部署后恢复。

新增 Handler 的最小接入步骤：注册参数 schema 与能力 → 实现执行/核验 → 提供 namespace 权限策略 → 注册任务定义 → 使用既有触发、重试、日志与告警能力。调度内核无需新增按业务类型分支。

<a id="api"></a>
## 13. 管理 API 与请求合同

### 13.1 通用合同

- 以下路径均为拟新增接口，按宿主 `admin` 身份门禁及声明式权限检查。
- 统一响应为 `{code,errorCode?,msg,data,timestamp}`。Controller 成功返回 `Result.success`；失败通过宿主异常机制处理，不另建响应体。
- 参数错误遵循宿主 HTTP 200 + body.code=320；业务冲突通过 body.code=300 与细分错误码表达；路由/传输异常沿宿主合同。
- 分页 `pageNum>=1`，`1<=pageSize<=100`；详情日志使用 `afterId` 游标，每次最多 500 条，避免实时新增导致重复分页。
- 创建和完整保存使用专门 DTO 与 `@Valid`；局部请求保持字段存在性。公开 Service 再执行有效状态校验，避免其他入口绕过。
- 每个变更携带 `expectedVersion`，异步动作携带 `requestId`；requestId 最长 128 字符，去重结果带 `dedupExpiresAt`。

### 13.2 通用任务中心接口

前缀：`/api/v1/admin/job`。

| 方法 | 相对路径 | 功能 | 主要权限 |
| --- | --- | --- | --- |
| GET | `/handlers` | Handler、参数 schema、能力及可用性 | `admin:job:definition:view` |
| GET | `/definitions`、`/definitions/{id}` | 分页列表、详情及有效配置来源 | `admin:job:definition:view` |
| POST | `/definitions` | 创建任务草稿 | `admin:job:definition:edit` |
| PUT | `/definitions/{id}` | 完整保存允许字段 | `admin:job:definition:edit` |
| PATCH | `/definitions/{id}` | 名称、优先级等白名单局部更新 | `admin:job:definition:edit` |
| POST | `/definitions/{id}/enable`、`/pause`、`/resume`、`/archive` | 明确状态转换 | `admin:job:definition:edit` |
| GET/POST | `/definitions/{id}/triggers` | 查询/新增触发器 | view/edit |
| PUT/DELETE | `/triggers/{id}` | 修改/归档触发器 | `admin:job:trigger:edit` |
| POST | `/triggers/preview` | 校验及预览未来时刻，不入队 | `admin:job:trigger:view` |
| POST | `/triggers/{id}/reset-anchor` | 显式从现在重置间隔基准 | `admin:job:trigger:edit` |
| POST | `/definitions/{id}/executions` | 人工入队，返回执行身份 | `admin:job:execution:execute` |
| GET | `/executions`、`/executions/{id}` | 历史/实时详情、策略快照和原因 | `admin:job:execution:view` |
| GET | `/executions/{id}/attempts`、`/logs` | 尝试及游标日志 | `admin:job:execution:view` |
| POST | `/executions/{id}/cancel` | 请求取消，响应为接受状态 | `admin:job:execution:cancel` |
| POST | `/executions/{id}/reconcile` | 仅核验 UNKNOWN 外部结果 | `admin:job:execution:reconcile` |
| POST | `/executions/{id}/retry` | 终态实例人工重跑，创建关联实例 | `admin:job:execution:execute` |
| GET/POST | `/calendars` | 查询/创建日历 | `admin:job:calendar:view/edit` |
| PUT | `/calendars/{id}` | 保存日历规则 | `admin:job:calendar:edit` |
| POST | `/calendars/{id}/dates/preview`、`/dates/import` | 预览/保存日期例外 | `admin:job:calendar:edit` |
| GET | `/circuits` | 熔断状态、策略来源、下次探测 | `admin:job:circuit:view` |
| POST | `/circuits/{id}/reset` | 审计化重置 | `admin:job:circuit:edit` |
| GET | `/overview`、`/nodes`、`/queue` | 概览、节点能力、队列诊断 | `admin:job:monitor:view` |
| GET/PUT | `/settings` | 查询/完整保存内核配置 | `admin:job:config:view/edit` |

表中 `view/edit` 表示按 HTTP 读写分别使用对应权限码，不是包含斜杠的实际权限字符串。通用入口操作签到命名空间时，还需满足签到业务权限，见 §15。

### 13.3 签到业务接口

前缀：`/api/v1/admin/plugin/checkin`。

| 方法 | 相对路径 | 功能 |
| --- | --- | --- |
| GET/POST | `/sites` | 列表/创建站点 |
| GET/PUT/PATCH | `/sites/{id}` | 详情、完整保存、局部启停 |
| POST | `/sites/{id}/archive` | 归档并处理关联任务 |
| GET/POST | `/sites/{id}/workflow-versions` | 历史版本/保存新草稿 |
| POST | `/workflow-versions/{id}/validate`、`/publish` | 静态校验/发布；不进行真实签到 |
| POST | `/sites/{id}/apply-job-template` | 对选中账号批量应用调度和策略 |
| GET/POST | `/accounts` | 按站点筛选/创建账号与任务草稿 |
| GET/PUT/PATCH | `/accounts/{id}` | 无秘密详情、完整保存、局部启停 |
| POST | `/accounts/{id}/archive` | 停止任务并按合同清理凭据 |
| POST | `/accounts/{id}/cookie-imports` | 创建候选 Cookie 导入及身份验证 |
| POST | `/accounts/{id}/authorizations` | 创建设备码授权尝试 |
| GET | `/auth-attempts/{id}` | 读取当前授权进度与短期验证信息 |
| POST | `/auth-attempts/{id}/cancel` | 取消当前授权尝试 |
| POST | `/accounts/{id}/session/validate`、`/refresh`、`/revoke` | 校验、能力允许时刷新、显式撤销本地会话 |
| POST | `/accounts/{id}/executions` | 经通用服务人工执行 |
| GET | `/daily-results`、`/statistics` | 按业务日期查看成果、连签和奖励摘要 |
| GET/POST/PUT | `/providers`、`/providers/{id}` | Provider 配置查询、创建、更新 |
| GET/POST/PUT | `/proxy-groups`、`/proxy-groups/{id}` | 代理分组查询、创建、更新 |
| GET/POST/PUT | `/proxy-nodes`、`/proxy-nodes/{id}` | 代理节点查询、创建、更新 |
| POST | `/proxy-nodes/{id}/probe` | 异步健康检查 |
| POST | `/proxy-groups/{id}/archive`、`/proxy-nodes/{id}/archive` | 有引用时先停用/解除引用，再归档 |
| GET | `/executions/{id}/artifacts/{artifactId}` | 鉴权读取截图等附件 |

路由表中组合方法按对应集合/详情资源拆分实现，不把 GET/POST/PUT 注册到含糊的同一处理方法。Provider 和代理更新使用各自专门 DTO。

### 13.4 请求示例

触发器创建：

```json
{
  "expectedDefinitionVersion": 3,
  "name": "每天上午签到",
  "type": "CRON",
  "expression": "0 30 8 * * *",
  "timezone": "Asia/Shanghai",
  "misfirePolicy": "FIRE_ONCE",
  "misfireGraceSeconds": 60,
  "catchUpLimit": 1,
  "catchUpAgeSeconds": 86400,
  "jitterSeconds": 0,
  "calendarId": null,
  "enabled": true
}
```

任务策略完整保存中的策略片段（每项支持继承/覆盖；示例为覆盖）：

```json
{
  "retry": {"maxAttempts": 3, "strategy": "EXPONENTIAL", "baseSeconds": 30, "maxSeconds": 600},
  "timeout": {"attemptSeconds": 180, "executionTtlSeconds": 3600},
  "circuit": {"enabled": true, "failureThreshold": 5, "cooldownSeconds": 300, "halfOpenPermits": 1, "recoverySuccesses": 1},
  "retention": {"executionDays": 90, "logDays": 30, "artifactDays": 7}
}
```

人工执行及成功入队响应：

```json
{
  "requestId": "manual-checkin-20261116-a1",
  "expectedVersion": 3,
  "reason": "检查新配置"
}
```

```json
{
  "code": 200,
  "msg": "成功",
  "data": {
    "executionId": "1000201",
    "state": "READY",
    "duplicateRequest": false,
    "dedupExpiresAt": "2026-12-16T10:00:00Z"
  },
  "timestamp": 1794823200000
}
```

此处时间和 ID 为文档示例，成功入队不表示签到已成功。执行结果通过 executionId 查询。

### 13.5 保存与清空语义

| 入口 | 省略 | null/空值 | 额外要求 |
| --- | --- | --- | --- |
| 创建 | 必填缺失报参数错误 | 只接受合同允许的可空字段 | ID、状态机内部字段、审计字段由服务端控制 |
| PUT 完整保存 | 必填字段仍需提供 | 可空字段 null 明确清空 | 只 SET 本次操作允许的配置字段，不回写运行态 |
| PATCH 局部更新 | 保留现值 | 可清字段通过 presence-aware DTO 清空；其他 null 校验失败 | 锁内合并有效状态验证，仅写提供字段 |
| 凭据更新 | 保留旧值 | 空输入表示保留；清除走专门 revoke/clear 操作 | 页面从不把星号掩码作为真实密钥发回 |
| 代理开关关闭 | — | groupId 一并清空 | 重新开启需有效 groupId |
| 策略覆盖移除 | — | 显式 null 恢复继承 | 返回有效值及来源，前端展示区别 |

校验与写入白名单共用公开 Service；Controller 负责 DTO、权限、响应包装，不在 Controller 拼装任意数据库更新。

### 13.6 细分错误与冲突返回

拟登记的错误族包括 VERSION_CONFLICT、INVALID_CRON、NO_NEXT_FIRE、PREVIEW_LIMIT_REACHED、HANDLER_UNAVAILABLE、PROXY_GROUP_REQUIRED、PROXY_UNAVAILABLE、SESSION_REQUIRED、SUBJECT_MISMATCH、PROVIDER_CAPABILITY_MISSING、EXECUTION_BUSY、EFFECT_UNKNOWN。实施时分配仓库唯一错误码及字典文案。

版本冲突返回 `currentVersion`、`conflictFields`，保留用户草稿。参数错误返回字段路径。UNKNOWN 返回核验入口与受阻原因，不以普通“失败，可重试”按钮误导操作。

<a id="ui"></a>
## 14. 后台页面与交互

### 14.1 任务中心

顶部分为“任务、执行记录、日历、运行监控、设置”。列表采用已有 PageHeader、FilterBar、DataTable、SectionCard 等组件，遵循 [UI 指南](UI_GUIDE.md)。

任务列：名称、业务类型、状态、触发方式、时区、下次计划、最近结果、有效优先级；筛选含命名空间、状态和 Handler。行操作包括详情、编辑、预览、执行、暂停、归档，按权限及当前状态展示。

任务编辑分步：基本信息与 Handler 参数 → 触发器 → 重试/超时/并发 → 熔断与保留 → 确认差异。Cron 有预设与原始输入，明确五段归一结果；预览显示计划时刻、UTC、本地偏移和抖动范围。

执行详情展示四段时间线：计划/排队 → 领取与重试 → 业务步骤 → 最终结果。提供尝试切换、日志游标续读和取消请求状态。UNKNOWN 独立样式显示“待核验”，仅展示查询核验与受控处置入口。

### 14.2 签到管理

- 站点列表：启停、账号数、今日已验证成果、待授权、失败/待核验数。
- 站点详情页签：基本信息、账号、工作流版本、任务策略、运行记录、成果日历。
- 账号表单：标签、预期身份、授权方式；代理只出现“使用代理池”与分组下拉；关闭时下拉卸载并从有效 payload 删除。
- Cookie 模态框：粘贴/导入、可选首登会话引导、目标域预览、验证结果；保存后只显示条数、最后验证时间和状态。
- 设备码模态框：Provider、验证链接、userCode、剩余时间、授权状态、取消按钮；关闭可继续后台轮询，再打开恢复同一 authAttempt。
- 代理页：分组和节点健康，支持异步探测；无健康节点是独立空态，区别于列表加载失败。
- 工作流页：结构化步骤表单、类型化字段、静态校验、版本 diff 和发布；不提供任意脚本输入框。

### 14.3 表单与异步约束

全局默认、任务覆盖和有效值同时可见。继承用独立“继承默认”选项，永久保留用独立选项，避免用含糊数字 0 让用户猜测。

页面统一使用 [API 客户端](../astral-front/src/api/client.ts)；枚举通过字典获取，未知值显示原始编码。授权页 2 秒查询一次后端状态、日志页 2～5 秒轮询；后台页面或不可见标签降频，卸载时取消请求，不改变后端授权状态。

切换账号、关闭弹窗、保存新版本或退出登录后，旧请求响应不覆盖当前状态。保存失败保留草稿；提交中的重复点击复用 requestId。异步选项加载失败时展示重试，不把失败当成“无分组/无 Provider”。

确认弹窗使用既有 AlertDialog；弹层遵循 Dialog 内 portal 与滚动规则。键盘操作、窄屏、深色和长日志可读性列为浏览器验收项，不以静态组件测试替代。

<a id="permissions"></a>
## 15. 权限、凭据与审计

### 15.1 权限划分

| 业务域 | 权限资源与操作 |
| --- | --- |
| 任务中心 | `admin:job:definition:view/edit`、`trigger:view/edit`、`execution:view/execute/cancel/reconcile`、`calendar:view/edit`、`circuit:view/edit`、`monitor:view`、`config:view/edit` |
| 签到 | `admin:checkin:site:view/edit`、`account:view/edit`、`workflow:view/edit`、`credential:edit`、`run:view/execute/reconcile`、`artifact:view`、`provider:view/edit`、`proxy:view/edit` |

后续缩写继承表中对应前缀，实际代码每项使用完整小写权限码。接口通过 `@RequiresPermission` 声明；公开 Service/命名空间策略承担跨入口业务约束。

通用任务 execute 对签到任务同时检查 `admin:checkin:run:execute`；读取其日志检查签到 run:view；核验与操作凭据分别有对应权限。插件内的便捷执行入口使用同一服务和相同规则，避免绕过。

可见性以当前管理员权限及命名空间范围为准；配置的站点账号不等于 Astral 管理用户身份。管理端身份门禁仍由宿主负责，App 身份不因有某个权限码而获得后台入口。

### 15.2 凭据管理

采用经核对的现有 AES-GCM 实现模式，由签到领域封装独立的 credential vault；具体 key 配置和轮换责任明确归宿主装配。复用算法不等于把签到业务直接耦合到 AI 服务类。

凭据普通出参只返回 `hasCookie/hasAccessToken/hasRefreshToken/credentialVersion/lastVerifiedAt`。密文也不从列表或详情回传。敏感请求体、Authorization/Cookie/Set-Cookie 头、Provider token 响应均从操作日志、异常和截图中排除。

密钥轮换按 keyId 支持旧密文读取、新写使用新密钥，后台分批重加密并校验；缺密钥时账号显示 CREDENTIAL_UNAVAILABLE，保留密文供恢复，不自动清空。

### 15.3 审计与更新约束

配置、凭据更换、发布、启停、执行、取消、核验、熔断重置和清理策略调整都记录操作者、对象、版本、requestId 及脱敏差异；凭据只记录 changed/cleared。

禁止全实体回写运行态。授权/权限缓存按既有提交后失效协议处理；业务事务回滚不发布配置变更事件。任何批量、Controller、内部工具和初始化入口都调用同一公开 Service。

<a id="observability"></a>
## 16. 通知、监控与统计

### 16.1 事件及可靠投递

| 拟新增事件 | 触发时机 | 默认行为 |
| --- | --- | --- |
| `jobExecutionFailed` | 最终失败/已确认超时 | 按任务和原因聚合，建议 30 分钟静默 |
| `jobCircuitOpened`、`jobCircuitRecovered` | 熔断状态转换 | 每次转换各一条 |
| `jobEffectUnknown` | 外部效果待核验 | 立即通知并保留待办状态 |
| `checkinAuthorizationRequired` | 凭据失效且缺少自动恢复能力 | 按账号及凭据版本去重 |
| `checkinAuthorizationCompleted` | 目标站会话验证完成 | 反馈授权发起人，可配置 |
| `checkinDailySummary` | 当日汇总触发器到期 | 按规则汇总成功、失败、待授权与漏签 |

事件按现有 `NotifyEventRegistry` 契约登记元数据，发送复用 `NotifyPublisher`。现有 EMAIL/SMS/INAPP 渠道按启用订阅规则投递；不在设计中虚构新的注册方法，也不默认要求每个事件必须开启全部渠道。

业务终态和 outbox 事件同事务提交。消费者领取事件后调用桥接，保存实际 `PublishResult`。内部依赖触发凭 eventId 幂等消费；通知渠道至少一次投递存在重复窗口，不承诺邮件或短信恰好一次。

部分渠道成功时保存逐项结果，首版不把整个事件盲目重发给所有渠道；自动选择性重试需宿主桥接具有可按投递项恢复的合同。没有该能力时标记 PARTIAL/DELIVERY_UNKNOWN，保留人工重投入口及重复提示。消息失败不反向改写签到成功。

静默、限额和模板由现有通知规则承担；业务仅补充事件去重。模板字段只含站点/账号标签、执行 ID、结果、错误族、时间及详情链接，不含凭据和原始授权 URL 参数。

### 16.2 监控指标

- 调度：计划到入队延迟、入队到开始延迟、到期队列长度、最老等待时长、漏触发数。
- 执行：各终态数量、Attempt 数、超时率、重试率、UNKNOWN 数量及最长等待时间。
- 资源：HTTP/浏览器并发、隔离 permit 数、域名限流等待、节点心跳和浏览器能力。
- 授权：待授权账号数、授权过期率、Provider 轮询/刷新失败、会话验证失败。
- 数据：日志写入速率、清理滞后、过期但被保留的证据量、outbox 堆积和部分投递数。

复用 Micrometer。标签只用 handlerType、状态、错误族等有限枚举；账号 ID、完整 URL、业务键进入鉴权日志，不作为高基数时序指标标签。

### 16.3 统计口径

“今日”默认采用所查看站点业务时区；跨站总览明确选择管理视图时区，按区间转换统计，避免把不同业务日直接混加。

Execution 成功率与账号签到覆盖率分开：前者统计已终结实例，后者统计当日应签到账号的已验证成果。ALREADY_DONE 计入覆盖率，不额外增加奖励次数；SKIPPED、WAITING_AUTH、UNKNOWN 单列，不伪装失败或成功。

连签按 `checkin_daily_result` 的业务日期连续性计算。展示“日历连续天数”和“计划日连续成功次数”时分别命名，周末排除不自动改写日历连续天数。站点不返回奖励数值时显示“未提供”，不估算奖励。

<a id="operations"></a>
## 17. 保留策略与运行管理

### 17.1 保留设置

| 参数 | 默认建议 | 解释 |
| --- | --- | --- |
| executionDays | 90 天 | 完整实例和尝试记录 |
| logDays | 30 天 | 步骤细节与诊断日志 |
| artifactDays | 7 天 | 截图等二进制附件 |
| dailyResultDays | 400 天 | 签到日成果及连签计算依据 |
| dedupDays | 30 天 | 人工请求去重身份，独立于运行细节 |

任务覆盖值 `null` 表示继承；`0` 表示永久保留；正数范围 1～3650 天。全局设置必须给出明确值，没有“再次继承”的含义。保留为 0 不表示关闭日志采集，采集另有独立开关。

有效配置要求附件与日志的生命周期不超过其父运行记录；父记录无限保留时子项可有限保留。UNKNOWN、活跃实例、未结束授权、未投递事件和未核验 operation 默认固定保留，单纯缩短日志天数不删除待核事实。

新实例冻结策略。修改默认值只影响新实例；“应用到已有历史”提供预览，显示预计删除数量、最早截止时间和被保护记录，再创建独立清理任务。业务成果保留独立于执行日志；运行详情清理后成果仍可用于去重及统计。

### 17.2 清理任务

清理器使用 `SYSTEM_RETENTION` 内置 Handler，默认每天 03:30 的显式配置时区执行，并支持手动预览。每批最多 1000 条、单批事务短于配置预算，按截止时间+ID游标推进；一个失败批次不跳过该游标范围。

顺序：标记过期附件 → 删除文件并确认 → 清理步骤日志 → 清理已终结尝试/实例 → 清理到期去重摘要、已投递事件与失效授权临时数据。保留业务账本的独立策略，不级联清空成果。

数据库与对象存储之间无跨系统事务，附件删除记录可重试；删除不存在的同一附件视为完成，实际引用仍存在的文件不删除。清理结果记录已删、保护跳过、失败和剩余数量。

### 17.3 启停与配置变更

启动顺序：Flyway → schema/序列和 Mapper 就绪 → Handler/Provider 注册 → 内置配置校验 → 节点能力登记 → 恢复扫描 → dispatcher/worker 开始领取。未达到依赖就绪状态时只提供诊断，不抢任务。

优雅停止：节点 DRAINING → 停止产生/领取 → 请求本节点运行任务在截止内收尾 → 持续续租 → 记录未完成状态 → 关闭浏览器上下文和网络资源。超出停机预算的外部副作用进入 UNKNOWN，其他节点按恢复协议核验。

数据库暂时失联时暂停新领取与副作用动作；内存队列不作为可恢复任务真源。节点恢复后依据 epoch 判定原任务所有权，不把失联期间结果强行覆盖新状态。

部署保持同一协议版本兼容；不兼容的 Handler/工作流 schema 返回明确阻挡原因。第一版部署默认关闭新 dispatcher，完成迁移和装配检查后开启；回滚停用该能力并保留表和记录，不通过删表回滚业务。

### 17.4 能力降级

浏览器 Worker 缺失只阻挡 BROWSER 任务；HTTP 任务继续。Provider 未配置只影响该授权方式。代理组不可用不改成直连。通知渠道异常不影响已提交业务终态。

数据库、主密钥或关键状态协议缺失时，相关能力显示不可用，不使用临时内存状态冒充持久执行。提供手动入口并不绕过这些必要依赖。

<a id="acceptance"></a>
## 18. 实施顺序与验收矩阵

### 18.1 实施包

| 阶段 | 产物 | 阶段完成条件 |
| --- | --- | --- |
| D1 模型与迁移 | 模块依赖、schema、增量 DDL、字典、权限、参数 DTO | 空库/升级/生成实体一致；无循环依赖；ID 自动填充生效 |
| D2 通用内核 | 任务定义、全部触发语义、实例化、claim/lease/epoch、日志 | 真实 PG 并发与故障恢复矩阵通过 |
| D3 签到闭环 | HTTP 工作流、账号资源、成果与 operation 账本、Cookie 导入 | 三类站点协议夹具可执行且证据准确；同日重复不重复计奖 |
| D4 授权与浏览器 | Device Flow、目标站会话桥接、刷新、Chrome 隔离 | Provider 协议夹具及浏览器身份/取消/隔离验收通过 |
| D5 运维能力 | 代理池、资源限额、熔断、outbox、保留与诊断 | 跨节点限额、代理失效、消息部分投递及清理保护正确 |
| D6 后台与整体验收 | 任务中心、签到配置、授权交互、监控、完整装配 | 类型/构建、真实 HTTP 会话及所涉及浏览器验收完成 |

这些阶段用于实施拆分，不缩减本文的完整范围。仅完成 D1/D2 不称为“签到功能全部完成”。实际 Provider/目标站适配名单在实施时作为集成清单登记，通用协议夹具通过不替代真实站点联调。

### 18.2 必测行为

以下全部为**待实施后的验收要求**，本次文档编写没有执行这些产品测试。

| 编号 | 场景 | 必须观察到的结果 | 验证层 |
| --- | --- | --- | --- |
| T01 | 五段/六段/非法 Cron | 规范化与保存/预览一致，非法字段有路径 | 单元+API |
| T02 | 春季 DST 缺失与秋季重复小时 | 缺失跳过，重复只取较早一次；UTC证据可核对 | 时间算法 |
| T03 | 月末、闰日、无下一次、预算耗尽 | 正确下次时刻或明确不同原因，查询有界 | 时间算法 |
| T04 | 重启后的每日窗口与 jitter | 已存计划不漂移，计划去重键不变 | PG+时钟控制 |
| T05 | 三种 misfire 与过期签到 | 合并/补跑/跳过数量正确，不补记昨日奖励 | PG+业务夹具 |
| T06 | 日历排除和补班日 | 日期例外优先，预览与执行一致 | 单元+API |
| T07 | 双节点同触发器同时入队 | 只有一个计划实例，游标不丢失 | 真实 PG 两连接 |
| T08 | 入队事务提交前/后进程中断 | 游标和实例共同回滚/恢复，零丢失窗口 | PG+故障注入 |
| T09 | 双节点争抢及旧 epoch 回写 | 同一有效所有者，旧续租/终态写入失效 | PG受控交错 |
| T10 | 发送前断开、发送后断开 | 前者可重试，后者 UNKNOWN 并先核验 | HTTP夹具+PG |
| T11 | 外部成功后进程退出 | 核验补记成果，不重复提交 | HTTP夹具+恢复 |
| T12 | 同账号多任务、不同账号并行 | 账号互斥、全局额度及公平队列成立 | 多Worker+PG |
| T13 | REPLACE 遇在途副作用 | 新实例等待旧任务确认，UNKNOWN不被越过 | PG+网络夹具 |
| T14 | 请求/步骤/尝试/实例各层超时 | 剩余预算裁剪正确，无线程无界等待 | 执行器 |
| T15 | 发布新版本、暂停、归档并发 | 快照稳定，即时禁用生效，事务无锁环 | PG+API |
| T16 | 人工 requestId 重复及参数冲突 | 返回同一实例；不同参数报冲突 | API+PG |
| T17 | 同日多次Cron、重试、人工重跑 | 触发记录均可见；日成果仅一条 | PG+业务夹具 |
| T18 | Cookie同名不同路径、跨域跳转 | 按域路径发送，无跨账号/跨站串用 | HTTP+浏览器 |
| T19 | 候选Cookie无效或身份不符 | 原有效凭据保留，错误可解释 | API+站点夹具 |
| T20 | Cookie-only站点需要重新登录 | 提前等待授权，不销毁唯一有效会话后空转 | 业务夹具 |
| T21 | 设备码 pending/slow_down/过期/否决 | 合规间隔、状态持久、终态停止轮询 | RFC协议夹具 |
| T22 | Provider已授权但站点交换失败 | 保留区别，账号不标会话可用 | Provider+站点夹具 |
| T23 | 无refresh token、轮换token并发 | 正确要求重授权；single-flight和版本保护 | PG+Provider夹具 |
| T24 | 旧授权轮询晚到、用户重新导Cookie | 旧generation不覆盖新凭据 | 受控并发 |
| T25 | 代理开关切换、缺分组、池全不可用 | payload清理、字段错误、无静默直连 | API+React |
| T26 | 登录链中节点失败、重试换节点 | 粘性保持或明确重建会话，不混用 | HTTP+浏览器 |
| T27 | 多节点origin限流与半开探测 | 总量限制正确，半开探测数不超额 | PG并发 |
| T28 | 鉴权失败与站点服务失败 | 熔断归因分开，手动暂停不自动解除 | 业务+PG |
| T29 | 宿主账号权限、通用入口跨域操作 | 权限叠加正确，App身份不过后台门禁 | 真实HTTP |
| T30 | 密钥/响应/日志/截图/错误输出 | 无秘密泄漏，候选与旧版本正确清理 | API+日志检查 |
| T31 | 通知成功/部分成功/未知 | 实际投递结果可追溯，签到成功不回滚 | 渠道边界夹具 |
| T32 | 缩短保留、永久保留、UNKNOWN记录 | 清理预览准确，业务成果与待核账本保留 | PG+附件存储 |
| T33 | Cookie导入、弹窗切账号、页面卸载 | 旧请求无覆盖，草稿/状态可恢复 | React+浏览器 |
| T34 | 双浏览器账号和代理并行 | 上下文、Cookie、缓存及出口隔离 | 真浏览器 |
| T35 | 节点停机/数据库失联/浏览器缺失 | 排空、恢复和能力降级符合合同 | 完整应用 |
| T36 | 新库/存量库/多节点迁移及序列 | 迁移正确，生成实体一致，无ID碰撞 | Flyway+PG |
| T37 | 宿主完整启动与登录会话 | readiness、加密登录、权限、恢复与登出真实成功 | 完整应用HTTP |
| T38 | 公开注册Handler用于非签到任务 | 无签到表依赖也可调度，停签到插件不影响它 | 模块装配+集成 |
| T39 | 单上游依赖与重复事件、成环配置 | 一次成功只触发一次；成环配置被校验拦下 | PG+API |
| T40 | 窄屏、深色、键盘、长日志、弹层滚动 | 可阅读可操作，权限与错误状态一致 | 真浏览器 |

### 18.3 验证与交付方式

遵循 [编码规范 §11](CODING_GUIDE.md#11-2026-11-全项目修复后的强制规则) 与 [验证规范](VERIFICATION_GUIDE.md)：后端运行实际 codegen、编译、格式检查及相关测试；Bean/依赖变更包含完整应用 readiness 和真实 HTTP 登录/会话；前端运行类型、格式、构建与所涉及浏览器验收。

PG 行锁、事务和部分索引以真实 PostgreSQL 验证；H2 和 mock 不替代。缺失 fixture 导致跳过的项目标为未执行。第三方请求使用可控 Provider/站点夹具，实际站点结果另列 Provider、Client 类型和目标站版本。

本次纯文档验收只检查内容一致性、引用、Markdown结构、JSON示例与改动范围，不启动服务、不执行迁移、不把预期测试写成已通过。

<a id="capacity"></a>
## 19. 容量目标与配置清单

### 19.1 初始容量目标

设计验证目标建议为 1 万个任务定义、每分钟 200 个到期实例、最多 100 个步骤/工作流；默认执行并发建议 HTTP 4、浏览器 2。它们是负载验证输入，并非已测吞吐保证。

正常资源充足时目标为调度到入队 p95 小于 3 秒；实际开始延迟另受并发、代理、限流和任务时长影响，监控分别显示。按每天 1 万次、每次 20 条日志计算，30 天约 600 万条日志，需提前验证索引、批量清理及存储容量。

高于验证规模时先测热点资源父行、日志写入、补跑扫描和浏览器内存，再决定分区/分片；首版无需以未经测量的数字宣称支持任意规模。

### 19.2 初值与边界

| 配置 | 默认建议 | 允许范围/语义 |
| --- | --- | --- |
| 扫描周期 | 1秒 | 1～60秒；不改变Cron本身的秒级表达能力 |
| 单轮触发器扫描批量 | 100 | 1～1000 |
| 节点HTTP/浏览器并发 | 4/2 | 1～128 / 0～32；0表示该节点无浏览器能力 |
| 全集群资源并发 | 显式设置 | 1～1024；节点和集群上限同时生效 |
| 租约/心跳 | 60/10秒 | 租约≥3倍心跳；租约30～600，心跳5～60 |
| maxAttempts | 3 | 1～10，含首次 |
| attemptTimeout | 180秒 | 1～3600；浏览器特定长任务另有明确能力上限 |
| executionTtl | 3600秒 | 1～604800；签到还受业务日结束裁剪 |
| jitterSeconds | 0 | 0～300，默认关闭 |
| catchUpLimit/age | 20次/24小时 | 1～1000次、1秒～30天；签到继续按业务日限制 |
| 熔断阈值/冷却/半开 | 5/300秒/1 | 阈值1～1000；冷却1～86400秒；半开1～10；关闭用 enabled=false |
| origin 每分钟请求额度 | 60 | 1～60000；0为显式不限，仍受执行并发限制 |
| 保留天数 | 90/30/7/400 | null继承、0永久、1～3650；见§17的关联约束 |
| 单日志/响应/工作流大小 | 16KiB/2MiB/256KiB | 服务端限制，超限截断摘要或终止解析并记录原因 |
| Cookie导入大小 | 256KiB | 最多300条，单条值8KiB；超限有字段提示 |
| 单次清理批量 | 1000 | 1～10000；按事务耗时继续限流 |

关闭熔断用布尔值；阈值不承担开关语义。手动执行、调试、授权刷新和代理探测同样使用有界执行器。所有可配置参数的初值和有效来源在管理页可见。

<a id="references"></a>
## 20. 版本修订及依据

### 20.1 本版对 v4 的修订

| v4 中的问题 | v5 处理 |
| --- | --- |
| 内核只有队列/日志，计划字段留在签到站点 | 增加独立任务定义与触发器，通用页面/API归属job |
| 当日业务键与触发唯一键混用 | 调度、人工请求和业务成果三层去重 |
| CAS推进计划与入队未明确同事务 | 明确原子实例化、游标与唯一键 |
| 租约过期直接重新执行 | epoch条件写、外部动作账本及UNKNOWN核验 |
| CLICK在HTTP中退化GET、按钮缺失算成功 | 执行器能力校验，使用目标站明确成果证据 |
| Provider Token默认成为网站会话 | ProviderGrant与SiteSession分层，要求真实桥接能力 |
| 所有设备码都带refresh且提前6h刷新 | refresh可选、按实际有效期刷新及轮换保护 |
| 代理只靠nullable group推断 | 明确useProxyPool+group配对，登录链粘性和无直连回退 |
| 四种授权方式被写成用户全部选定 | 确认Cookie与Device Flow；其他能力按适配器扩展定义 |
| Seed SQL被描述为自动触发实体发号 | 区分Flyway直写与应用自动填充，补充序列高水位合同 |
| 枚举、服务、接口和清理归属不一致 | 按宿主/插件分层，详细字段、API、状态及验收逐项对应 |
| “终稿无遗留”“日常零人工”作为无条件结论 | 明确第三方会话能力、失效重授权、待核验和待实施状态 |

### 20.2 仓库与协议依据

- [编码规范](CODING_GUIDE.md)：写入白名单、并发父锁、外部副作用 UNKNOWN、凭据与日志、生成器合同。
- [验证规范](VERIFICATION_GUIDE.md)：文档验收与实施后的分层证据要求。
- [UI 指南](UI_GUIDE.md)：共享组件、条件表单、主题及实际浏览器交互要求。
- [根 Maven 配置](../pom.xml)：既有 reactor 和版本基线；本文新增模块尚未接入。
- [Spring CronExpression](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/scheduling/support/CronExpression.html)：六字段表达式和下一时刻计算；持久调度语义由本文另行规定。
- [RFC 8628](https://datatracker.ietf.org/doc/html/rfc8628)：设备授权、用户确认、轮询与标准错误响应。
- [RFC 6265](https://www.rfc-editor.org/rfc/rfc6265)：Cookie域与路径匹配基础；浏览器附加属性由所选驱动真实能力补充验证。

本设计的完成标准是实施者能据此拆分开发任务，明确每个入口、状态转换、失败处理和验收证据。产品功能完成标准以 §18 的实际执行结果为准。
