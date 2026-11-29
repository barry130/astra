# Astral 定时任务中心与自动签到插件详细设计

> 版本：v5.1 · 完整范围评审修订；日期：2026-11-17。
> 状态：设计修订，待实施验证。本文描述拟建设的系统，不把设计完成表述为产品已实现。
> 仓库核对基线：`527bc76f32a9e8e63c22d20b85471f494e57d599`。
> 交付约束：全部已列能力在本次完整开发中交付，包含 DEPENDENCY、完整日历、浏览器、授权、代理、恢复及运维；不存在把这些能力移到 V2 的安排。D1～D6 仅是实施顺序，全部验收通过才算完成。
> 本轮修订对象为设计文档；v5.1 是文档修订号。保留不可变的 [v5 评审基线](checkin-design.v5.review-baseline.md)，问题处理对应表见 §20.3。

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
- 单机与多实例使用同一持久协议。设计未引入分片广播、多上游AND汇合、跨地域主主调度及通用脚本平台；DEPENDENCY与完整日历按本文合同全部交付。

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

账号先用实体插入取得 accountId，再以 `owner_namespace=checkin、job_code=account:{accountId}` 创建定义并回填 job_definition_id；三步同事务，账号名/站点名变更不改变 job_code。提交后的账号始终有唯一任务绑定，创建失败无半绑定草稿。账号 `session_health=UNVERIFIED/VALID/EXPIRED/REVOKED/CREDENTIAL_UNAVAILABLE`，页面“可执行”是启用状态、VALID 和执行器能力的派生值，不复用 Execution 的 READY 枚举。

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

### 3.4 请求身份、执行身份与业务身份

| 层次 | 身份 | 生命周期 |
| --- | --- | --- |
| 调度执行 | `SCHEDULE:{triggerId}:{scheduleVersion}:{scheduledForUtc}` | 确定性的 executionKey，同一计划只物化一次 |
| 依赖执行 | `DEPENDENCY:{triggerId}:{subscriptionVersion}:{upstreamEventId}` | 确定性的 executionKey，同一订阅版本只消费一次 |
| 人工请求 | `MANUAL:{definitionId}:{requestId}` | requestIdentity，受去重窗口约束 |
| 人工执行 | `MANUAL:{definitionId}:{requestId}:{dedupGeneration}` | executionKey；新接受一代请求时生成 UUID 代次，永不复用 |
| 签到成果 | `CHECKIN:{siteId}:{accountId}:{businessDate}` | businessKey，只由目标站成功证据建立 |

`job_execution.execution_key` 在记录存续期间 UNIQUE，任何被清理的执行键也不主动复用。`job_dedup` 保留请求代次和轻量结果，不把默认 30 天人工请求窗口等同于默认 90 天执行详情保留。

人工派发先锁 Definition，再查询该 `requestIdentity` 的最新代次；并发创建、重跑和去重清理共用此父锁。`UNIQUE(request_identity,dedup_generation)` 与 `UNIQUE(execution_key)` 兜底；同身份历史可多代，但只在上一代窗口已过且执行终结后接受新代，绝不由并发请求各生成一份 UUID。锁内原子写去重记录和 Execution，失败共同回滚。

`requestHash` 是规范化请求语义的 SHA-256，含操作类型（MANUAL/RERUN/REPLAY）、目标定义、请求提供的 expectedVersion、sourceExecutionId、版本选择、参数和策略覆盖；不含 reason、传输追踪 ID 或当前时间。同一业务操作从通用 API 和签到便捷 API 进入时归一成相同操作类型。先鉴权和匹配已有 hash，再校验新请求的实时版本；相同请求的 HTTP 重试不因后台版本变化失去原回执。

| 请求身份当前情况 | 同 hash | 不同 hash |
| --- | --- | --- |
| 窗口仍有效（含永久保留） | 返回原 executionId 与摘要 | `REQUEST_ID_CONFLICT` |
| 窗口已过但旧代仍活跃或 UNKNOWN | 返回旧代，`dedupProtected=true` | `REQUEST_ID_ACTIVE` |
| 窗口已过且旧代终结 | 新代次、新执行键、新窗口 | 作为新代请求接受 |

`windowExpiresAt=null` 表示永久；活跃保护不伪造新的到期时间。执行详情提前清理后仍返回去重摘要、原执行引用和 `detailsRetained=false`；因此 execution_id 可空，execution_ref 永久保存于该回执。计划去重按游标和补跑窗口保护，依赖回执保留至事件所有内部投递终结；三类记录各用自己的保留规则。

自动重试保持 executionId 和 executionKey，新增 Attempt。人工 `POST /executions/{id}/retry` 仅接受 FAILED/TIMED_OUT/CANCELLED/SKIPPED 源实例，必须带新的 requestId；同一重跑请求的 HTTP 重试复用这个新 requestId 并返回同一子实例。与源请求相同的 requestId 返回 `NEW_REQUEST_ID_REQUIRED`，创建记录写 `retryOfExecutionId`。默认采用源业务日期和工作流快照，源日期过期时返回 `EXECUTION_EXPIRED`；选择今天执行应走普通人工入口，显式选用当前配置。UNKNOWN 只走核验，SUCCEEDED 的再次触发走普通人工入口并查询已有日成果。

同日多次计划、依赖和人工请求均可留下独立 Execution，但日成果仍只有一条。数据库唯一键在记录存续期约束本地重复，已清理事件不从备份自动重放；恢复旧库必须先停止外部执行并核验游标和远端成果。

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

人工执行直接调用触发服务，不必创建永久的 MANUAL 触发器。依赖触发只接收单上游成功事件；建边时检查同命名空间、可见权限与环路，上游事件 ID 参与去重，不以日志轮询生成下游。

FIXED_DELAY 首次 next_fire_at=max(anchorAt或创建时间,startAt)，后继由前驱终态推进。物化事务写 last_execution_ref=本周期Execution、delay_pending=true、next_fire_at=NULL；UNKNOWN/授权等待不产生后继。所有终态（含FAILED/CANCELLED/SKIPPED）提交先按日历协调→Definition→Trigger→Execution锁序，若 delay_pending=true 且指针仍指向本周期实例，以当前触发器delay和日历从 finished_at+delay 计算下一点，并原子清除delay_pending；PAUSED保存待恢复的下一点。日历停用时仅提交Execution终态，保留delay_pending及指向该终态的引用，启用后由同一补偿扫描按原finished_at计算，不提前清标志；ARCHIVED不再推进并清pending。日历改版保留在途指针，不能因Execution的旧scheduleVersion而漏掉推进；手动reset显式清指针、清pending、增加schedule_version并重建anchor，旧实例晚到终态不覆盖新游标。

维护器额外扫描(type=FIXED_DELAY,delay_pending=true)且被引用执行已终结的记录，按同样指针CAS补偿；正常路径终态与推进同事务，补偿还负责日历恢复及升级/运维异常。清理跳过仍被delay_pending指针引用的实例。人工执行、retry和replay虽可关联trigger，都不设置此周期指针，永不推进原定时链。周期等待期间修改日历仅改变后继规则，已有待执行实例保持原快照。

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

`DAILY_WINDOW` 要求开始时间早于结束时间，跨午夜需求通过两条触发器表达。随机值在当天第一次规划时生成并存入触发器的下一次时刻；重启和预览复用已存值。同一业务日的多触发仍由业务成果去重。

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

通用默认 `SKIP`。签到模板建议 `FIRE_ONCE`，且只在原业务日有效期内执行；跨日漏签只留下漏签记录。`FIXED_DELAY` 只处理一个已确定的候选；该候选misfire且策略SKIP时，物化一条SKIPPED(MISFIRE)并以其实际finished_at+delay续排；FIRE_ONCE/CATCH_UP均只补这一条，日历排除先顺延候选，不混作misfire。计划有效期、日历过滤和暂停优先于补跑。

旧版 `RUN_ONCE/RESCHEDULE_NOW` 合并为含义确定的 `FIRE_ONCE`。若用户主动“从现在重置间隔”，使用专门的 trigger reset 操作，增加计划版本并重置 anchor，明确区别于 misfire。

### 4.7 修改、暂停与删除

- 保存配置使用 `expectedVersion`；版本冲突返回当前版本及冲突字段提示。
- 暂停定义阻止产生和领取新实例；默认保留待跑实例并标为BLOCKED(PAUSED)、保存available_at与wait_kind，运行中实例继续。界面另提供“暂停并请求取消运行实例”。
- 恢复时对过期实例终结为SKIPPED(EXPIRED)，有效实例用§5.4统一恢复函数，保留available_at与wait_kind；暂停期间计划按misfire处理。
- 触发器只用 `status=ACTIVE/PAUSED/COMPLETED/ARCHIVED` 表示生命周期，避免额外 enabled 产生矛盾组合。PAUSED 停止新物化，已有实例按快照继续；暂停全部领取用 Definition.pause。ONCE 物化后为 COMPLETED，next_fire_at=NULL；重新安排须 reset 并增加 schedule_version。
- `archived_at/archived_by` 保存归档证据，`DELETE /triggers/{id}` 是归档入口，带 expectedVersion；重复归档返回当前结果。归档只停止新物化，历史和已入队实例保留，取消必须显式请求。ARCHIVED 不恢复编辑，可复制成新 triggerId，schedule_version 从 1 开始。
- Definition 归档需先暂停并排空或取消所有活跃实例；UNKNOWN 未处置前显示归档待处理，不假装已终止。
- `DEPENDENCY` 的成功含 `SUCCESS` 与 `ALREADY_DONE`，失败、取消、跳过均不触发下游；事件重复投递不重复入队。

### 4.8 依赖事件与日历版本

`DEPENDENCY` 消费已提交的成功事件，eventId 使用不可复用 UUID。上游终态事务持命名空间图共享锁，读取当前 ACTIVE 订阅并把 `triggerId/subscriptionVersion/scheduleVersion` 接收者快照写入 outbox；配置边变更持同一图排他锁。这样新增订阅与上游成功按提交顺序串行确定归属，不用事务开始时间或墙钟碰巧相等判断先后。

`job_dependency_subscription` 保存每个版本的 upstreamDefinitionId、effectiveFrom/To、配置快照及失效原因；triggerId+subscriptionVersion 唯一。改边、暂停/恢复、归档在图排他锁内关闭旧版，恢复产生新订阅版本；成环校验包含所有未归档边（含暂停边），并发建边也进入同一锁。一个 trigger 只接一个上游，多个 trigger 是 OR，无隐含 AND 汇合。

消费时每个目标有 `job_event_delivery(kind=DEPENDENCY)`，键为 `eventId + triggerId + subscriptionVersion`；下游 `executionKey=DEPENDENCY:{triggerId}:{subscriptionVersion}:{eventId}`。创建 Execution、去重回执和投递 DONE 同事务；崩溃重放仍只一份。目标版本已关闭则写 `SKIPPED(SUBSCRIPTION_REPLACED)`，不把旧事件注入新边；Definition 暂停则保留 PENDING，恢复按原事件有效期处理。事件 outcome 仅 SUCCESS/ALREADY_DONE，payload 含 upstreamExecutionId、definitionId、occurredAt 和接收者版本。一个成功终态只发一条业务完成事件，通知重投不新造此事件。

`POST /triggers/{id}/replay` 可显式回放选定成功 eventId，需执行权限、新 requestId、expectedVersion，操作类型 REPLAY，按当前订阅版本和当前时间创建独立人工执行，审计关联原事件；不冒充原事件未被消费。原事件已清理则返回 EVENT_NOT_RETAINED。

日历修改先持日历协调排他锁，再按 §6.6 锁全部引用定义/触发器；递增 calendar.version 和各 trigger.schedule_version，更新 calendar_version，重算未物化的计划点。触发器绑定/解绑和物化取同一协调共享锁并在父锁后复核引用，读到变化则释放重试，避免漏掉并发新增引用。一次变更最多 1000 个引用触发器，超过时导入预览返回 CALENDAR_CHANGE_TOO_LARGE，按日历拆分配置；事务锁超预算整笔回滚。已入队实例冻结原计划、工作流、日历和业务日，不静默改写；可预览并显式批量取消。

日历按自身 IANA 时区将候选 UTC 时刻映射为日期。日期 ALLOW/DENY 覆盖星期规则，ALLOW 仅放行已有触发候选，不额外产生一次 Cron。ONCE/DEPENDENCY 落在排除日生成 SKIPPED(CALENDAR_EXCLUDED) 回执；周期类找下一合法候选，FIXED_DELAY 从前次终态+delay 起顺延至允许日的首个合法时刻。日历停用时引用触发器显示阻挡且不推进游标；恢复按 misfire，已入队不变。规则预览与导入分别带 expectedVersion/内容hash、最多3660个日期，重复日期给冲突清单，确认后单事务写入。

<a id="execution"></a>
## 5. 执行状态机与并发

### 5.1 状态定义

Definition：`DRAFT / ACTIVE / PAUSED / ARCHIVED`。

