# 定时任务与自动签到续开发记录（2026-11-28）

## 基线与结论范围

工作区为 `F:\qtMusic\astral`，HEAD 为 `527bc76f32a9e8e63c22d20b85471f494e57d599`。开始时任务、签到、数据库迁移和前端已有大量未提交文件，本次在这些文件上继续修复，未创建提交，也未覆盖原有其他改动。初始状态保存在 `.verification/continue-20261128/baseline-status.txt` 和 `baseline-diff-stat.txt`。

此前开发的是通用定时任务中心及自动签到插件，入口分别为 `/dashboard/job`、`/dashboard/plugin/checkin`。实现覆盖六种触发器、持久执行、授权恢复、HTTP/浏览器工作流、代理、结果核验、统计及保留策略。原实现存在编译、装配和真实执行阻断，不能视为已经完成验收。

本次修复和本地验证不代表真实第三方站点、前端浏览器布局或长时间容量验收完成。[历史验收表](../2026-11-20-checkin/ACCEPTANCE.md) 保留原结论；下面的结果只覆盖明确列出的场景。

## 修复内容

| 问题 | 根因与处理 | 回归入口 |
| --- | --- | --- |
| 后端完整启动失败 | 浏览器 Handler 立即依赖附件服务，经过计划、定义服务重新依赖 Handler 注册表。改为按需获取附件服务，消除构造循环 | `AdminHttpAcceptanceTest`；浏览器 Handler PG 回归 |
| 设备码账号经代理执行失败 | HTTP 连接器传入空 TLS 策略查找器，连接前即抛出 NPE。保留固定 DNS、主机名及 TLS 校验并提供有效策略 | `CheckinDeviceExecutionPostgresTest` |
| 真实 worker 的账号归属检查和代理配置错误 | JDBC 账号映射遗漏 `jobDefinitionId`、`proxyGroupId`；站点映射遗漏默认任务模板，导致共享熔断策略不可读 | 浏览器授权唤醒、任务模板 PG 回归 |
| HTTP Cookie 导入验证成功后仍报错 | finally 中误走浏览器释放路径。按执行器调用对应释放逻辑 | `CheckinWritePersistenceTest` |
| 已结算日统计仍无法证明完整覆盖 | 误用事件最早观测作为结算证据；改取不晚于结算时刻的最新有效覆盖观测 | 每日汇总、统计、覆盖重放 PG 回归 |
| HTTP 浏览器代理断连可能造成写请求重试 | 明确响应关闭连接；上游无响应头时返回 502，保留 UNKNOWN 和只读核验语义 | 浏览器 Session、Handler 丢响应场景 |
| 短暂数据库争用被判永久失败 | HTTP Handler 将临时数据库异常传回宿主，宿主在没有未确认副作用时进入有限重试；有未确认副作用时继续 UNKNOWN | 内核 PG 专用回归 |
| 迁移后结构校验持续报不一致 | 覆盖账本的 28 个触发器和 5 个索引缺少声明，浏览器候选 CHECK 定义与 PG 规范输出不一致。补齐 schema、已审阅迁移的静态契约及传递函数指纹；补上覆盖哈希的 CHAR 类型 | `JobSchemaPersistenceTest` 8 项，含投影/追加/守卫函数、禁用和删除触发器的漂移检测 |
| 验证入口不能运行或证据失真 | 修复测试编译、缺少迁移、TLS/DNS 夹具、账号绑定约束、容量节点启动、实时指标读取、秒到毫秒换算、种子外键顺序与全局资源额度 | 完整 reactor、容量指标与双节点 bootstrap |
| 调度器开关文案不准确 | 说明关闭后暂停新领取/调度/投递，手动任务等待恢复；维护和核验继续 | 真实 React 断言 |

没有放宽目标地址策略、TLS 验证、凭据隔离或未决副作用保护，也没有通过删断言或跳过集成测试取得通过。

## 环境与证据