| Execution 状态 | 含义 | 后续动作 |
| --- | --- | --- |
| `SCHEDULED` | 已物化，等待 availableAt | 到期转 READY |
| `READY` | 已到期，等待领取 | 领取后 RUNNING |
| `RUNNING` | 有有效租约的 Worker 正在执行 | 成功、失败、等待或取消 |
| `RETRY_WAIT` | 已判定可重试，等待退避时刻 | 到期回 READY |
| `WAITING_AUTH` | 等待人工导 Cookie 或完成授权 | 授权完成后经restoreWaiting恢复 |
| `BLOCKED` | 被暂停、熔断、资源或插件状态阻挡 | 条件解除后经restoreWaiting恢复 |
| `UNKNOWN` | 外部副作用可能已成功，结果待核 | 查询对账或人工核验 |
| `SUCCEEDED` | 已验证成功 | 终态；outcome=SUCCESS/ALREADY_DONE |
| `FAILED` | 已确认失败且无剩余自动重试 | 终态 |
| `TIMED_OUT` | 已确认执行停止且超时 | 终态 |
| `CANCELLED` | 已确认停止且无待核副作用 | 终态 |
| `SKIPPED` | 过期、并发跳过、日历等明确原因 | 终态，不计失败 |

Attempt 使用 `kind=EXECUTE/RECONCILE` 区分写执行与只读核验，状态为 `RUNNING/SUCCEEDED/FAILED/TIMED_OUT/CANCELLED/LOST/UNKNOWN`。无未核动作的授权等待释放线程与普通额度；恢复创建新 Attempt。RECONCILE Attempt 运行时 Execution 保持 UNKNOWN，独立核验租约限制同一实例只有一个核验者。

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED
    SCHEDULED --> READY: availableAt 到期
    [*] --> READY
    READY --> RUNNING: claim 与额度成功
    READY --> BLOCKED: 运行条件变化
    BLOCKED --> READY: 条件恢复且已到 availableAt
    BLOCKED --> SCHEDULED: 恢复后仍待计划时刻
    BLOCKED --> RETRY_WAIT: 恢复后仍待原退避
    RUNNING --> RETRY_WAIT: 可重试且无未知副作用
    RETRY_WAIT --> READY: 退避到期
    RUNNING --> BLOCKED: 即时门禁且无未核动作
    RUNNING --> WAITING_AUTH: 需要人工授权
    WAITING_AUTH --> READY: 授权完成且已到 availableAt
    WAITING_AUTH --> SCHEDULED: 授权完成仍待计划
    WAITING_AUTH --> RETRY_WAIT: 授权完成仍待退避
    RUNNING --> UNKNOWN: 请求结果或停止结果不确定
    UNKNOWN --> SUCCEEDED: 查询确认已成功
    UNKNOWN --> RETRY_WAIT: 停止已确认且核实未完成并有重试配额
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

人工执行遵循相同资源与幂等约束；“立即执行”仅表示立即排队，返回 executionId。并发策略在入队事务中持 Definition 父锁决策，在 claim 再复核。策略占用集合为该定义未终结的 SCHEDULED/READY/RUNNING/RETRY_WAIT/WAITING_AUTH/BLOCKED/UNKNOWN；SERIAL 按 scheduled_for、id 确定最老实例占队首，等待授权或核验时后继不越过，直到过期、终结或人工处置。PARALLEL 限制真正占用的 ACTIVE+QUARANTINED permit，排队记录不占执行并发。

SKIP_IF_RUNNING 的精确定义是存在上述未终结前驱时，新记录直接 SKIPPED(CONCURRENCY)，保证双节点同时入队结果一致。REPLACE 为新实例持久 `replaces_execution_ids`，向旧实例请求取消；第三次替换会将之前仍排队的替代者取消，并继承其仍未终止前驱集合。新实例只有所有前驱停止且无未核动作时才可 claim；deadline 到期自身 SKIPPED，绝不把 UNKNOWN 强制当作结束。取消请求时间与停止确认时间分列，重试发送取消命令幂等。

### 5.3 资源额度与优先级

- 用 `job_resource` 定义全局 HTTP/浏览器、Handler、任务、站点和账号额度；`job_permit` 记录已领取额度。
- 按固定资源键顺序锁父行，核对有效 permit 数量后整体取得额度，部分失败整体回滚。
- 所有 READY 均满足 available_at≤now；未来就绪的实例使用 SCHEDULED，RETRY_WAIT 专指技术重试退避。就绪后设置 ready_since，调度抖动和授权等待不累计 aging。
- 基础 priority 为 0～9；`effective_priority=min(9,priority+floor((dbNow-ready_since)/agingSeconds))`，默认 agingSeconds=60。入 READY 时写 effective_priority 和 next_age_at；维护器每5秒按(next_age_at,id)分批提升，跨过多个档位直接补算，封顶后 next_age_at=NULL。RESOURCE_BUSY阻挡保留ready_since/有效优先级并设aging_eligible=true，重获资源时继续原等待年龄；用户暂停/授权等待/未来计划则清空，下一轮就绪重计。
- claim 按 effective_priority DESC、scheduled_for ASC、id ASC 有界取候选。部分索引 `(effective_priority DESC,scheduled_for,id) WHERE state='READY'` 服务排序，`(next_age_at,id) WHERE aging_eligible=true` 服务提升（READY及RESOURCE_BUSY等待）；不先截前100条再在内存老化，以免饿死未入候选集的任务。多租户/资源争用按 namespace 轮换候选批次。
- 降低并发上限不强杀现有运行，新领取等待到占用低于新上限。扩容立即可见；队列升优先级不越过账号隔离和 SERIAL 前驱。

### 5.4 运行中条件变化的状态合同

每次外部动作前复核 executionId、ownerId、ownerEpoch、有效租约及即时门禁。下表“无未核动作”包含已确认的前序动作和已持久检查点；“有未核动作”指 PREPARED/SENT/UNKNOWN 尚未解决，或旧执行器停止未确认。一次成功退出动作已确认后遇到授权失败，可以 WAITING_AUTH，不因曾经存在任意副作用就永久 UNKNOWN。

| 条件 | 无未核动作且已确认执行器停止 | 有未核动作或停止未确认 | retry_count |
| --- | --- | --- | --- |
| 账号/站点/插件停用、工作流撤销或Handler暂缺 | Attempt=CANCELLED(reason)，Execution=BLOCKED | Attempt/Execution=UNKNOWN | 不增加 |
| 熔断 OPEN、代理路由失效 | Attempt=CANCELLED(reason)，Execution=BLOCKED | Attempt/Execution=UNKNOWN | 不增加 |
| 凭据失效、撤回或版本变化需重新验证 | Attempt=CANCELLED(AUTH_REQUIRED)，Execution=WAITING_AUTH | Attempt/Execution=UNKNOWN | 不增加 |
| 用户取消、REPLACE | Attempt/Execution=CANCELLED | Attempt/Execution=UNKNOWN，保留 cancel_requested_at | 不增加 |
| 尝试超时 | Attempt=TIMED_OUT；有预算时 RETRY_WAIT，否则 Execution=TIMED_OUT | Attempt/Execution=UNKNOWN | 安排技术重试时增加 |
| 实例 deadline 到期 | Attempt/Execution=TIMED_OUT；未开始的实例 SKIPPED(EXPIRED) | 保持 UNKNOWN 并标 deadline_elapsed | 不安排新的写重试 |

无未核动作的 BLOCKED/WAITING_AUTH/CANCELLED 释放所有执行 permit。UNKNOWN 的账号逻辑隔离 permit 保留；网络/浏览器物理 permit 只有关闭或进程停止确认后释放，未确认时也转 QUARANTINED，防止实际运行超额。一次已验证签到成功优先收敛成果，不因稍晚的取消请求抹去成功证据。

停用服务只提交控制标志和持久唤醒事件，运行 Worker 在动作边界停下并确认；维护器处理失联。Definition 单纯 PAUSED 允许已运行实例收尾，只有“暂停并取消”设置取消请求。阻挡解除或授权完成统一调用restoreWaiting：先查deadline与其余门禁；available_at>dbNow时，wait_kind=RETRY回RETRY_WAIT，其余回SCHEDULED，否则回READY。不刷新原available_at、不重复扣retry_count；claim还须再次校验available_at≤dbNow。授权恢复不自动重放UNKNOWN。

fencing 条件写影响行数为0时停止新增动作。旧 Worker 已发送网络请求仍可完成，epoch 只保护本地账本；释放隔离和重试必须符合 §6.5 的停止证明及远端核验。

<a id="recovery"></a>
## 6. 事务、租约与故障恢复

### 6.1 触发实例化事务

扫描器每轮查询有界候选列表，每个触发器按以下次序完成短事务：

1. 如引用日历先取协调共享锁，再锁 Definition、Trigger 及必要业务父行，复核状态、计划版本、日历版本和 nextFireAt。
2. 用数据库当前时刻计算允许生成的计划点和 misfire 处理。
3. 合并策略，冻结工作流版本与非敏感业务参数，生成去重键。
4. 按并发策略物化 Execution 和去重回执，availableAt 在未来则 SCHEDULED，否则 READY；使用 INSERT … ON CONFLICT DO NOTHING RETURNING 或等价 savepoint，冲突后查询已有记录，不在已中止的 PG 事务里继续 SQL。
5. 在同一事务内更新 `nextFireAt`、累计漏触发摘要及计划游标。
6. 提交后实例对消费者可见。事务失败则实例和游标同时回滚。

可以用 CAS 辅助版本校验；“先推进计划，事务外再插队列”不属于本设计。大批补跑分批处理，每批仅推进已完成持久化的范围。

### 6.2 领取与续租

Worker 先只读获取至多100个候选 ID，再按 §6.6 锁父行和资源，最后对 Execution 使用 `FOR UPDATE SKIP LOCKED`。所有可能争用的前置父锁使用 NOWAIT，单候选事务 `lock_timeout=50ms`、`statement_timeout=500ms`；锁繁忙回滚并换另一候选，20～100ms 有界抖动重排，不让热点账号阻塞整个扫描批次。固定租约条件更新也受短 SQL 超时约束。

领取事务：父锁内校验状态/队首/能力 → 按序锁资源 → 锁 Execution → 复核 READY、available_at≤dbNow、deadline 和额度 → RUNNING、ownerEpoch+1 → 自动填充创建 Attempt → 写全部 permit、leaseUntil、attemptDeadlineAt。整体提交后才开始外部调用；资源不足保持/标为 BLOCKED(RESOURCE_BUSY) 并设 next_check_at，不能获得部分额度后长时间等待。

默认 lease=60秒、heartbeat=10秒，强制 lease≥3×heartbeat。Worker 身份是每次启动的新 UUID；数据库 UTC 时间负责比较。续租只在 owner/epoch 匹配且旧 lease_until>dbNow 时成立，失效租约不可被迟到 heartbeat 复活。Execution 和本 Attempt 的 ACTIVE permit 续期在短事务更新；不反向取配置父锁。

Attempt deadline 在 claim 时固定为 min(startedAt+attemptTimeout,executionDeadline)。所有结果写入仍校验 owner/epoch/有效租约，过租约的结果由核验者读取证据处理。租约到期只意味着失去写权限，不等于线程、浏览器或外部请求已经停止。

### 6.3 外部动作账本

每个Handler通过 JobContext.prepareEffect 在当前Attempt.checkpoint_json中登记版本化 pendingEffects（effectId、stepId、handlerType、journalRef、目标摘要），并同步置Execution.has_pending_effects=true。该检查点由内核API维护，禁止业务随意整段覆盖；无插件账本的Handler也有可恢复的effect条目。确认结果通过同一接口更新effect结果，全部确认后才清标志。内核失联扫描只依赖这些通用字段和停止证明，调用Handler.reconcile读取领域账本，不查询checkin_*表。

签到登录、退出、提交签到等可能产生副作用的步骤，在上述同一事务中额外写 `checkin_operation(PREPARED)`，operationId=effectId，记录业务键、请求摘要哈希和目标身份；不记录秘密正文。非签到Handler声明 READ_ONLY/IDEMPOTENT/RECONCILABLE 能力和恢复契约；有副作用且既不支持幂等也不支持查询时，允许人工核验，但不自动重放。核心网络适配器只接受已提交的effect句柄，禁止跳过prepare直接发送。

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

### 6.5 维护与外部结果核验

内核维护器是宿主有界后台任务，不依赖业务队列和 Handler 成功才能自恢复。两个轮询器分别配置，每轮最多100个候选，每候选短事务、统一锁序，通知事件只是加速，持久扫描负责漏唤醒兜底。

| 维护器/扫描项 | 默认周期与资格 | 持久推进 |
| --- | --- | --- |
| execution-maintenance：到期/老化 | 5秒；SCHEDULED.available_at、RETRY_WAIT.available_at、aging_eligible.next_age_at 到期 | 到期调用restoreWaiting；保留资源等待年龄；退避已扣配额，不再次扣 |
| execution-maintenance：阻挡/授权 | 5秒；next_check_at 到期 | BLOCKED 默认30秒重查全部门禁；WAITING_AUTH 60秒查本地凭据版本，不直接频繁请求站点；可用事件将 next_check_at 提前 |
| execution-maintenance：过期/失联 | 5秒；deadline、attemptDeadline 或 lease 到期 | 未开始的等待实例 SKIPPED；运行请求取消并按停止证据分类；失效 ownerEpoch 在父锁内+1 |
| execution-reconcile | 15秒；UNKNOWN 且 reconcile_mode=AUTO、next_reconcile_at 到期 | 创建 RECONCILE Attempt，领取独立 reconcileEpoch/owner/lease（60秒），调用 Handler.reconcile |

核验次数与技术 retry_count 分离：自动核验默认最多8次、总窗口24小时，间隔 `min(30×2^(n-1),1800)` 秒，网络单次预算≤30秒。耗尽后 Execution 仍 UNKNOWN，`reconcile_mode=MANUAL、next_reconcile_at=NULL` 并告警；NEEDS_MANUAL_REVIEW 是原因，不增加另一个执行状态。deadline 结束只禁止写重试，不禁止核验和补记已发生事实。手动核验沿同一单飞入口，重复点击合并；一次人工核验不重置自动预算。

核验借用原账号 QUARANTINED permit，不再争抢第二份账号额度；使用单独有界的核验 HTTP/浏览器资源，仍遵守 origin 限流和代理粘性。Execution 是核验租约唯一所有者，各 operation 保存结果与证据，不另建竞争的 operation owner。它逐个核验未决动作，任何一个仍不明就保留 UNKNOWN。核验 Attempt 状态描述本次查询是否成功，不等同于业务成功。

旧执行器停止证据包括受控网关/context 的关闭确认、原 Worker 的停止回执、进程退出证明；远端未完成证据必须涵盖站点处理/可见性延迟。单次查不到今日记录不足以证明尚未发生。PREPARED/SENT 均视为可能发送；只设置 lease 过期或发了 interrupt 不满足停止条件。无 pending operation 也须确保适配器没有账本外发送能力，符合协议的 transport 在提交 PREPARED 后才可发送。

确认旧执行器已停且远端成功：同事务补 operation、日成果、Execution=SUCCEEDED、终结事件及释放隔离；确认未完成且适配器声明可重试：有有效 deadline 和技术配额则 retry_count+1、RETRY_WAIT，否则 FAILED/TIMED_OUT；有取消请求则 CANCELLED。未决副作用与停止证据缺一项时保留隔离。无副作用的失联 Attempt=LOST，可按同样配额恢复。远端结果已明确但物理停止尚未确认时保存证据，Execution 仍 UNKNOWN(STOP_UNCONFIRMED)，避免启动重叠执行。

凭据快照只固定目标账号、credentialVersion 和 routeId；被撤销的秘密不可因核验复用。需要新凭据时核验设 AUTH_REQUIRED，授权完成后在同一目标身份和路由约束下绑定新版本，审计原/新版本，继续只读核验。人工 `resolve` 需 expectedVersion、requestId、处置依据/evidenceRefs、停止证明，结论限 CONFIRMED_SUCCESS/CONFIRMED_NOT_DONE；证据仍不明则保持 MANUAL，不提供无条件“清隔离并重跑”。

### 6.6 锁顺序与事务边界

共同顺序为：命名空间图协调锁 → 按ID排序的日历协调锁 → 按ID排序的 Definition → Trigger/订阅版本 → 日历行/日期 → 签到 Site → Account/授权尝试/代理组与节点/路由 → 按键排序的 resource/circuit 父行 → Execution → Attempt → permit/operation/日成果/去重/审计 → outbox/delivery。每个事务只取必要子集；回取更早的锁必须结束当前事务并按全序重试，不能在后位锁内调用会取前位锁的 Service。

图锁仅用于边变更和终态接收者快照：变更排他、成功提交共享，按命名空间 PostgreSQL 事务级 advisory lock 实现。日历锁同样使用独立键空间，编辑排他、绑定/解绑/物化共享。advisory 哈希碰撞最多降低并发，不影响正确性。claim 不改变日历快照，故不必取日历协调锁。calendar/graph 需预读ID时，锁后复核版本和关联，变化则重试。

对 outbox、operation 或 Execution 的候选先只读，按父锁顺序再 SKIP LOCKED/CAS；禁止先锁 delivery 再去锁 Definition。租约心跳、日志序号分配与同事务插入等只取尾部对象且不再取前位锁，可用独立短事务。通知、存储、HTTP、浏览器和 Provider 轮询均在事务外，授权更新提交后以 outbox 唤醒实例。

持锁期间不进行模板解析、网路访问或大范围日志删除。批量操作按同类ID排序；锁超时回滚整个候选，记录可观测计数，不当作站点技术失败。

<a id="policies"></a>
## 7. 重试、超时、取消与熔断

### 7.1 错误分类

| 类别 | 例子 | 自动处理 |
| --- | --- | --- |
| `TRANSIENT_BEFORE_SEND` | DNS 临时失败、连接建立前失败 | 有剩余次数时退避重试 |
| `RATE_LIMITED` | 目标站明确返回限流 | 尊重有效 Retry-After 并裁剪至 deadline |
| `AUTH_REQUIRED` | Cookie 失效、授权撤回 | WAITING_AUTH，账号通知；不累计站点技术失败 |
| `CONFIGURATION` | 必填变量缺失、新配置引用未注册Handler | 保存校验报错；运行时静态配置错误失败；已保存任务的Handler暂缺按§5.4阻挡/UNKNOWN处理 |
| `TEMPLATE_CHANGED` | 已登录但成功探测/按钮结构改变 | 失败并提示更新工作流 |
| `REMOTE_REJECTED` | 目标站明确拒绝业务操作 | 保存业务原因；按适配器标注决定是否重试 |
| `EFFECT_UNKNOWN` | 请求发送后的读超时、连接断开、模糊 5xx | UNKNOWN，先核验远端结果 |
| `CANCEL_REQUESTED` | 管理员请求停止 | 停止后确认结果；有待核副作用则 UNKNOWN |

HTTP 500、IOException 和 SocketTimeout 都不自动等于“可以安全重发”；必须结合请求是否已发送及动作属性分类。

### 7.2 退避与次数

`maxAttempts` 包含首次执行，建议 3；`retryBaseSeconds` 建议 30；`retryMaxSeconds` 建议 600。支持 FIXED、LINEAR、EXPONENTIAL，并可选 full jitter。

第 r 次重试从 r=1 开始：固定 `base`；线性 `base×r`；指数 `base×2^(r-1)`；先封顶再施加所选抖动。计算结果若晚于 Execution 的 deadline，则终结为过期，不安排无意义的重试。

重试从工作流声明的可恢复检查点开始，默认重新验证登录态和当日结果；已确认成功的副作用不重放。重试使用原工作流快照，若要采用新版本，创建新的人工执行并记录关联。

`maxAttempts` 约束首次尝试加技术故障后的自动重试配额。授权恢复和只读核验可以产生新的 Attempt，但不消耗技术重试配额；Execution 单独保存 `retry_count`，只有自动故障重试时增加，条件为 `retry_count < maxAttempts-1`。`attempt_count/attemptNo` 只记录实际尝试顺序，两者不混用；所有写重试/授权恢复仍受最终deadline限制；只读核验遵守独立核验窗口。

### 7.3 时间预算

- `connectTimeout`：建立连接预算。
- `requestTimeout`：单个 HTTP 动作总预算，含读取与响应上限。
- `stepTimeout`：浏览器/等待/提取步骤预算。
- `attemptTimeout`：一次尝试总预算。
- `executionDeadline`（数据库 deadline_at）：包含排队、重试和等待授权的写执行最终有效期，`min(scheduledFor+executionTtl,业务日结束,显式runBefore)`；触发器 end_at 仅限制是否产生计划，不隐式裁剪执行。人工 scheduledFor 为接收时间，依赖默认取上游 occurredAt。
- `reconcileDeadline`：UNKNOWN 自动核验窗口，独立于 executionDeadline；超过业务日只查询原业务日期，不把今日成果补记昨日。

默认要求请求 ≤ 步骤 ≤ 尝试预算，所有步骤均受剩余 deadline 裁剪。无上下文依赖的 READ_ONLY WAIT_FOR 可保存检查点：Attempt=SUCCEEDED(CHECKPOINT_YIELD)，Execution=SCHEDULED，available_at 为下次只读探测时间，释放普通额度且不扣技术重试；恢复创建下一 Attempt 并复核身份/日期。存在未核动作不得这样让出，应进入 UNKNOWN。浏览器 DOM 等待保持上下文和物理 permit，受 step/attempt/deadline及上下文 TTL 共同裁剪。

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

建议约束：工作流最多 100 步、分支深度 8、实际步骤访问最多 200 次、单响应 2 MiB、变量总量 256 KiB。分支采用无环图，发布时检测悬空引用与回路。敏感提取变量具有敏感标记，后续日志继续脱敏。

### 8.5 发布、调试与配置快照

- 工作流编辑产生 DRAFT；发布生成不可变版本并校验所有启用账号的执行器能力。
- 回滚是把“当前发布版本”切到已存在版本，不修改旧版本正文。
- Definition.params 指定 `workflowSelection=PINNED/FOLLOW_PUBLISHED`；PINNED 必填 workflowVersionId，FOLLOW_PUBLISHED 只保存站点引用。实例化在 Site 父锁内解析已发布版本，冻结 workflowVersionId、contentHash、siteVersion 和 definitionVersion。发布/回滚持相同 Site 锁更新 published_workflow_id 与 site.version，不批量隐式修改 definition.version；新实例选择已提交版本，旧实例和技术重试保持冻结版本。
- 定义中引用的已发布版本保留至定义解绑及执行快照过期。紧急撤销版本是独立带审计的可用性操作，旧实例依§5.4分类：无未决动作时BLOCKED(WORKFLOW_REVOKED)，否则UNKNOWN保留核验与隔离；只读核验不被工作流撤销停掉。恢复须显式解除撤销或取消后按当前配置新建人工执行，普通发布不撤销旧版。
- “检查配置”只做静态校验；“试运行”会产生真实外部动作，使用执行权限和完整账本，与正式执行同样去重。
- 工作流调试日志显示提取字段名、断言路径、状态码和摘要，不回显 Cookie、授权头、密码或完整响应。

### 8.6 浏览器隔离

每个账号使用独立浏览器上下文，Cookie、站点存储、缓存、下载目录及代理隔离；通过受控 Chrome Worker 创建。使用 CDP 连接时只连接本系统管理的实例，不共用用户个人浏览器。

若选定驱动的代理只能在进程级设置，则按代理节点分配受控进程，内部仍按账号隔离上下文；健康检查需报告该能力。首次登录引导可在专属可交互会话中完成，再由后端按站点允许列表保存会话；也支持用户自行导入 Cookie。

截图默认仅失败时采集，登录/授权输入页面默认关闭；截图属于敏感运行附件，通过鉴权接口读取，按附件保留策略删除。

### 8.7 附件存储与补偿

`astral-job` 声明 ArtifactStore SPI，宿主/插件装配 storage 适配器，内核不依赖具体 storage 实体。使用专用 PRIVATE 目录和具有真实私有读取能力的对象存储配置，新增服务主体调用入口，校验 pluginId、目录、执行归属和大小；后台 Worker 不伪造管理员登录上下文。

复用现有 [UploadTicketService](../astral-plugin/src/main/java/com/astral/storage/security/UploadTicketService.java) 和 [StorageFileService](../astral-plugin/src/main/java/com/astral/storage/service/StorageFileService.java) 的出票、对象登记、校验和删除原语。本次需补服务主体版本的方法与权限合同；现有 `upload-operations` 要求 PUBLIC 目录，不能直接充当截图入口，CUSTOM_HTTP 长期直链也不用于私密附件。

先同事务创建 job_artifact(UPLOADING，唯一 artifactKey)，事务外上传并校验 hash/大小，再关联 storage publicId 转 AVAILABLE。上传后崩溃以 artifactKey 查询/恢复登记，超过1小时的孤儿由补偿器核实引用后清理；对象键、工单与登记均保存可恢复引用，不靠临时内存。

读取先查 artifact.execution_id 与路径 executionId 一致，再验证 namespace/run:view/artifact:view；由后端受控转发或签发最长60秒私有下载URL，普通详情只返回 artifactId，无长期URL。

删除状态 DELETING→DELETED 由ArtifactStore专用持久清理器负责：job_artifact保存稳定provider/config版本、bucket/key/objectVersion定位和删除租约/epoch，事务外调用同步deleteObject并查询确切对象版本不存在，确认后再删除/解绑本地storage登记并标DELETED。失败保留定位和next_cleanup_at继续重试；本地登记缺失不代表远端完成。现有StorageFileService.requestDelete会先删除本地行并afterCommit异步远端删除，不能直接作为此接口成功凭据；本次新增同步删除适配入口及结果核验，复用provider能力而非其异步成功语义。所选后端需支持私有读取、删除结果与存在性确认，缺能力时配置校验报ARTIFACT_STORE_UNAVAILABLE。

清理claim取执行父锁后复核引用/保留策略、CAS设置delete_owner/delete_epoch/delete_lease_until（默认60秒），外部IO≤30秒；UNKNOWN证据保护先于过期判断。对象不存在视为幂等成功，存在其他有效引用则保留。storage停用或私有后端缺失不覆盖已确认业务结果，关键核验证据另有结构化账本保留。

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

终结分支为 `DENIED / EXPIRED / CANCELLED / FAILED`。账号只在 VERIFIED 后将 session_health 标记 VALID；PROVIDER_AUTHORIZED 仅表示 Provider 已授权。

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

组内无健康节点时进入 BLOCKED(PROXY_UNAVAILABLE) 并告警；代理开关开启时不自动回退直连。节点scheme/host/port/认证字段存在ACTIVE或QUARANTINED路由引用时禁止原地改动，返回 PROXY_NODE_IN_USE；改出口须创建新nodeId并独立探测，旧节点及凭据保留至引用结束。权重、备注、健康策略可修改，版本仍递增。节点删除检查路由引用；停用立即阻挡新写动作，已有UNKNOWN须显式恢复旧节点后只读核验，不偷偷切换出口。