后端使用 Temurin 25.0.4.1、Maven 3.9.6、PostgreSQL 16.4、Redis 8.10.3 和本机 Chrome。数据库为本次独占实例 `127.0.0.1:29685`，Redis 为 `127.0.0.1:29686`、DB 15、关闭持久化。PG 数据目录为 `C:\Users\canace\AppData\LocalLow\AstralCheckin-20261128\pgdata`。测试只访问隔离 schema、loopback 目标和本地代理；没有使用生产数据库或真实站点账号。

后端命令与完整输出位于 `.verification/continue-20261128/`。`run-backend.ps1` 为每次执行保存参数、日志和退出码，实际指定 PG、Redis、Chrome，不依赖缺属性跳过。失败尝试原样保留，不计作通过。源码输入和日志哈希另存该目录。

前端使用 Node 24.22.3，依赖按现有 `package-lock.json`。合成 DOM 的 jsdom 来自 `F:\qtMusic\qt-pc\node_modules\.pnpm\jsdom@26.1.0\node_modules\jsdom`。因本机 Node 的完整性级别限制，生产构建在专用 LocalLow 副本执行；源文件、配置、锁文件和构建输入逐项核对，没有读取工作区 `.env`。日志位于 `astral-front/target/continue-20261128-frontend/`。

| 验证 | 状态 | 证据与边界 |
| --- | --- | --- |
| 完整应用 readiness、加密登录、会话/CSRF、权限、登出及任务 HTTP | PASS | `verified-reactor.log`，`AdminHttpAcceptanceTest` 13 项，0 失败/错误/跳过 |
| 浏览器授权提交 outbox 并唤醒等待任务 | PASS | `verified-reactor.log`，真实 PG、Chrome、HTTPS 夹具 |
| 设备授权真实代理执行及核验 | PASS | `verified-reactor.log`，`CheckinDeviceExecutionPostgresTest` 13 项，含最新临时数据库失败传播回归 |
| 双 JVM、双执行器 bootstrap | PASS（局部） | `capacity-bootstrap-3.log`，2 个独立应用 PID 均 readiness，HTTP 与浏览器均完成；不代表稳态或吞吐 SLO |
| 迁移、结构目录与双节点定向复验 | PASS | `migration-contract-fixed.log`，9 项、0 失败/错误/跳过；34 张表全部结构目录一致。另 `migration-final-diagnose.log` 中种子迁移 5 项、启动上下文 1 项、临时异常专用回归 2 项通过，该次整体仍有 2 个随后修复的目录失败 |
| 完整后端 reactor 与实际 codegen | PASS | `verified-reactor.log`，13 模块成功，198 个测试类、1411 项、0 失败/错误/跳过，实际生成 53 个宿主实体。前一轮 `final-reactor.log` 为 1408 项、4 失败、0 错误/跳过，保留失败证据 |
| 签到 schema 独立生成 | PASS | `checkin-schema-codegen.log`，15 个签到 schema 实际生成至隔离目录；整插件目录包含既有空 `qt_user.json`，初次生成失败保存在 `plugin-schema-codegen.log`，不修改无关插件文件 |
| 前端全部 `.test.cjs` | PASS | `all-react-tests.log`，165 项、0 失败/跳过 |
| 前端任务/签到请求与策略测试 | PASS | `api-job-checkin-current.log` 54 项、`api-checkin-statistics-current.log` 5 项、`api-job-policy-current.log` 10 项；分别进程运行以隔离共享 axios adapter |
| ESLint、TypeScript | PASS | `lint-current.log`、`types-current.log`，Node 24 |
| 任务/签到 Prettier | PASS | `task-format-final.log`；全前端另有 4 个既有 table-schema 文件不符合格式，未扩大修改范围 |
| 前端生产构建 | PASS | `production-build-current-2.log`，退出码 0；构建输出包含任务及签到路由 |
| 本次修改 Java 的 Spotless | PASS | `spotless-task-final.log`，32 个文件检查通过 |
| 全仓 Spotless | FAIL | `spotless-all.log`，在已有 schema 模块 6 个文件格式问题处失败；依赖模块被跳过，不能据此推断全仓只有 6 个不合规文件；未全仓格式化 |
| Checkstyle aggregate | 完成，有告警 | `checkstyle-final.log`，退出码 0，1017 个 warning、0 error，其中 85 个位于本次涉及的 8 个生产类，主要为既有大方法复杂度、声明顺序及行长；不是零告警通过 |
| SpotBugs | 完成，有告警 | `spotbugs-final.log`，退出码 0、分析错误 0，共 496 项（High 3 / Medium 493）；详情及评估见下文 |
| 真实前端浏览器布局/键盘/滚轮 | NOT_RUN | React/jsdom 和生产构建不能替代该项 |
| 真实第三方签到及部署 | NOT_RUN | 需要具体站点工作流和授权；本次未配置、发布或调用真实站点 |
| T48 30 分钟稳态及六轮突发 | NOT_RUN | bootstrap 已记录失败/UNKNOWN、事务争用及队列积压；不得据短时成功任务宣称容量达标 |