账号代理开关/分组存在在途路由时返回 ACCOUNT_ROUTE_IN_USE，先停止/核验并显式重建会话再保存；已冻结route不因表单修改而变化。无在途但有SESSION粘性时，变更执行清旧会话与新路由验证的一体操作，失败保持旧配置并显示待处理，不直接套新组发送旧Cookie。

### 10.3 健康检查

健康检查地址按分组配置，无硬编码公共站点。检查项区分 TCP/CONNECT 连通、TLS、允许的 HTTP 响应、延迟和认证失败；探测失败只说明该检查路径失败，不一概断定代理对所有站点不可用。

建议间隔300秒、连续失败阈值3、恢复成功阈值2，均可配置。状态为 UNKNOWN、HEALTHY、UNHEALTHY、DISABLED；人工停用不被探测改回。

ProxyHealthWorker 每5秒扫描 next_probe_at，默认集群4个探测并发、单次10秒、lease30秒。按组/节点父锁后 CAS 领取 probe_owner/probe_epoch/probe_lease_until；自动和人工 probe 合并同一在途探测，旧响应按 epoch+node.version 丢弃。租约到期可重领只读探测，停用版本的晚到成功也不得恢复健康。

路由 scope 为 AUTH/EXECUTION/SESSION，AUTH 绑定 authAttemptId，授权验证成功后按站点要求原子转换为 SESSION 或被首个 Execution 接续。路由状态 ACTIVE/QUARANTINED/RELEASED，scope_ref 是相应尝试/执行ID，SESSION 为 accountId:sessionGeneration；refresh 的 credentialVersion 变化不自动换路由。新的登录才递增 sessionGeneration。领取在账号→组→节点父锁内整体决定，任何入口都不临时旁路选号。

EXECUTION路由由维护器续期，与Worker租约解耦；关联Execution处于任何非终态（含SCHEDULED/RETRY_WAIT/BLOCKED/WAITING_AUTH）均保留原nodeId。expires_at只做异常诊断，不因等待跨TTL重新选号。UNKNOWN转QUARANTINED、expires_at=NULL，继续原路由核验；仅Execution终结且所有消费者停止、无未决operation才可释放。AUTH 到期清理候选，若关联 UNKNOWN 则先转隔离；SESSION 路由仅在撤销/重登、显式重新绑定或确认无使用者的过期会话时释放。节点故障需要更换时先完成待核结果与停止确认；原节点不可用时保留 MANUAL(PROXY_UNAVAILABLE)，不擅自直连或切出口。

### 10.4 目标约束与凭据隔离

目标 URL、所有重定向和浏览器子资源统一校验协议、允许 origin、DNS 结果、端口、TLS、响应大小与超时。跨 origin 默认移除 Authorization 与手工 Cookie 头，按 CookieJar 作用域重新组装。重定向方法转换遵守 HTTP 标准与适配器显式声明。

代理端点和目标站是两个对象：内部部署代理可由管理员登记，但不因此允许目标 URL 访问任意内部服务。远端代理解析 DNS 时，本机解析结果不足以证明实际目标；使用支持目标校验和 DNS 固定的受控出站网关，或在代理侧施加等价的目标策略。浏览器网络路径也必须覆盖同样检查，不能只检查首次导航 URL。

业务域名限流独立于代理节点选择，按 origin 汇总；切换代理不刷新域名额度。Provider 授权和目标站请求分别计入各自 origin。跨节点额度由资源父行的令牌桶状态协调，不使用每进程各算一份的全局额度。

<a id="database"></a>
## 11. 数据库详细设计

### 11.1 通用约定

以下是逻辑字段设计，实施时转换为新增 Flyway 迁移与唯一 schema JSON，并核对生成实体。本文不预占迁移版本号。

- `B`＝BIGINT；`I`＝INTEGER；`S(n)`＝VARCHAR(n)；`T`＝TEXT；`U`＝按 UTC 约定保存的 TIMESTAMP；`D`＝DATE；`J`＝存合法 JSON 的 TEXT；`?`＝可空。
- 新表 `U` 使用 LocalDateTime 表达UTC数值，DTO显式转换为带偏移时间；数据库取时使用 `CURRENT_TIMESTAMP AT TIME ZONE 'UTC'`。现有 SequenceMetaObjectHandler 对null填充字段调用 LocalDateTime.now()，默认行为不满足此UTC合同。本次为job/checkin schema增加显式 `clockPolicy=UTC_DATABASE`，贯通Registry/生成元数据/插件实体填充路径；填充器对声明表从当前事务共享的DB UTC时钟填值，旧表保持原语义。自定义INSERT、日志、审计、批量和updateTime同样覆盖，显式时间由公开Service校验，禁止后台任意接受客户端时间。不同JVM时区节点必须持久相同UTC数值。
- 若实施阶段改用 TIMESTAMPTZ/Instant，须同时补齐生成器、JDBC、JSON 和测试，作为明确的类型合同变更；本版不声称已有完整支持。
- JSON 采用 TEXT 加应用 schema 校验；查询、唯一约束和排序所需字段独立成列。后续 JSONB 优化需同步生成器与 TypeHandler。
- 本地窗口和每日重置时刻用 `S(8)` 保存 `HH:mm:ss`，在 Service 中以显式导入的 LocalTime 解析；生成实体仍用 String，避免引入未验证的 LocalTime 自动导入路径。
- 全部新业务表有 `id B PRIMARY KEY`，实体 `@TableId(INPUT)`，自动填充触发字段按表提供。配置表含 `create_time/update_time U`、`create_by/update_by B?`、`version I`；日志等追加表至少有 INSERT fill 时间字段。
- JavaScript 出入参的 BIGINT ID 使用十进制字符串。密文使用版本化信封，包含 `keyId/nonce/ciphertext/tag`；每次加密新 nonce。
- 配置对象默认归档而非物理删除。当前关联使用外键与 RESTRICT；历史可选关联清理时 SET NULL，同时保留不可变名称、业务键和引用摘要。

### 11.2 宿主表：定义与触发

以下配置表继承 §11.1 通用 version/时间字段；状态字典、nullable、CHECK 与索引在 JSON 和最终 DDL 同步。

| 表 | 主要字段（除通用字段） | 约束、索引与说明 |
| --- | --- | --- |
| `job_definition` | `job_code S(96)`、`name S(128)`、`owner_namespace/handler_type S(64)`、`status S(24)`、`params_json/policy_json J`、`priority/max_parallel I`、`concurrency_policy S(32)`、`description S(1000)?`、`archived_at U?` | UNIQUE(owner_namespace,job_code)；策略/参数版本校验；创建账号时 job_code=account:{id} |
| `job_trigger` | `definition_id B`、`name S(128)`、`type S(32)`、`status S(24)`、`expression S(256)?`、`timezone S(64)`、`interval_seconds I?`、`anchor_at U?`、`window_start/window_end S(8)?`、`once_at U?`、`upstream_definition_id B?`、`subscription_version I?`、`calendar_id B?`、`calendar_version I?`、`start_at/end_at/next_fire_at U?`、`schedule_version I`、`misfire_policy S(24)`、`misfire_grace_seconds/catch_up_limit/catch_up_age_seconds/jitter_seconds I`、`last_materialized_at U?`、`last_execution_ref S(64)?`、`delay_pending BOOL`、`misfire_summary_json J?`、`archived_at U?`、`archived_by B?` | 无独立enabled列；(status,next_fire_at,id)；ACTIVE扫描，COMPLETED/ARCHIVED下next_fire_at=NULL；正间隔/窗口CHECK；FIXED_DELAY用last_execution_ref关联前次终态 |
| `job_calendar` | `name S(128)`、`timezone S(64)`、`excluded_weekdays J`、`enabled BOOL`、`description S(1000)?` | 名称唯一；version随规则/日期变更递增；禁用显示明确阻挡 |
| `job_calendar_date` | `calendar_id B`、`local_date D`、`action S(16)`、`remark S(256)?` | UNIQUE(calendar_id,local_date)；ALLOW/DENY，父日历锁内导入 |
| `job_dependency_subscription` | `trigger_id/upstream_definition_id B`、`subscription_version I`、`effective_from U`、`effective_to U?`、`closed_reason S(64)?`、`config_snapshot_json J` | UNIQUE(trigger_id,subscription_version)；(upstream_definition_id,effective_to,trigger_id)；历史版本保留至关联事件投递终结 |

policy_json包括 retry/timeout/circuit/retention/resourceKeys，只接受声明字段。全局默认在宿主系统配置，定义保留 null 继承。引用关系与图锁同事务维护，边事件消费者不根据可变日志重建历史订阅。

### 11.3 宿主表：执行与去重

| 表 | 主要字段 | 约束、索引与说明 |
| --- | --- | --- |
| `job_execution` | `definition_id B`、`trigger_id B?`、`execution_key S(320)`、`dedup_kind/source S(24)`、`scheduled_for/available_at/deadline_at U`、`business_key S(256)?`、`business_date D?`、`state S(24)`、`outcome S(32)?`、`reason_code S(64)?`、`definition_version I`、`schedule_version/calendar_version I?`、`snapshot_json J`、`priority/effective_priority I`、`aging_eligible BOOL`、`ready_since/next_age_at/next_check_at U?`、`attempt_count/retry_count I`、`owner_id S(64)?`、`owner_epoch B`、`lease_until/heartbeat_at U?`、`cancel_requested_at/stopped_at/started_at/finished_at U?`、`retry_of_execution_id B?`、`replaces_execution_ids J`、`result_json/retention_snapshot_json J`、`next_log_seq B`、`log_state S(16)`、`log_last_committed_at/log_closed_at U?`、`has_pending_effects BOOL`、`wait_kind S(16)`、`version I` | wait_kind=NONE/SCHEDULE/RETRY，记录被阻挡前等待类别； UNIQUE(execution_key)；(state,available_at,id)、(state,deadline_at,id)、(state,next_check_at,id)、(definition_id,scheduled_for,id)；ready/aging/lease部分索引见§11.9；source不改变权限/并发规则 |
| 同表核验字段 | `reconcile_mode S(16)`、`reconcile_owner S(64)?`、`reconcile_epoch B`、`reconcile_lease_until/next_reconcile_at/reconcile_deadline_at U?`、`reconcile_attempts I`、`reconcile_reason S(64)?` | (state,next_reconcile_at,id)、(state,reconcile_lease_until,id)；mode=NONE/AUTO/MANUAL，业务状态保持UNKNOWN，不能超时当作已失败 |
| `job_attempt` | `execution_id B`、`attempt_no I`、`kind S(16)`、`owner_id S(64)`、`owner_epoch B`、`state S(24)`、`started_at/finished_at/attempt_deadline_at U?`、`duration_ms B?`、`error_category/error_code S(64)?`、`summary S(1000)?`、`checkpoint_json J?` | UNIQUE(execution_id,attempt_no)；kind=EXECUTE时owner_epoch对应Execution.owner_epoch，RECONCILE对应reconcile_epoch；扫描RUNNING尝试截止 |
| `job_run_log` | `execution_id B`、`attempt_id B?`、`sequence_no B`、`occurred_at U`、`phase S(32)`、`step_id S(96)?`、`level S(16)`、`event_code S(64)`、`elapsed_ms B?`、`detail_json J`、`artifact_id B?`、`expires_at U?` | UNIQUE(execution_id,sequence_no)；(expires_at,id)；主键仍自动填充，日志游标独立用sequence_no |
| `job_dedup` | `kind S(24)`、`request_identity S(256)`、`request_hash S(64)`、`dedup_generation S(64)`、`execution_id B?`、`execution_ref S(64)`、`execution_key S(320)`、`window_expires_at U?`、`protected_until U?`、`summary_json J` | UNIQUE(request_identity,dedup_generation)、UNIQUE(execution_key)；(request_identity,create_time,id)、(window_expires_at,id)；永久window=NULL；历史详情清理允许SET NULL并保留摘要 |

job_dedup.kind为SCHEDULE/DEPENDENCY/MANUAL。SCHEDULE身份即计划executionKey、generation为scheduleVersion；DEPENDENCY身份即依赖executionKey、generation为subscriptionVersion；MANUAL使用§3.4的UUID代次。内部事件回执保留至相关delivery终结、补跑窗口关闭，人工窗口按retention独立判断；protected_until是最低保护时间，活跃/UNKNOWN/未决delivery额外保护，不用时间字段替代状态检查。

### 11.4 宿主表：资源、事件、附件与审计