生产构建工具报告现有 Next.js 16.4.3 有已知安全更新提示。相同构建命令重试后成功，本次没有改框架版本或锁文件；构建成功不消除依赖升级事项。

修复临时数据库异常分类后的双节点样本在 `astral-server/target/capacity-acceptance-4452184374069206627/report/bootstrap-report.json`：HTTP 成功 64、浏览器成功 2、数据库繁忙等待重试 30、UNKNOWN 17、运行中 37，快照没有永久失败。样本在确认两个执行器均成功后提前结束，各统计查询也不是同一事务快照，因此不能据此计算全窗口成功率或吞吐；UNKNOWN 和争用仍需后续容量测试跟踪。

最终全量的双节点报告在 `astral-server/target/capacity-acceptance-4875095949009083964/report/bootstrap-report.json`，状态/原因快照为成功 65（HTTP 64 / 浏览器 1）、数据库繁忙重试 32、UNKNOWN 7、运行中 34；同样仅证明双节点启动和双执行器实际完成，未达到 T48 完整容量验收结论。

最终后端输入指纹为 `.verification/continue-20261128/backend-verified-inputs.json`（1261 文件，回归后差异 0）；逐测试类交叉核对本轮 Maven 日志与 Surefire XML 的收据为 `verified-reactor-receipt.json`，对应 198 份 XML 已保存到 `verified-reactor-surefire/`，避免后续聚焦测试覆盖证据。模块数量为 common 14、schema 32、log 2、auth 29、job 211、system 144、monitor 26、sequence 20、plugin 858、server 75，合计 1411。前端 `current-input-hashes.json` 的 265 个输入与隔离构建副本及当前文件一致。

Checkstyle 的完整结构化清单为 `checkstyle-findings.json`，本次涉及文件的 85 条为 `checkstyle-changed-files.json`。新增数据库异常分类和浏览器代理收尾仍位于既有复杂执行方法中，这些复杂度告警保留；没有调整检查阈值或删规则。由于初始功能大部分未纳入 Git，缺少同输入静态基线，不将全部告警归类为“本次新增”或“已证明无新增”。

SpotBugs 的逐项清单为 `spotbugs-findings.json`，模块汇总为 `spotbugs-summary.json`，原始 XML 与 Checkstyle XML 已保存在 `static-reports/`。High 3 项均已定位：统计服务 `overview` / `daily` 两处为恒真 `IMMUTABLE_COVERAGE_LEDGER` 条件的冗余控制流；浏览器网关 `serve` 一处为捕获 `Exception` 范围过宽，该边界同时处理 I/O 与地址解析/执行围栏的运行时异常，并只输出脱敏失败码。它们不等同于已确认运行错误，也不标记为已消除。

本次涉及生产类的 SpotBugs 逐项处理意见：

| 类/方法 | 项目 | 评估 |
| --- | --- | --- |
| `JobExecutionKernel` 构造器 | JDBC、JSON 的 2 条 `EI_EXPOSE_REP2` | Spring 注入共享协作者，未向外暴露新可变状态；保留报告 |
| `JobExecutionKernel.lockResources` | 未调用的私有重载 | 未影响当前有调用的资源锁路径；未在此次修复中扩展清理 |
| `CheckinBrowserJobHandler` 构造器 | proxies 的 `EI_EXPOSE_REP2` | 注入共享代理服务；本次只延迟解析附件服务 |
| `CheckinCoverageLedgerService` 构造器 | fences、JDBC、JSON 的 3 条 `EI_EXPOSE_REP2` | 注入共享 mapper/基础设施；未新增可变数据出参 |
| `CheckinJobHandler` 构造器 | JDBC、proxies 的 2 条 `EI_EXPOSE_REP2` | 注入基础设施协作者；保留报告 |
| `CheckinJobHandler.execute` | 未读取局部 siteId | `number` 调用仍验证快照字段，不能以删掉调用方式消除告警 |
| `CheckinOwnerPolicy.lockExecutionParents` | 未读取局部 site | `site(..., true)` 必须执行数据库父行加锁；不能删掉调用 |
| `CheckinBrowserGateway.serve` | `REC_CATCH_EXCEPTION` | 连接线程边界统一处理 I/O/运行时失败并关闭 socket；范围过宽作为后续清理项 |

2026-11-28 12:17（Asia/Shanghai）已核对本次 PG PID 30028 / Redis PID 6672 的可执行文件、数据目录和监听端口，正常关闭后两 PID 与 29685/29686 监听均为 0。最终 HTTP/容量子 JVM 和本次 Chrome 未残留。数据、LocalLow 构建副本及日志保留，未交付持续运行的预览服务；停止证据在 `stop-fixtures.log`。未提交 Git、未发布或部署。

## 使用与后续验收

按 [使用指南](../../JOB_CHECKIN_GUIDE.md) 配置加密密钥、启用签到插件、发布工作流并授权账号，再配置并启用任务和触发器。首次部署调度器默认关闭，需要在任务中心设置中开启。任务入队回执不等于签到成功，UNKNOWN 必须先核验。

完整容量目标、真实站点适配和实际浏览器 UI 验收仍按 [设计文档](../../checkin-design.md) 逐项验证；不要将本记录中的局部 PASS 扩展为历史 T1～T62 全部通过。

## 晚间本地预览补验

2026-11-28 晚间继续执行用户要求的本地预览，以下结果接续上文已停止的测试实例，不覆盖历史证据。

- 使用 `F:\qtMusic\local\pgdata` 的 PostgreSQL 16.4、5432 端口，从已有 `astral` 复制 `astral_preview`，只在副本上升级至 `20261120009`。原库未迁移、清空或重置密码。
- Redis 8.10.3 使用 127.0.0.1:6379、DB 7，关闭磁盘持久化；重启 Redis 后会话丢失，业务数据保留在 PG。后端 27000、管理台 3000 均仅绑定 loopback。
- 后端复用上述已验证 JAR，SHA-256 为 `EE47C705D02E669187D068DC69319A1C0C20761B81FE3451EF03457DBED8F6BF`；1261 项后端输入差异为 0。本次未重跑 1411 项后端测试。
- 浏览器实际登录时发现预览地址 `127.0.0.1` 不在默认 CORS 来源中，返回 HTTP 403。修正独立预览配置，使 `127.0.0.1:3000`、`localhost:3000` 均被允许；验证脚本补带 Origin，再次通过完整链路。
- 两个页面还保留“第一阶段 · 后端待集成”等旧提示。改为实际调度与签到配置说明，并指向已可用的统计入口；不改变业务 API 或调度行为。
- 对这两处前端修改重新执行相关 37 项测试，全部通过；ESLint、TypeScript、修改文件 Prettier 和生产构建通过。首次测试误设 `NODE_ENV=production` 导致 `React.act` 不存在，改为 `test` 后重跑；首次构建因旧副本的外部依赖 junction 失败，改用独立依赖副本构建通过，没有修改锁文件或系统 ACL。
- 新构建位于 `C:\Users\canace\AppData\LocalLow\AstralCheckin-20261128\frontend-preview`，265 项输入与当前源文件一致，另存 `frontend-preview-inputs.json`。上文旧前端指纹仅表示当时版本，当前两个提示组件以此次记录为准。
- 新前端通过同源 API 验证 RSA 登录、Cookie 会话恢复、任务/执行/Handler/节点/站点/账号读取、缺失 CSRF 拒绝、非法写入校验和登出。`/login`、任务中心、自动签到三个页面均实际响应。浏览器实际检查任务列表、设置、签到站点空态、新建站点表单打开/取消、跨站点统计查询及更新后的提示。