| 表 | 主要字段 | 约束、索引与说明 |
| --- | --- | --- |
| `job_resource` | `resource_key S(192)`、`kind S(32)`、`max_concurrent/rate_capacity/rate_per_minute I?`、`tokens DECIMAL?`、`refilled_at U?`、`enabled BOOL` | UNIQUE(resource_key)；资源父锁协调跨节点并发/令牌桶 |
| `job_permit` | `resource_id/execution_id/attempt_id B`、`owner_epoch B`、`state S(24)`、`lease_until/released_at U?`、`reason S(256)?` | ACTIVE/QUARANTINED/RELEASED；活跃部分唯一见§11.9；(state,lease_until,resource_id,attempt_id)；计数含所有QUARANTINED，过租约不自动扣减 |
| `job_circuit` | `circuit_key S(192)`、`state S(24)`、`consecutive_failures/success_count I`、`window_started_at/opened_at/next_probe_at U?`、`policy_snapshot_json J`、`policy_version I`、`last_reason S(256)?` | UNIQUE(circuit_key)；半开上限纳入 resource_key=circuit:{key}:probe，允许多个持久permit，不用单一probe_owner冒充可配置N个探测 |
| `job_outbox` | `event_id S(64)`、`aggregate_type S(32)`、`aggregate_id B`、`event_type S(64)`、`occurred_at U`、`payload_json J`、`state S(24)`、`next_attempt_at U`、`attempt_count I`、`lease_owner S(64)?`、`lease_epoch B`、`lease_until/finished_at/expanded_at U?`、`plan_hash S(64)?`、`expires_at U?` | UNIQUE(event_id)；(state,next_attempt_at,id)；成功事件含冻结接收者，展开delivery幂等；业务状态同事务写入 |
| `job_event_delivery` | `event_id S(64)`、`kind S(16)`、`target_key S(256)`、`target_snapshot_json J`、`quota_state S(16)`、`quota_ref S(128)?`、`replay_generation I`、`state S(32)`、`next_attempt_at U?`、`attempt_count I`、`owner_id S(64)?`、`owner_epoch B`、`lease_until U?`、`result_json J?`、`finished_at/expires_at U?` | UNIQUE(event_id,kind,target_key)；(state,next_attempt_at,id)；DEPENDENCY和NOTIFY各自领取，邮件失败不阻塞下游派发；投递结果可部分成功 |
| `job_command_receipt` | `namespace S(64)`、`command_kind S(32)`、`target_ref S(64)`、`request_id S(128)`、`request_hash S(64)`、`actor_id B`、`state S(24)`、`result_json J`、`expires_at U?` | UNIQUE(namespace,command_kind,target_ref,request_id)；PENDING/DONE/FAILED；控制命令回执与相应状态/审计同事务；活跃操作保护 |
| `job_alert_bucket` | `aggregate_key S(192)`、`namespace S(64)`、`event_type S(64)`、`first_event_id S(64)`、`opened_at/emit_at U`、`suppressed_count I`、`last_event_id S(64)`、`state S(24)` | UNIQUE(aggregate_key,opened_at)；(state,emit_at,id)；聚合键由任务/原因/业务日/策略版本组成，受Definition父锁保护 |
| `job_artifact` | `artifact_key S(192)`、`execution_id/attempt_id B`、`owner_namespace S(64)`、`storage_public_id S(64)?`、`upload_ref S(128)?`、`object_ref S(512)?`、`mime S(128)`、`size_bytes B`、`sha256 S(64)`、`state S(24)`、`expires_at/next_cleanup_at U?`、`cleanup_attempts I`、`locator_json J?`、`delete_owner S(64)?`、`delete_epoch B`、`delete_lease_until U?` | UNIQUE(artifact_key)；(state,next_cleanup_at,id)、(execution_id,id)；UPLOADING/AVAILABLE/FAILED/DELETING/DELETED，详情无长期对象URL |
| `job_audit_event` | `event_id S(64)`、`actor_type S(16)`、`actor_id S(64)`、`namespace S(64)`、`target_type S(32)`、`target_ref S(64)`、`action S(64)`、`old_version/new_version B?`、`request_id S(128)?`、`change_summary_json J`、`evidence_refs J?`、`expires_at U?` | UNIQUE(event_id)；(namespace,target_ref,create_time,id)、(expires_at,id)；业务事务追加，无通用更新接口，无秘密/密文；清理单独审计 |
| `job_node` | `node_id S(64)`、`host_label S(128)`、`process_id S(32)`、`started_at/heartbeat_at U`、`state S(24)`、`capabilities_json J`、`build_version S(64)` | UNIQUE(node_id)；节点心跳供诊断，Execution租约决定所有权 |

### 11.5 插件表：站点、账号与工作流

| 表 | 主要字段 | 约束与说明 |
| --- | --- | --- |
| `checkin_site` | `site_code S(96)`、`name S(128)`、`base_url S(1024)`、`allowed_origins_json J`、`template_type S(32)`、`executor_type S(16)`、`business_timezone S(64)`、`day_reset_at S(8)`、`published_workflow_id B?`、`default_job_template_json J?`、`default_use_proxy_pool BOOL`、`default_proxy_group_id B?`、`enabled BOOL`、`archived_at U?` | UNIQUE(site_code)；默认代理只预填，开关配对；published_workflow_id在Site锁内切换 |
| `checkin_account` | `site_id B`、`label S(128)`、`expected_subject S(256)?`、`job_definition_id B?`、`auth_type S(32)`、`provider_id B?`、`site_adapter_type S(64)`、`cookie_jar_cipher/browser_storage_cipher/access_token_cipher/refresh_token_cipher/extra_secrets_cipher T?`、`credential_version/session_generation/auth_generation B`、`token_expires_at U?`、`session_health S(32)`、`last_verified_at U?`、`refresh_owner S(64)?`、`refresh_epoch B`、`refresh_lease_until/next_refresh_at U?`、`use_proxy_pool BOOL`、`proxy_group_id B?`、`user_agent S(512)?`、`enabled BOOL`、`archived_at U?` | UNIQUE(site_id,label)、UNIQUE(job_definition_id)；事务内先插账号可暂空，提交需绑定（延迟约束触发器）；false要求groupId=NULL；session_generation不随普通token刷新改变 |
| `checkin_workflow_version` | `site_id B`、`version_no I`、`state S(24)`、`executor_type S(16)`、`steps_json/input_schema_json/capabilities_json J`、`content_hash S(64)`、`published_at U?`、`published_by B?`、`revoked_at U?` | UNIQUE(site_id,version_no)；DRAFT/PUBLISHED/REVOKED；发布后内容不可变，活动定义引用时保留 |

账号健康状态与任务状态分别存储。创建事务要取得accountId再创建Definition，因此job_definition_id物理列允许NULL，但延迟约束在提交点验证非NULL且反向accountId匹配；应用入口也校验，不把瞬态NULL暴露为正常草稿。此延迟约束由Flyway管理并在schema扩展元数据登记名称、类型和关联字段，本次验证其PG catalog存在性。

### 11.6 插件表：Provider、授权与业务账本

| 表 | 主要字段 | 约束与说明 |
| --- | --- | --- |
| `checkin_provider` | `provider_code S(64)`、`name S(128)`、`adapter_type S(64)`、`issuer S(1024)?`、`device_endpoint/token_endpoint/revoke_endpoint S(1024)?`、`client_id S(256)`、`client_secret_cipher T?`、`scopes_json/capabilities_json J`、`enabled BOOL` | UNIQUE(provider_code)；能力由注册适配器与实配共同计算 |
| `checkin_auth_attempt` | `account_id B`、`generation B`、`kind/state S(32)`、`device_code_cipher/user_code_cipher/candidate_credentials_cipher T?`、`verification_uri S(2048)?`、`expires_at/next_poll_at U?`、`poll_interval_seconds I?`、`lease_owner S(64)?`、`lease_epoch B`、`lease_until U?`、`base_credential_version B`、`requested_by B`、`failure_code S(64)?` | UNIQUE(account_id,generation)，活跃部分唯一见§11.9；(state,next_poll_at,id)；终态清短期秘密，仅保留脱敏摘要 |
| `checkin_operation` | `operation_id S(64)`、`execution_id B?`、`execution_ref S(64)`、`attempt_no I`、`site_id/account_id B`、`credential_version B`、`proxy_lease_id B?`、`business_date D`、`step_id S(96)`、`effect_type/state S(32)`、`request_hash S(64)`、`remote_reference S(256)?`、`evidence_json J?`、`sent_at/confirmed_at/expires_at U?` | UNIQUE(operation_id)；(account_id,business_date,state)；PREPARED/SENT/CONFIRMED_SUCCESS/CONFIRMED_FAILURE/UNKNOWN；核验租约归Execution，不在动作表重复领取 |
| `checkin_daily_result` | `site_id/account_id B`、`business_date D`、`status S(32)`、`execution_id B?`、`execution_ref S(64)`、`operation_id S(64)?`、`remote_subject S(256)`、`verified_at U`、`expires_at U?`、`retention_source S(64)`、`retention_version I`、`evidence_json J`、`reward_summary_json J?` | UNIQUE(site_id,account_id,business_date)、(expires_at,id)；仅VERIFIED_SUCCESS/VERIFIED_ALREADY_DONE；账本可独立于执行详情保留 |

### 11.7 插件表：代理池

| 表 | 主要字段 | 约束与说明 |
| --- | --- | --- |
| `checkin_proxy_group` | `name S(128)`、`strategy/sticky_scope S(24)`、`enabled BOOL`、`health_check_url S(2048)?`、`health_policy_json J`、`selection_cursor B` | 名称唯一；游标原子更新，空池明确阻挡 |
| `checkin_proxy_node` | `group_id B`、`scheme S(16)`、`host S(256)`、`port I`、`username_cipher/password_cipher T?`、`weight I`、`enabled BOOL`、`health_state S(24)`、`last_checked_at/next_probe_at U?`、`last_latency_ms I?`、`consecutive_failures/consecutive_successes I`、`probe_owner S(64)?`、`probe_epoch B`、`probe_lease_until U?` | (enabled,next_probe_at,id)；节点版本+epoch防晚到响应；探测单飞 |
| `checkin_proxy_lease` | `account_id B`、`execution_id/auth_attempt_id B?`、`session_generation B?`、`group_id/node_id B`、`scope S(24)`、`scope_ref S(128)`、`state S(24)`、`expires_at U?`、`last_used_at U` | scope=AUTH/EXECUTION/SESSION；scope_ref对应唯一业务身份，部分UNIQUE(scope,scope_ref)覆盖ACTIVE/QUARANTINED；CHECK校验各scope必填引用；无账号出口IP字段 |

### 11.8 ID、迁移与生成

1. `job_*` JSON 放宿主 schema 目录，只有一份真源；实体按生成器当前包规则输出至宿主 dao。
2. `checkin_*` JSON 放插件 schema 目录，实体与 Mapper 放签到业务包并保持 DDL 一致，单独注册 Mapper 扫描。
3. 所有 INSERT 经现有自动填充链生成实体 ID。直接 Flyway SQL 不经过 `SequenceMetaObjectHandler`，不会自动取得业务主键。
4. 字典/菜单等种子按当前受控迁移范式使用业务键守卫。需要显式分配 ID 时锁定相关序列/目标表、避开发号区间并在同一事务抬高序列高水位；不把 `MAX(id)+1` 单独作为并发可靠发号器。
5. 保留历史迁移 checksum；新迁移按实施当天可用版本编号。验证空库、已有库升级、重复启动和双节点启动。
6. 数据字典至少覆盖：任务/触发/实例/尝试/熔断/授权/会话/代理状态、并发与重试策略、步骤类型、模板类型、保留模式和布尔展示。具体键用 `job_*`、`checkin_*` 命名，前端从字典获取文案。

### 11.9 部分索引与 schema 一致性