预览保持运行，账号为本地 `admin/admin`。自动签到插件已启用，调度器仍关闭，未配置真实站点或发起外部签到。上述浏览器补验仅覆盖已列场景，完整键盘/滚轮/跨 tab/布局矩阵、真实站点及 T48 容量验收仍待完成。

启动脚本、私有配置、PID/目录/端口归属、HTTP 收据和日志位于 `F:\qtMusic\local\astral-preview`；使用说明为该目录的 `README.md`。私有配置中的签到密钥与 `data/` 内 RSA 密钥需保留，不纳入 Git。未创建提交或部署生产。

## 定时任务界面与配置流程改版

本轮按用户要求继续改进界面，宿主功能统一命名为“定时任务”，插件入口命名为“网站任务”。签到仍是网站操作的一个具体用途，未宣称新增任意脚本或任意网站的自动适配能力。

- 新建系统任务改为“做什么 → 何时执行 → 确认配置”三步；任务标识自动生成，类型来自实际 Handler 注册表。网站任务提供独立入口以及操作流程、账号授权、执行计划的顺序说明。
- 常用时间直接选择每天、工作日、每小时等预设；未来执行时间和下次计划按任务时区显示，原始 Cron、UTC、随机区间明细保留在折叠项内。窗口候选范围不显示成已确定的单个时刻。
- 列表保留任务、状态和主操作，次级操作收进“更多”；窄屏将状态并入任务内容，保持配置和更多按钮可见。确认弹窗取消后恢复原按钮焦点。页面复用现有浅色、深色语义令牌。
- 调度开关和当前状态优先展示；高级重试、超时、并发和保留策略折叠。只有点击保存才提交设置，并保留未编辑字段和版本约束。
- 修复任务保存后异步创建计划未被等待的问题。任务和计划回执全部确认后才完成；计划回执失败时展示已经保存的任务并锁住重复创建，提示重新打开核对。
- 新增 `V20261128001__scheduled_task_navigation.sql`，仅将原默认“任务中心”菜单更新为“定时任务”，保留用户自定义名称和历史迁移 checksum。预览库已正常迁移，原 `astral` 库未修改。

当前运行后端产物为独立复制的 `astral-server-62265c6bf8499c3a.jar`，SHA-256 为 `62265c6bf8499c3a20a16b4f2799e21faefe88108d6f5d4e52765ef8dc89b665`。从独立路径运行避免锁住 Maven 目标文件。前端为 `C:\Users\canace\AppData\LocalLow\AstralCheckin-20261128\frontend-ui` 的生产构建，273 项输入含 Prettier 配置，启动时逐项核对。启动脚本继续使用原预览配置和加密密钥。

| 验证 | 结果及边界 |
| --- | --- |
| 菜单迁移与插件回归 | `ui-backend.log` 实际运行 `JobCheckinSeedMigrationTest` 5 项、`PluginRegistryImplFailureTest` 6 项，0 失败/错误/跳过。该次测试完成后的打包因运行中的 JAR 被占用而失败；核对并停止原预览后端后，`ui-package.log` 单独打包成功，该次不重复计测试。 |
| 后端 Spotless | `ui-spotless.log` 检查本轮改动的两个 Java 文件通过。其他后端规则沿用上文记录，不宣称全仓静态告警清零。 |
| 后端输入对照 | 旧 1261 项输入中的变化只有插件显示元数据和种子迁移测试；新清单增加本次迁移及此前未收录的 5 个 Markdown 资源。上文 1411 项结果作为旧版基线，未冒充本轮重跑。 |
| 前端回归 | `ui-tests-final.log` 169 项全部通过；浏览器发现布局问题后的最终行为复验 `ui-tests-release.log` 23 项全部通过，包含新增时区/随机窗口显示回归。两轮有重复用例，不累加为独立测试数。其后只有列表响应式 CSS 修正，重新执行静态检查和生产构建。 |
| API 与策略回归 | `ui-api-final.log` 54 项、`ui-policy-final.log` 10 项，全部通过。 |
| ESLint、TypeScript、Prettier、生产构建 | 最终 `ui-*-layout.log` 全部通过。Prettier 范围为任务/网站组件及 dashboard layout，未扩展为全前端格式已通过。 |
| 真实应用及 HTTP | 当前 JAR readiness UP；`ui-http-layout.log` 和 `http-verification.json` 验证同源代理、RSA 登录、Cookie 会话、相关读取、CSRF 拒绝、非法写入校验和登出；调度器保持关闭。 |
| 浏览器操作 | 实际检查 375px 手机、默认预览宽度及 1440px 桌面布局、浅色/深色主题；保存演示草稿与每天 09:00 的计划，重新打开读取与编辑；真实时间预览；更多菜单、启用弹窗取消及焦点恢复；网站新建表单打开/取消；设置折叠区及调度关闭状态。 |

首次隔离格式检查遗漏 `.prettierrc`，使用了 Prettier 默认值；已补齐输入复制范围，按仓库配置重新格式化和检查。失败日志保留，不以默认配置检查代替仓库规则。Node 在工作区的写权限限制通过隔离构建处理，源文件更改仍使用 `apply_patch`，未修改系统权限。

全部本轮日志及命令收据位于 `F:\qtMusic\local\astral-preview\logs`，当前输入和产物收据为 `F:\qtMusic\local\astral-preview\ui-verification.json`。临时测试 PG 29685 已确认归属后正常停止，数据保留。人工预览 PG 5432、Redis 6379、后端 27000、前端 3000 保持运行。

本地账号仍为 `admin/admin`。新增的“界面演示 · 每日检查（草稿）”保留为 DRAFT，未启用或执行；自动调度关闭，网站及账号为空。真实第三方操作、完整跨设备矩阵和 T48 容量验收不在本轮界面验证结论内。

## 网站配置并入定时任务

按用户要求将两个使用入口合并，侧栏、页签和搜索统一为“定时任务”。网站插件仍承担原有后台能力与启停状态；不迁移业务数据、不改权限码及 API 路径。

- “网站与账号”成为定时任务页内分区，保留站点、账号、操作流程、授权服务、代理池与成果统计。取消独立页面标题与往返跳转。
- “新建任务”统一选择网站任务或系统任务。网站操作进入同页配置，账号创建后仍自动绑定草稿任务；系统维护使用既有三步向导。
- 插件导航指向 `/dashboard/job`，壳层按路径去重并保留已有宿主菜单名称。只有网站查看权限时仍可在同一页面进入网站配置，不请求无权访问的任务列表和调度设置。
- 分区用 URL `tab` 参数恢复。旧 `/dashboard/plugin/checkin` 地址重定向到 `/dashboard/job?tab=sites`，执行回执链接进入同页执行记录。