已核对 [IndexSchema](../astral-schema/src/main/java/com/astral/schema/IndexSchema.java#L26) 当前仅有 indexName/columns/isUnique，未知属性会被忽略。PostgreSQL支持部分索引，但现有生成链尚未表达 predicate；本次D1必须补齐，而非只手写Flyway后宣称schema一致。

新增可选 predicate AST：AND、EQ、IN、IS_NULL、IS_NOT_NULL；只引用该表已声明列和类型化字面量，最多4层/32项，禁止raw SQL、函数和子查询。新增索引列排序元数据（缺省ASC），规范化签名包含唯一性、列顺序、排序和predicate。贯通 JSON解析/导入 → Service校验 → 管理页保留与编辑 → 保存/导出 → PG CREATE/ALTER，保存前先完成校验及DDL预生成。MySQL遇部分索引明确返回 DIALECT_UNSUPPORTED，不静默丢WHERE。

| 索引/键 | 精确条件 | 保证 |
| --- | --- | --- |
| UNIQUE checkin_auth_attempt(account_id) | `state IN ('CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING')` | 同账号最多一个活跃授权 |
| UNIQUE job_permit(resource_id,attempt_id) | `state IN ('ACTIVE','QUARANTINED')` | 同一尝试不重复占同种资源；总并发仍在父锁内计数 |
| UNIQUE checkin_proxy_lease(scope,scope_ref) | `state IN ('ACTIVE','QUARANTINED')` | 同作用域身份最多一个有效或隔离路由 |
| job_execution(effective_priority DESC,scheduled_for,id) | `state = 'READY'` | 可领取排序 |
| job_execution(next_age_at,id) | `aging_eligible = true` | READY和资源阻挡持续aging |
| job_execution(lease_until,id) | `state = 'RUNNING'` | 失联扫描 |

示例为拟新增schema格式，现有代码尚不识别predicate：

```json
{
  "indexName": "uk_checkin_auth_active",
  "columns": ["account_id"],
  "isUnique": true,
  "predicate": {
    "op": "IN",
    "column": "state",
    "values": ["CREATED", "PENDING", "PROVIDER_AUTHORIZED", "EXCHANGING"]
  }
}
```

迁移仍由Flyway执行；本次新增只读Catalog校验器读取pg_index/pg_get_expr、唯一性、列序和排序，并与schema规范化签名对照。PG输出的cast与ANY表示按此受限子集规范化；未知表达式报告UNSUPPORTED并保留原文，绝不当作无谓词。无需假定仓库已有通用数据库逆向器。空库、升级库、JSON导出再导入及同名索引predicate变更都需证明语义一致；修改索引DDL通过新迁移执行，不由运行时管理页直接改生产库。

CHECK、延迟约束等生成器未覆盖的能力以明确的schema扩展 `managedConstraints` 登记名称/kind/columns/验证器标识；Service/前端/导入导出须保留，DDL导出列出外部迁移归属且不声称完整可独立执行。Catalog校验对照约束定义/触发函数摘要。部分索引不使用这一逃生口，必须可从AST生成。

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
| `JobEventBridge` | expandRecipients、prepareDeliveries、deliverItem | 事务事件展开与分项投递，依赖/通知隔离；复用宿主规则与渠道 |
| `ExecutionMaintenance` / `ExecutionReconciler` | scanDue、reevaluate、claimReconcile、resolve | 独立有界轮询器；按§6锁序与epoch处理，不依赖业务任务池 |
| `ArtifactStore` | begin、put、verify、read、delete | 私有存储SPI，事务外IO与持久补偿 |
| `JobCredentialVault` / `JobAuditService` | encrypt、decrypt、rotate / append | 独立key ring、同事务追加审计；秘密不进输出 |

注册时检查 Handler/Provider 类型重复，报告冲突 Bean 并阻止相关任务启用。新配置的未知类型在validate阶段报CONFIGURATION；已保存任务因部署缺失Handler按§5.4门禁处理，无未决动作时BLOCKED(HANDLER_UNAVAILABLE)，UNKNOWN继续保留至适配器恢复，不能降成普通失败。

新增 Handler 的最小接入步骤：注册参数 schema 与能力 → 实现执行/核验 → 提供 namespace 权限策略 → 注册任务定义 → 使用既有触发、重试、日志与告警能力。调度内核无需新增按业务类型分支。

<a id="api"></a>
## 13. 管理 API 与请求合同

### 13.1 通用合同

- 以下路径均为拟新增接口，按宿主 `admin` 身份门禁及声明式权限检查。
- 统一响应为 `{code,errorCode?,msg,data,timestamp}`。Controller 成功返回 `Result.success`；失败通过宿主异常机制处理，不另建响应体。
- 参数错误遵循宿主 HTTP 200 + body.code=320；业务冲突通过 body.code=300 与细分错误码表达；路由/传输异常沿宿主合同。
- 分页 `pageNum>=1`，`1<=pageSize<=100`；详情日志使用 `afterSequence` 游标，每次最多500条，语义见§16.4。
- 创建和完整保存使用专门 DTO 与 `@Valid`；局部请求保持字段存在性。公开 Service 再执行有效状态校验，避免其他入口绕过。
- 配置变更携带 expectedVersion，异步命令携带 requestId；requestId为1～128字符，客户端每个新意图生成UUID，网络重试复用。执行回执含 dedupExpiresAt（null永久）、dedupProtected、detailsRetained、duplicateRequest；先鉴权与去重匹配，再验证新命令实时版本。无资源版本的首次创建仅校验父对象expectedVersion；禁止模糊要求客户端提供尚不存在的对象版本。

控制命令cancel/reconcile/resolve/授权开始与停止/通知replay/清理等使用job_command_receipt；namespace+commandKind+targetRef+requestId确定身份，规范化请求hash含expectedVersion。公开Service在目标父锁内先查回执，同hash返回原响应、异hash冲突，再处理新命令；状态与回执同事务。默认30天保留完整回执，PENDING及关联UNKNOWN保护；到期只清result详情，保留轻量身份/hash/终态墓碑至目标物理删除，重复旧命令返回REQUEST_ID_EXPIRED并要求新requestId，不复用命令键。目标已删除时接口先返回目标不存在，避免清理后旧命令复活。dispatch/retry/replay创建Execution仍使用§3.4，不重复建立第二套执行身份。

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
| PUT/DELETE | `/triggers/{id}` | 修改/归档，带expectedVersion，生命周期只用status | `admin:job:trigger:edit` |
| POST | `/triggers/{id}/pause`、`/resume` | 停止/恢复新物化，保留已有实例 | `admin:job:trigger:edit` |
| POST | `/triggers/{id}/replay` | 显式回放指定成功eventId，新的人工身份 | `admin:job:execution:execute` |
| POST | `/triggers/preview` | 校验及预览未来时刻，不入队 | `admin:job:trigger:view` |
| POST | `/triggers/{id}/reset-anchor` | 显式从现在重置间隔基准 | `admin:job:trigger:edit` |
| POST | `/definitions/{id}/executions` | 人工入队，返回执行身份 | `admin:job:execution:execute` |
| GET | `/executions`、`/executions/{id}` | 历史/实时详情、策略快照和原因 | `admin:job:execution:view` |
| GET | `/executions/{id}/attempts`、`/logs` | 尝试及游标日志 | `admin:job:execution:view` |
| POST | `/executions/{id}/cancel` | 请求取消，响应为接受状态 | `admin:job:execution:cancel` |
| POST | `/executions/{id}/reconcile` | 仅核验 UNKNOWN 外部结果 | `admin:job:execution:reconcile` |
| POST | `/executions/{id}/retry` | 指定非成功终态重跑；新requestId、冻结源快照，见§3.4 | `admin:job:execution:execute` |
| POST | `/executions/{id}/resolve` | UNKNOWN凭证据处置；停止证明、版本、requestId必填 | `admin:job:execution:reconcile` |
| GET/POST | `/calendars` | 查询/创建日历 | `admin:job:calendar:view/edit` |
| PUT | `/calendars/{id}` | 保存日历规则 | `admin:job:calendar:edit` |
| POST | `/calendars/{id}/dates/preview`、`/dates/import` | 预览/保存日期例外 | `admin:job:calendar:edit` |
| GET | `/circuits` | 熔断状态、策略来源、下次探测 | `admin:job:circuit:view` |
| POST | `/circuits/{id}/reset` | 审计化重置 | `admin:job:circuit:edit` |
| GET | `/overview`、`/nodes`、`/queue` | 概览、节点能力、队列诊断 | `admin:job:monitor:view` |
| GET | `/audit-events`、`/event-deliveries` | 事务审计、分项通知/依赖投递结果 | `admin:job:audit:view` / `admin:job:monitor:view` |
| POST | `/event-deliveries/{id}/replay` | 显式重投一项，记录原因和新requestId | `admin:job:notification:replay` |
| POST | `/calendars/{id}/executions/cancel-preview`、`/cancel` | 版本化预览/取消受影响实例，最多100条/批 | `admin:job:execution:cancel` |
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
  "status": "ACTIVE"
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
    "dedupProtected": false,
    "detailsRetained": true,
    "dedupExpiresAt": "2026-12-16T10:00:00Z"
  },
  "timestamp": 1794823200000
}
```

此处时间和ID为文档示例，成功入队不表示签到已成功。重跑请求示例（源实例必须满足§3.4的状态和原业务日期有效期）：

```json
{
  "requestId": "rerun-20261117-a2",
  "expectedVersion": 7,
  "snapshotMode": "SOURCE",
  "reason": "故障已修复，继续原业务日"
}
```

expectedVersion为源Execution.version；重跑记录retryOfExecutionId，HTTP重复提交保持上述requestId。如果需要当前业务日或新工作流，使用definitions/{id}/executions并提供定义当前版本。取消/核验/resolve/replay均以原子命令回执去重，不复用写执行的operationId。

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

拟登记的错误族包括 VERSION_CONFLICT、INVALID_CRON、NO_NEXT_FIRE、PREVIEW_LIMIT_REACHED、HANDLER_UNAVAILABLE、PROXY_GROUP_REQUIRED、PROXY_UNAVAILABLE、SESSION_REQUIRED、SUBJECT_MISMATCH、PROVIDER_CAPABILITY_MISSING、EXECUTION_BUSY、EFFECT_UNKNOWN、REQUEST_ID_CONFLICT、REQUEST_ID_ACTIVE、REQUEST_ID_EXPIRED、PROXY_NODE_IN_USE、ACCOUNT_ROUTE_IN_USE、NEW_REQUEST_ID_REQUIRED、EXECUTION_EXPIRED、EVENT_NOT_RETAINED、CALENDAR_CHANGE_TOO_LARGE、DIALECT_UNSUPPORTED、ARTIFACT_STORE_UNAVAILABLE。实施时分配仓库唯一错误码及字典文案。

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
- 工作流页：结构化步骤表单、类型化字段、静态校验、版本diff、发布及显式回滚；账号配置可选择固定版本或跟随发布，执行详情展示实际冻结版本。

### 14.3 表单与异步约束

全局默认、任务覆盖和有效值同时可见。继承用独立“继承默认”选项，永久保留用独立选项，避免用含糊数字 0 让用户猜测。

页面统一使用 [API 客户端](../astral-front/src/api/client.ts)；枚举通过字典获取，未知值显示原始编码。授权页 2 秒查询一次后端状态、日志页 2～5 秒轮询；后台页面或不可见标签降频，卸载时取消请求，不改变后端授权状态。

切换账号、关闭弹窗、保存新版本或退出登录后，旧请求响应不覆盖当前状态。保存失败保留草稿；提交中的重复点击复用 requestId。异步选项加载失败时展示重试，不把失败当成“无分组/无 Provider”。

日历页支持星期规则、日期例外、时区、导入冲突预览和影响实例预览/取消；依赖编辑展示上游、环路校验和订阅版本，回放使用独立动作。待核验页面显示自动剩余次数、下次核验、停止证明和MANUAL原因；通知页逐项展示成功/失败/未知并支持单项重投，审计只读可检索。

确认弹窗使用既有 AlertDialog；弹层遵循 Dialog 内 portal 与滚动规则。键盘操作、窄屏、深色和长日志可读性列为浏览器验收项，不以静态组件测试替代。

<a id="permissions"></a>
## 15. 权限、凭据与审计

### 15.1 权限划分

| 业务域 | 权限资源与操作 |
| --- | --- |
| 任务中心 | `admin:job:definition:view/edit`、`trigger:view/edit`、`execution:view/execute/cancel/reconcile`、`calendar:view/edit`、`circuit:view/edit`、`monitor:view`、`config:view/edit`、`audit:view`、`notification:replay` |
| 签到 | `admin:checkin:site:view/edit`、`account:view/edit`、`workflow:view/edit`、`credential:edit`、`run:view/execute/reconcile`、`artifact:view`、`provider:view/edit`、`proxy:view/edit` |

后续缩写继承表中对应前缀，实际代码每项使用完整小写权限码。接口通过 `@RequiresPermission` 声明；公开 Service/命名空间策略承担跨入口业务约束。

通用任务 execute 对签到任务同时检查 `admin:checkin:run:execute`；读取其日志检查签到 run:view；核验与操作凭据分别有对应权限。插件内的便捷执行入口使用同一服务和相同规则，避免绕过。

可见性以当前管理员权限及命名空间范围为准；配置的站点账号不等于 Astral 管理用户身份。管理端身份门禁仍由宿主负责，App 身份不因有某个权限码而获得后台入口。

### 15.2 凭据管理

现有 [AiSecretCipher](../astral-plugin/src/main/java/com/astral/ai/security/AiSecretCipher.java) 使用单密钥的 `v1:iv:ciphertext+tag`，没有 keyId、key ring 和 AAD。本次新增 JobCredentialVault，在 common 提取无 Spring/AI 异常依赖的 AES-GCM 原语；AI 旧格式、派生方式和原配置适配器保持兼容，签到独立密钥配置，不通过修改 AI secret-key 实现轮换。

宿主装配 `astral.job.credentials.active-key-id` 与 `keys.<keyId>`，密钥值从部署秘密引用加载（32字节随机 AES key，base64解码后校验），不进入可读系统配置/管理 API。新信封 `version/keyId/nonce/ciphertext/tag/aadVersion`，96位随机nonce、128位tag；AAD按确定性编码绑定 namespace、ownerId、字段名和该密文字段的 secretRevision。secretRevision存信封并由服务端管理，不使用会因别的字段刷新而变化的账号总credentialVersion作旧密文AAD。

普通出参只返回 hasCookie/hasAccessToken/hasRefreshToken/credentialVersion/lastVerifiedAt，密文不回传。敏感入口操作日志设置 recordPayloads=false，token响应、Cookie/Set-Cookie、授权头、请求体和截图中的秘密都脱敏或排除。key缺失与验签失败使用不同内部原因，公开只显示凭据不可用，保留原密文。

轮换按“所有节点先加载新旧key ring → 校验readiness → 切activeKeyId → 分批读取旧信封并解密 → 用新key重加密 → 校验解密一致 → 凭原密文hash/行版本CAS替换”执行。旋转只改密文封装，secretRevision与逻辑credentialVersion不变；并发人工改密/刷新使CAS失效，跳过后重读，绝不回填旧凭据。每批100条，进度/失败可恢复并记事务审计。旧key直至数据库零引用且备份恢复窗口退出后才移除；活跃key缺失阻止凭据写入，缺少非当前旧key仅阻挡受影响账号。

### 15.3 审计与更新约束

配置、凭据更换/刷新/轮换/清空、发布、启停、执行、取消、核验处置、熔断重置和保留调整，均在公开 Service 的业务事务内追加 job_audit_event；业务写入或审计任一失败共同回滚。记录 actorType/actorId、对象、old/newVersion、requestId、eventId 和脱敏字段差异；秘密只记录 changed/cleared，不存密文和原请求体。

现有 [OperateLogWriter](../astral-log/src/main/java/com/astral/log/aspect/OperateLogWriter.java#L48) 异步持久化，保留用于请求访问记录，事务审计不能依赖其成功。后台轮换等 actorType=SYSTEM，明确服务身份；敏感调用 recordPayloads=false，所有 Controller、工具、批量与初始化共用领域入口。

审计表追加写，无通用修改/删除 API；`GET /job/audit-events` 需 admin:job:audit:view 及相应业务数据范围。默认独立保留365天，0永久，UNKNOWN关联审计随证据保护；定期清理必须先写清理批次审计再删除过期行。授权/权限缓存提交后失效，回滚不发布事件，全实体回写运行态仍禁止。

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

事件按现有NotifyEventRegistry契约登记元数据，复用NotifyPublisher的规则解析，可靠发送走下述新增单次发送SPI。现有 EMAIL/SMS/INAPP 渠道按启用订阅规则投递；不在设计中虚构新的注册方法，也不默认要求每个事件必须开启全部渠道。

业务终态和 outbox 事件同事务提交。消费者领取事件后调用桥接，保存逐项receipt并汇总PublishResult兼容视图。内部依赖触发凭 eventId 幂等消费；通知渠道至少一次投递存在重复窗口，不承诺邮件或短信恰好一次。

本次补齐宿主桥接的 prepareDeliveries(eventId) 和 deliverItem(deliveryKey)。当前规则/模板实体没有统一版本字段，因此使用完整投递配置内容hash作为ruleRevision/templateRevision，并把渠道、收件人、模板主题/正文、SMS模板码/签名/参数绑定、平台及规则标识持久于target_snapshot_json；秘密只保留provider/config引用。

首次展开先按宿主规则父锁取得一致快照，释放后在outbox行锁内检查expanded_at：为空则在同事务写全份计划、plan_hash、全部delivery及expanded_at；已有值则原样返回，永不因规则改变再次解析。target_key=规范化规则ID+渠道+收件人的hash，版本hash留在快照而非创造第二份收件身份。单事件最多1000项，超出整体进入PENDING_MANUAL(RECIPIENT_LIMIT)，不部分发送再展开；模板发送使用已冻结内容，当前权限/启停/备案可用性仍实时复核，内容不会在发送时被可变模板覆盖。

新增渠道单次发送SPI `sendOnce(snapshot,deliveryKey)`，结果为 NOT_SENT_RETRYABLE / CONFIRMED_SENT / CONFIRMED_REJECTED / UNKNOWN，附transportStage和remoteReceipt。现有邮件/短信Service对任意异常自动换候选的路径不用于Job可靠投递；本次抽取单次传输原语，旧publish调用签名兼容。只有证明确未发送才换候选或重试，返回UNKNOWN时保留配额并核验，避免首供应商已接受却自动向第二供应商再发。quota按deliveryKey持久记录reserve/consume/release状态，Redis限额计数的申请与补偿幂等；UNKNOWN保留reserved，不当失败归还；同delivery重试不重复扣额，额度管理复用宿主公开服务并新增此幂等参数。INAPP本地事务、EMAIL/SMTP受理和SMS供应商受理各自定义成功层次，不把受理宣称为收件人已阅读。

单项状态为 PENDING/IN_FLIGHT/SUCCEEDED/FAILED_RETRYABLE/FAILED_FINAL/DELIVERY_UNKNOWN/SKIPPED。确认未发送的暂态错误可指数退避，默认最多5次、最长24小时；响应丢失标 DELIVERY_UNKNOWN，供应商支持原生幂等/查询则以deliveryKey恢复，否则人工查看重复可能后显式重投，审计replayGeneration。重投在同一delivery行内锁定并replay_generation+1，保存旧结果到事务审计后重置本代次数；逻辑deliveryKey不变，本代远端幂等键/配额幂等键为deliveryKey:replayGeneration。只允许FAILED_FINAL或人工确认后的DELIVERY_UNKNOWN，SUCCEEDED不接受replay；命令requestId去重保证HTTP重试不重复增代。已成功项不重发。规则删除/停用或收件权限撤回在发送前复核，写SKIPPED，不沿旧快照越权发送。INAPP使用deliveryKey关联的投递回执与sys_notice同事务，继续使用唯一宿主站内信表。

DEPENDENCY 与 NOTIFY 分属不同delivery，不互相等待。outbox 汇总由各项完成情况得 SENT/PARTIAL/PENDING_MANUAL；无通知规则时仅NOTIFY分支为SKIPPED(NO_RULE)，依赖分支继续，汇总不把跳过算作已发送通知。逐项结果通过管理API展示，消息失败不反向改写签到成功。

限额和模板复用宿主规则；现有规则没有静默窗口，本次由job层新增alertAggregation配置与job_alert_bucket实现。首次失败立即投递，窗口内同definitionId+reason+businessDate事件递增suppressed_count；默认30分钟到期后如有抑制则生成一条带计数的摘要，原事件和窗口CAS终结同事务。核验未知和授权请求默认不静默，仍按账号/凭据版本合并待办。配置通过job/config及任务policy.notification覆盖，null继承、windowSeconds=0关闭、正值60～86400；维护器5秒扫描到期窗口，完成标记与摘要outbox同事务。模板字段只含站点/账号标签、执行 ID、结果、错误族、时间及详情链接，不含凭据和原始授权 URL 参数。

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

### 16.4 日志落盘、游标与背压

关键状态、operation发送准备、结果、人工处置和审计同步提交；详细步骤日志由专用有界队列异步批量写入，不占用 sequenceAsyncExecutor 或Provider轮询线程。每节点队列默认10000条、每批≤200条、健康态目标500ms冲刷，入队前脱敏和16KiB截断。

日志主键由既有实体自动填充；排序游标为 execution内的 sequence_no。每批短事务锁 Execution 行，校验来源 Attempt 适用的 ownerEpoch/reconcileEpoch，`next_log_seq += N` 并插入本批全部日志，然后共同提交。序号分配和INSERT绝不拆成两个事务；下一写入者取得同一行锁时上一批已提交，所以不存在较小游标日志迟到。关键状态事务已持Execution锁，直接用同样的分配器追加；异步flusher只取Execution及日志尾部锁，不反向获取父配置锁。

旧epoch队列未提交的日志丢弃，由当前日志入口记录LOG_GAP；owner相同的终态flush可在完成后的2秒预算内进行，超时不再接受详情。跨节点允许多个flusher尝试，通过数据库行锁短时串行，不依赖进程内单例或另造日志租约。批量≤200、SQL预算500ms；失败整批回滚，序号增长也回滚。

队列满时先丢DEBUG/重复进度，累计droppedCount，并用预留高优先级通道持久一条LOG_DROPPED；WARN/ERROR和状态摘要回退有界同步写。数据库不可用时暂停新副作用，关键账本不得以内存成功代替；500ms只表示数据库健康时的正常冲刷目标，不是失联故障的最大丢失时长。Execution.log_state初始OPEN，最终批次与CLOSED同事务提交；异常接管或结束未flush则INCOMPLETE，持久log_last_committed_at/log_closed_at并报告LOG_GAP，未落盘数量未知时标unknown，不编造精确丢失范围。Execution终态落库后最多等待2秒flush，业务终态以同步账本为准。维护器每5秒额外扫描终态且log_state=OPEN、finished_at超过2秒的记录，标INCOMPLETE；异常接管同样持久缺口，已存在缺口的INCOMPLETE不被后续正常flush覆盖。WARN/ERROR同步回退和LOG_GAP/LOG_DROPPED也走同一序号事务入口。

`GET /executions/{id}/logs?afterSequence=...` 按sequence_no升序返回≤500条，并返回nextSequence、hasMore、logState、incompleteRanges（attemptId、起止时间、droppedCount或unknown，不伪造序号区间）。轮询只推进已提交页末游标，不用全局自增ID代替提交顺序；执行过程日志顺序与实际发生时间分别用sequence_no和occurred_at表达。

<a id="operations"></a>
## 17. 保留策略与运行管理

### 17.1 保留设置

| 参数 | 默认建议 | 解释 |
| --- | --- | --- |
| executionDays | 90 天 | 完整实例和尝试记录 |
| logDays | 30 天 | 步骤细节与诊断日志 |
| artifactDays | 7 天 | 截图等二进制附件 |
| dailyResultDays | 400 天 | 签到日成果及连签计算依据 |
| dedupDays | 30 天 | 人工请求去重窗口，独立于运行详情，活跃代保护 |
| auditDays | 365 天 | 独立事务审计，UNKNOWN关联证据保护 |

任务覆盖值 `null` 表示继承；`0` 表示永久保留；正数范围 1～3650 天。全局设置必须给出明确值，没有“再次继承”的含义。保留为 0 不表示关闭日志采集，采集另有独立开关。

有效配置要求附件与日志的生命周期不超过其父运行记录；父记录无限保留时子项可有限保留。UNKNOWN、活跃实例、未结束授权、未投递事件和未核验 operation 默认固定保留，单纯缩短日志天数不删除待核事实。

新实例冻结策略。修改默认值只影响新实例；“应用到已有历史”提供预览，显示预计删除数量、最早截止时间和被保护记录，再创建独立清理任务。业务成果保留独立于执行日志；运行详情清理后成果仍可用于去重及统计。

### 17.2 清理任务

清理器使用 `SYSTEM_RETENTION` 内置 Handler，默认每天 03:30 的显式配置时区执行，并支持手动预览。每批最多1000条、候选父锁遵守§6.6且单批事务短于配置预算，按截止时间+ID游标推进；一个失败批次不跳过该游标范围。

顺序：标记过期附件 → 删除对象并确认 → 清理步骤日志/已释放permit → 清理已终结Attempt/Execution → 清理窗口已过且无保护的去重代次/已终结delivery与outbox/失效授权临时数据。删除父执行前把独立日成果、operation、去重回执的可空外键置NULL，保留execution_ref；如有活跃引用、UNKNOWN、未完成对象删除或未决投递则跳过。人工去重清理取Definition父锁，与新一代请求创建共用协议；永久窗口的摘要保留。审计按独立策略清理，不级联删除日成果。

数据库与对象存储之间无跨系统事务，附件删除记录可重试；删除不存在的同一附件视为完成，实际引用仍存在的文件不删除。清理结果记录已删、保护跳过、失败和剩余数量。

各账本在创建/终结事务独立计算expires_at（NULL永久）：daily_result首次写入按该Execution冻结的dailyResultDays计算并记录来源/版本，再次ALREADY_DONE不重置原期限；已确认operation沿dailyResultDays保留，若日成果或核验证据仍引用则保护；outbox与delivery在全部内部投递终结后按dedupDays保留，未决项无删除期限。dependency回执随对应事件/订阅版本保留，不依赖已经清理的Execution快照。清理最终event后不接受隐式重放该eventId，显式replay必须查询仍保留事件，过期返回EVENT_NOT_RETAINED；普通通知网络重投不重新制造内部事件。已关闭订阅版本只有无保留event/delivery引用才可清理。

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
| D1 模型与迁移 | 模块依赖、schema、增量 DDL、字典、权限、参数 DTO | 空库/升级/生成实体、部分索引AST/Catalog一致；新增事务审计/附件/投递表；ID自动填充 |
| D2 通用内核 | 任务定义、全部触发语义、实例化、claim/lease/epoch、日志 | 真实PG并发、全部触发/日历、独立维护与核验、aging及日志背压矩阵通过 |
| D3 签到闭环 | HTTP 工作流、账号资源、成果与 operation 账本、Cookie 导入 | 三类站点协议夹具可执行且证据准确；同日重复不重复计奖 |
| D4 授权与浏览器 | Device Flow、目标站会话桥接、刷新、Chrome 隔离 | Provider 协议夹具及浏览器身份/取消/隔离验收通过 |
| D5 运维能力 | 代理池、资源限额、熔断、outbox、保留与诊断 | 代理探测/粘性、逐项消息恢复、私有附件补偿、密钥轮换与清理保护正确 |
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
| T41 | 人工窗口过期、永久、活跃代、双节点新代 | 同意图单实例；过期终态新代；活跃同hash回原代/异hash冲突 | API+PG受控交错 |
| T42 | 重跑按钮与HTTP重试、清理源详情 | 新requestId只建一个子实例；源身份复用/过期日/UNKNOWN不重跑；去重摘要仍可查 | API+PG |
| T43 | trigger暂停/恢复/归档、ONCE完成 | status与nextFire一致；删除保历史；已入队按约定继续 | API+PG |
| T44 | SCHEDULED/RETRY_WAIT/授权/阻挡/租约到期 | 定时扫描无需事件也恢复；不重复扣retry_count；超deadline无新写 | 时钟控制+PG |
| T45 | 旧Worker慢响应、核验耗尽与凭据撤回 | 停止未确认不释放隔离；借用账号permit无死锁；撤回凭据不被复用 | HTTP/浏览器+PG |
| T46 | RUNNING各门禁变化及已确认前序动作 | §5.4每行状态、attempt、retry_count与permit正确；停止/效果未决保留UNKNOWN | 故障注入 |
| T47 | 部分索引导入/导出/ALTER/Catalog、UTC填充 | 三组唯一谓词正确；排序保留；MySQL/未知表达式明确报错；PG重复活跃插入失败；跨JVM时区全部U字段同UTC | codegen+真PG |
| T48 | 两节点200/min、突发、慢远端、重试 | §19固定负载及SLO分别报告；DB短事务/池预算/队列稳定证据 | 性能与完整应用 |
| T49 | 依赖增删/成功提交/重复晚到事件并发 | 接收者快照与版本确定；过期边SKIPPED；成环两种交错均拦下；显式回放独立身份 | 真PG多连接 |
| T50 | 日历导入与绑定/物化并发 | 版本和游标一致；例外不造额外触发；旧Execution快照不变；冲突整体回滚；暂停/恢复不提前消除jitter或退避 | 真PG+API |
| T51 | 低优先级资源阻挡跨多轮与热点账号争用 | 全候选aging可推进、锁繁忙换候选、不越过隔离及SERIAL前驱 | PG负载 |
| T52 | 日志队列满/重启/换owner/游标续读 | 关键账本保留；可观测掉日志/缺口；旧epoch不晚插到游标之前，失联丢失量unknown且INCOMPLETE可查 | 故障注入+API |
| T53 | 私有附件上传中断/跨执行读取/删除重试 | 无永久公共URL；身份/权限匹配；孤儿补偿、远端删除确认/持久重试；附件失败不改业务结果 | storage+HTTP |
| T54 | 新旧key轮换、缺key、AAD错配、并发刷新 | 旧AI密文兼容；按keyId读取；CAS不回写旧秘密；可恢复批次 | 密码单元+PG |
| T55 | 凭据事务回滚、异步日志失败、内部工具 | 审计和变更同提交/回滚；入口统一；无密文/秘密正文 | PG+日志 |
| T56 | 账号与任务创建中断及重命名 | 提交后唯一job绑定、job_code稳定、回滚无孤立记录 | API+PG |
| T57 | PINNED/FOLLOW_PUBLISHED/回滚与物化交错 | 实际冻结版本确定、旧执行不漂移，撤销后未决动作保留UNKNOWN核验 | PG+API |
| T58 | SERIAL等待授权、双入队SKIP、三次REPLACE | 队首规则和替代链稳定；未知副作用不被越过 | PG受控交错 |
| T59 | 代理探测双节点、旧探测响应、UNKNOWN路由TTL | 探测单飞；停用不复活；等待/退避跨TTL保持路由；在用节点出口禁止原地变更 | PG+代理夹具 |
| T60 | 详情提前清理、永久回执、未决投递与成果 | 独立摘要/审计/成果存续；父详情清理后改默认值不改原expires_at；保护引用不被级联删除 | PG+存储 |
| T61 | 通知展开并发、成功/失败/未知混合与单项重投 | 成功项不重发；未发送可重试；未知查询或人工处置；规则改版不重复展开，实际发送匹配快照；聚合窗口仅一次摘要；首供应商已接受但超时不调用第二供应商，配额不归还 | 渠道夹具+PG |
| T62 | FIXED_DELAY前驱UNKNOWN、日历禁用及恢复 | 未终结不产生后继；恢复有界顺延；手动回放不推进周期；reset/日历改版/晚终态与misfire无漏触发或重复 | PG+时钟控制 |

### 18.3 验证与交付方式

遵循 [编码规范 §11](CODING_GUIDE.md#11-2026-11-全项目修复后的强制规则) 与 [验证规范](VERIFICATION_GUIDE.md)：后端运行实际 codegen、编译、格式检查及相关测试；Bean/依赖变更包含完整应用 readiness 和真实 HTTP 登录/会话；前端运行类型、格式、构建与所涉及浏览器验收。

PG 行锁、事务和部分索引以真实 PostgreSQL 验证；H2 和 mock 不替代。缺失 fixture 导致跳过的项目标为未执行。第三方请求使用可控 Provider/站点夹具，实际站点结果另列 Provider、Client 类型和目标站版本。

本次纯文档验收只检查内容一致性、引用、Markdown结构、JSON示例与改动范围，不启动服务、不执行迁移、不把预期测试写成已通过。

<a id="capacity"></a>
## 19. 容量目标与配置清单

### 19.1 负载模型与容量验收

目标分开：持久规划1万个Definition、物化200个到期实例/分钟；执行吞吐由工作负载与并发决定。HTTP4/浏览器2是单节点起步值，不构成200次/分钟的执行承诺；attemptTimeout=180秒是预算上限，不能代入平均服务时长。

本次性能验收采用两节点配置，各HTTP24、浏览器8，集群上限HTTP48/浏览器16；另预留核验HTTP4/浏览器2和授权/探测的有界额度，所有请求仍经过各origin限流。明确固定测试负载：200次/分钟均匀到达，90% HTTP（平均10秒、p95≤20秒）、10%浏览器（平均30秒、p95≤60秒），服务时间包含等待远端响应和上下文准备；有重试场景单列，不假装无故障吞吐可覆盖重试放大。

目标利用率ρ≤0.7，计算式 `C≥ceil(λ×平均秒数/ρ)`：HTTP=ceil(180/60×10/0.7)=43，浏览器=ceil(20/60×30/0.7)=15；配置48/16提供余量。若实测平均时间增大或重试率r增大，按有效到达率λ×(1+r)重算；当站点限流/代理供给低于该速率时显示资源瓶颈，不靠增加worker声称达标。

正常资源充足条件下，200/min持续30分钟，物化延迟p95<3秒、可运行实例入队至开始p95<15秒、队列无持续增长；另测每5分钟1000个同秒到期的峰值，只要求物化在30秒内收敛并分别报告开始等待/完成耗时，不把均匀流SLO套给突发。按固定输入记录attempt数、实际到达率、平均/p95耗时、错误/UNKNOWN数、父锁争用、DB等待和内存。

网络等待不持DB事务。每节点起始Hikari maximumPoolSize=20，job内部同时DB事务≤8，保留API/系统任务份额；Σ各节点池上限+运维预留≤PG max_connections。测试DB池等待p95<100ms、单事务p95<100ms，超预算先定位SQL/热父锁，再扩池。并发64个网络动作不等于需要64条数据库连接。浏览器节点资源按实测上下文RSS峰值×并发+JVM/系统预留估算并留至少30%余量，验收报告记录CPU/RAM和PG版本，不能以未测配置保证吞吐。

日常1万次/日、每次20条日志，30天约600万日志；这是日常存储档位，与200/min峰值不同。若200/min全天持续，则28.8万执行/日、30天1.728亿日志、90天2592万执行，需据此测索引、清理与磁盘。按实际平均行尺寸、索引和WAL测容量，留30%空闲，不把上述行数当作磁盘字节。

### 19.2 初值与边界

| 配置 | 默认建议 | 允许范围/语义 |
| --- | --- | --- |
| 扫描周期 | 1秒 | 1～60秒；不改变Cron本身的秒级表达能力 |
| 单轮触发器扫描批量 | 100 | 1～1000 |
| 节点HTTP/浏览器并发 | 4/2 | 1～128 / 0～32；0表示该节点无浏览器能力 |
| 全集群资源并发 | 显式设置 | 1～1024；节点和集群上限同时生效 |
| 租约/心跳 | 60/10秒 | 租约≥3倍心跳；租约30～600，心跳5～60 |
| maxAttempts | 3 | 1～10，首次加技术重试配额；授权恢复/核验不扣配额 |
| attemptTimeout | 180秒 | 1～3600；浏览器特定长任务另有明确能力上限 |
| executionTtl | 3600秒 | 1～604800；签到还受业务日结束裁剪 |
| jitterSeconds | 0 | 0～300，默认关闭 |
| catchUpLimit/age | 20次/24小时 | 1～1000次、1秒～30天；签到继续按业务日限制 |
| 熔断阈值/冷却/半开 | 5/300秒/1 | 阈值1～1000；冷却1～86400秒；半开1～10；关闭用 enabled=false |
| origin 每分钟请求额度 | 60 | 1～60000；0为显式不限，仍受执行并发限制 |
| 保留天数 | 90/30/7/400/30/365 | execution/log/artifact/daily/dedup/audit；null继承、0永久、1～3650 |
| 单日志/响应/工作流大小 | 16KiB/2MiB/256KiB | 服务端限制，超限截断摘要或终止解析并记录原因 |
| Cookie导入大小 | 256KiB | 最多300条，单条值8KiB；超限有字段提示 |
| 单次清理批量 | 1000 | 1～10000；按事务耗时继续限流 |
| maintenance/reconcile周期 | 5/15秒 | 独立配置1～60秒，批量1～1000，默认100 |
| 自动核验次数/窗口 | 8/24小时 | 次数1～100，窗口1～168小时；耗尽转MANUAL保留UNKNOWN |
| aging阈值 | 60秒 | 10～3600秒，封顶9 |
| 父锁/单候选SQL预算 | 50/500ms | lock_timeout≤statement_timeout；繁忙换候选 |
| 节点日志队列/批量/冲刷 | 10000/200/500ms | 有界且公开掉日志指标 |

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

### 20.3 v5评审问题处理与复核依据

v5评审基线SHA-256为 `a462a923994b490b300d8b0a69f3cd905cdfd85975903cb46e446862c02cfaa8`，原文保留用于核对，不作为当前实施合同。以下“已修订”仅代表设计文字、字段、接口和验收已有对应；产品测试仍待实施执行。

| 评审编号 | 问题/本次处理 | 设计依据 | 对应验收 |
| --- | --- | --- | --- |
| P1-01 | 30天窗口与执行永久唯一冲突 → 请求代次、父锁、不可复用执行键及独立摘要 | §3.4、§11.3、§17 | T16、T41、T60 |
| P1-02 | 人工重跑身份不明 → 新requestId、HTTP重试复用、源状态/日期/快照与链接 | §3.4、§13.4 | T17、T42 |
| P1-03 | 触发器缺归档字段 → 单一status、归档证据、ONCE完成/重置语义 | §4.7、§11.2、§13.2 | T15、T43 |
| P1-04 | 恢复轮询/期限/核验缺失 → 双维护器、预算、MANUAL、停止证明和隔离借用 | §6.5、§7.3、§11.3 | T09～T11、T44、T45 |
| P1-05 | 部分索引超出现有生成链 → AST+排序全链、精确谓词和Catalog比对 | §11.9 | T36、T47 |
| P1-06 | 容量口径未定义 → 峰值入队与吞吐分开，负载配比/平均时长/利用率/DB预算 | §19 | T48 |
| P1-07 | 运行中门禁失败去向不明 → 状态表、重试计数、物理停止与隔离释放 | §5.4、§6.5 | T14、T28、T46 |
| P2-01 | 依赖/日历并发与版本 → 本次保留全部能力，接收者快照/图锁/日历锁 | §4.8、§6.6 | T06、T39、T49、T50、T62 |
| P2-02 | aging无法落到索引 → 持久提升、READY索引与有界父锁 | §5.3、§6.2、§11.9 | T12、T51 |
| P2-03 | 日志写入/排序/背压不明 → 同步账本、异步详情、锁内序号与同事务批写、缺口 | §16.4 | T52 |
| P2-04 | 附件存储归属 → ArtifactStore、私有服务主体接入与补偿账本 | §8.7、§11.4 | T30、T53 |
| P2-05 | keyId/轮换被误当已有 → 独立vault、AAD、key ring、旧AI兼容 | §15.2 | T54 |
| P2-06 | 异步OperateLog不足以审计 → 追加事务审计与独立保留 | §15.3 | T55、T60 |
| P2-07 | job_code、账号健康与绑定 → 稳定accountId编码、提交点绑定、分离枚举 | §3.2、§9.3、§11.5 | T22、T56 |
| P2-08 | 工作流发布与定义版本 → PINNED/FOLLOW_PUBLISHED及锁内冻结 | §8.5 | T15、T57 |
| P2-09 | 并发决策点、REPLACE → 入队父锁+claim复核、持久前驱链 | §5.2 | T13、T58 |
| P2-10 | 代理探测/路由期限 → 探测单飞、会话代次、UNKNOWN路由保护 | §10.2～§10.3、§11.7 | T26、T59 |
| P2-11 | 时间/清理词义与跨表引用 → 写deadline/核验窗口分离、摘要与引用保护 | §7.3、§17 | T32、T44、T60 |
| P2-12 | 分项通知恢复仅有条件句 → 首次展开冻结快照、单次发送SPI、逐项回执/配额/未知处置与聚合 | §16.1、§11.4、§13.2 | T31、T61 |
| 复核-01 | FIXED_DELAY全终态指针CAS、misfire和补偿；恢复不跳过抖动/退避 | §4.2、§4.6、§5.4 | T44、T50、T62 |
| 复核-02 | 代理在用节点不可变、等待跨TTL保护；工作流撤销按副作用分类 | §8.5、§10.2～§10.3 | T46、T57、T59 |
| 复核-03 | UTC自动填充、远端附件删除确认、日志不完整标记和独立账本期限 | §8.7、§11.1、§16.4、§17.2 | T47、T52～T53、T60 |

前轮把默认并发与200/min直接判为不自洽的结论收窄为“缺负载和容量合同”；超时上限不代表平均耗时。前轮建议延后DEPENDENCY/日历不采纳，全部纳入本次D1～D6。没有依据的开发耗时估计不作为排期，后续仅按实际实施与验收证据报告完成。