| 验证 | 本轮结果与范围 |
| --- | --- |
| 前端回归 | `unified-tests.log` 177 项通过，0 失败/跳过；其中 `job-unified-center.test.cjs` 7 项覆盖统一新建、只读权限隔离、分区链接、旧地址跳转、菜单及搜索去重与插件导航补位。使用真实 React 生命周期与 HTTP adapter 边界替身；不等同服务端角色权限全量验收。 |
| 前端静态与构建 | `unified-lint/format/types/build.log` 全部退出 0；格式检查范围为任务/网站组件、dashboard layout 及本轮两个页面入口。 |
| 后端 | `unified-java.log` 的 `PluginRegistryImplFailureTest` 6 项通过，0 失败/错误/跳过；改动的插件文件 Spotless 通过。`unified-package.log` 打包成功，打包跳过测试，不另计测试数量。 |
| 实际运行与 HTTP | 新 JAR readiness UP。`unified-http.log` 验证 RSA 登录、Cookie 恢复、同源 API、CSRF 拒绝、非法写入、登出、插件导航路径与页面响应。Next 流式响应以 HTTP 200 携带 `NEXT_REDIRECT`；脚本验证实际跳转指令，浏览器另验最终 URL，不要求流式响应必须返回 307 状态码。 |
| 浏览器 | 统一新建选择、系统向导、网站新建表单打开/取消、旧地址实际跳转、执行记录刷新恢复；375px 手机与 1440px 桌面、浅色/深色、展开插件目录确认无重复入口。恢复浅色及默认 viewport，停留在网站配置分区。 |

本轮后端产物 `astral-server-565dda1c7e635aa5.jar`，SHA-256 `565dda1c7e635aa5c713bcce5f67e2b413615b69c6bb1b40678f79f9d8018554`。前端输入 274 项、后端输入 1267 项，逐项哈希与运行产物校验记录于 `F:\qtMusic\local\astral-preview\unified-verification.json`；此前 `ui-verification.json` 为上一版证据。预览后端 PID 29608、前端 PID 29232，数据库、Redis、加密密钥及已有草稿保留，调度器关闭，未执行真实外部任务。

## 网站空状态与页面层级调整

用户指出“尚无站点”区域观感杂乱。原页面在零站点时仍展示三步骤说明、工具栏、空表头、分页及末尾说明，首次配置入口重复。此次仅调整前端展示，后台 API 与数据保持原样。

- 成功读取且总数与记录均为零时，使用 `SectionCard` 和 `EmptyState` 显示“添加第一个站点”、简短说明及一个“添加站点”按钮，直接打开既有表单。已有站点显示列表与工具栏，总数不为零的空页仍保留分页。
- 读取中显示加载提示；失败显示错误与重试；已有列表刷新失败时保留旧数据并明确提示，不伪装为首次配置。
- 网站二级导航改为文字下划线，顶部调度状态收为紧凑提示，移除页面重复说明。所有颜色沿用现有语义令牌。
- `empty-state-tests.log` 实际执行 182 项前端测试，全部通过、0 跳过。新增 5 项真实 React/HTTP adapter 回归覆盖空状态与表单入口、加载、错误重试、旧数据保留及非零总数的空页。初次聚焦测试暴露旧 fixture 分页和字典响应形状错误，修正夹具后重跑通过；失败日志保留，不计为产品缺陷。
- `empty-state-lint/format/types/build.log` 均退出 0；Prettier 检查本轮三个 TSX 文件。`empty-state-http.log` 通过本地 readiness、同源代理、登录会话、读取、写保护、无效写入和页面响应检查。
- 浏览器实际检查 1440×1000 桌面、375×900 手机的布局，手机浅色/深色，桌面和手机的添加表单打开/取消；尺寸切换动画结束后核对稳定布局。控制台无错误，最后恢复浅色和默认 viewport，预览停在网站配置。

本轮收据为 `F:\qtMusic\local\astral-preview\empty-state-verification.json`，另存前端输入与 HTTP 快照。后端继续使用上一节 JAR，1267 项输入及产物哈希一致，未重跑 Java 测试。前端 PID 更新为 31360，后端仍为 29608；原预览库、密钥与草稿保留，调度器关闭，未创建真实站点或执行外部任务。前一节 `unified-*` 为当时合并版本的历史证据。
