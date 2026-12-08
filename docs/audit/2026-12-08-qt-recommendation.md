# Astral 轻听推荐交付验证（2026-12-08）

## 输入与交付范围

- 基线：`6e22ac067a2e7a7dd32c61dc93d6514f3c88834c`；本次变更位于 Astral 工作区，未提交、未发布。
- 范围：批量合格播放接收、永久幂等凭据、用户歌曲累计历史、共享歌曲特征分析、服务端每日推荐/FM、明确偏好、管理台曲风分析、规则调参与增量维护。客户端代码由客户端负责人接入。
- 协议：[QT_RECOMMENDATION_V2.md](../QT_RECOMMENDATION_V2.md)；报文：[qt-recommendation-batch-v2.json](../qt-recommendation-batch-v2.json)。
- 最终源码指纹：`.verification/qt-recommend-inputs-final.json`；分阶段测试结果：`.verification/qt-recommend-test-results.json`。这些是保留在本机的验证附件，不是受控生产配置。
- JDK：Temurin 25.0.4.1；Maven：3.9.6；PostgreSQL：17.7；Redis：8.10.3；管理前端：现有锁文件依赖。
- 交付 JAR：`astral-server/target/astral-server-1.0.0.jar`，SHA-256 `2A84E5DCF70FDDBDD8561F9020E5CBCFA68A3FF83EFF76650D5F7DFB335FE641`。本次实际 HTTP 验收使用完整应用入口与生产 classpath，不声称已启动该打包 JAR 或生产容器。

## 回归结果及继承依据

按测试类合并本轮日志，以修复后重跑结果替换同类先前结果，共 **215 类、1537 项：1529 通过、0 失败、0 错误、8 跳过**。这是一条完整 reactor 尝试加定向修复重跑的验证链，不是一次无中断全量绿灯；不累计残留 Surefire XML。

| 阶段 | 结果 | 日志（均位于 `.verification/`） |
| --- | --- | --- |
| 初次完整 reactor | Job 测试夹具跨连接使用 TEMP 表失败；未当作推荐产品缺陷 | qt-recommend-reactor.log |
| 修复夹具后完整 reactor | Job 211 项通过；Plugin 952 项中一个已有夹具类型绑定错误、8 项可选跳过；Server 未执行 | qt-recommend-reactor-final.log |
| Plugin 夹具修复并 install | CheckinWritePersistenceTest 20 项通过，插件打包安装成功 | qt-recommend-fixture-repair.log |
| Server 全量 install 尝试 | 80 项中两处迁移测试问题；真实 HTTP 14 项通过 | qt-recommend-server-final.log |
| Server 迁移夹具修复并 install | 受影响两类 13 项通过，服务器 JAR 打包安装成功 | qt-recommend-server-fixture-repair.log |

完整 reactor 的生产输入与后续成功验证一致；之后只有测试夹具与说明文档调整。旧源码指纹与最终生产输入已逐项比对。未受影响类继承本轮完整日志结果，不将它们报告为最后一条定向命令重跑。

四处夹具修复保持业务断言：Job 的跨连接 TEMP 表改为随机隔离 schema 内普通表；Checkin 的 bigint ID 参数用 Long 绑定；代理协议迁移的“3 次迁移”断言明确限定到原目标版本，再升级最新版本；通知迁移的回退 search_path 哨兵移到随机隔离 schema，继续验证目标表创建与哨兵内容/结构保留，不在共享 public schema 建表。

8 项跳过来自 `Hysteria2TunnelTest`（3）及 `XrayTunnelTest`（5），原因是未配置 `astral.checkin.proxy.xray-executable`，与推荐链路无关。必要推荐、真实 PG 与 HTTP 用例均实际运行，零跳过。

关键覆盖：

- FeatureAnalysisTest 3 项、RecommendationPostgresTest 7 项、QtGlobalExceptionHandlerTest 1 项、RecommendationBearerFilterTest 1 项均通过。
- 真实 PG 验证重复/冲突 ID、批内冲突、多账号隔离、延迟报告、30 秒边界、并发重试、事务回滚、全站歌曲召回、日推/FM 稳定性与屏蔽、规则 CAS/增量重算。
- AdminHttpAcceptanceTest 14 项通过：真实应用 readiness、加密登录、Cookie/CSRF、推荐 Bearer 上报/去重/分析/日推/FM、参数错误320、同一会话撤权403与 COMMON005。
- FreshDatabaseMigrationTest、PluginStartupContextTest 及迁移兼容用例通过，覆盖新迁移至 V20261208002 及再次启动幂等。
- SQL 夹具安全脚本 2 项通过：`python -m unittest discover -s scripts -p test_sql_fixture_safety.py`。

核心命令均在 Astral 根目录使用上述 JDK/Maven：

```powershell
$env:JAVA_HOME='C:/Users/canace/.jdks/temurin-25.0.4.1'
& C:/apache-maven-3.9.6/bin/mvn.cmd install '-Daudit.postgres.port=55432' '-Daudit.redis.port=39686' '-Daudit.chrome.executable=C:/Program Files/Google/Chrome/Application/chrome.exe'
& C:/apache-maven-3.9.6/bin/mvn.cmd -pl astral-plugin '-Dtest=CheckinWritePersistenceTest' '-Daudit.postgres.port=55432' install
& C:/apache-maven-3.9.6/bin/mvn.cmd -pl astral-server '-Daudit.postgres.port=55432' '-Daudit.redis.port=39686' '-Daudit.chrome.executable=C:/Program Files/Google/Chrome/Application/chrome.exe' install
& C:/apache-maven-3.9.6/bin/mvn.cmd -pl astral-server '-Dtest=JobCheckinSeedMigrationTest,NoticeMigrationCompatibilityTest' '-Daudit.postgres.port=55432' install
```

## 管理前端与生成检查

ESLint、Prettier、TypeScript、全部 **268 项测试（零跳过）**、Next.js 生产构建通过，包含新路由 `/dashboard/qt/recommendations`。日志为 `.verification/qt-recommend-frontend-{lint,format,types,tests,build}.log`。React 测试的 jsdom 复用自 `F:/qtMusic/qt-pc/node_modules/jsdom`，没有改动客户端代码。

新增页面测试覆盖请求白名单、长整型 ID 保真、切换用户/卸载取消旧分析与预览、请求失败和合法空结果区别。

实际运行宿主 schema 生成，并对七份新插件 schema 单独执行生成器；生成字段/类型、INPUT 主键及自动填充注解与实现一致，见 `.verification/qt-recommend-codegen.log`。

Spotless、Checkstyle 完成，见 `.verification/qt-recommend-quality-final.log`。Checkstyle 为 warning 门槛，总计779条 warning、0条 error；其中推荐新增6条复杂度告警，分布在 FeatureAnalysis.aggregate、ListeningIngestionService.ingest、RecommendationService.rank 和 RecommendContract.validate。已逐项检查分支用途并由边界/事务回归覆盖，保留为维护性限制，不声称静态告警清零。

最终 `mvn spotless:check spotbugs:spotbugs` 退出0，12个有编译产物的模块完成分析，分析器错误/缺失类均为0；日志为 `.verification/qt-recommend-static-final.log`，逐模块及新推荐文件结果保存在 `.verification/qt-recommend-static-results.json`。日志的“Skipping report goal”指报告展示步骤，实际分析完成并产生当次 XML；根聚合 POM 无字节码。

SpotBugs 共543条发现（2条高优先级、541条中优先级），没有以构建成功冒充零告警。2条高优先级位于本次未修改的 CheckinStatisticsService 与 CheckinBrowserGateway。新增推荐范围40条均已核对：38条为 record DTO 的 List/Map 引用暴露告警（19条读、19条构造存储），这些对象仅在本次请求/序列化过程中流转，持久缓存是数据库 JSON，没有进程共享可变 DTO 缓存；2条为空指针路径告警，分别位于 Batch 与 style Candidate 校验，前置 require(false) 必抛业务异常，空值不能继续解引用。保留诊断，不全局屏蔽检查。

## 验证边界

- 没有执行新页面的浏览器视觉/交互验收、PC/移动端真实对接、推荐服务生产负载测试、生产部署。前端合成 DOM 和 HTTP 验收不替代这些结果。
- 共同收听、标签与声学距离为首版排序信号；没有 embedding/大模型，没有声称推荐准确率已获线上验证。`mood` 保持 unknown，避免由短窗声学值硬猜情绪。
- 协议中的1000日活服务器/存储建议为容量预算，未用其它模块的容量测试冒充推荐压测。
- 初始曲库依赖合格播放逐步积累；无候选会返回 insufficient_candidates。部署后需要给 App 角色分配推荐 read/write 权限，客户端再打开上报与推荐开关。

## 运行资源与保留证据

本轮使用共享本机 PG `127.0.0.1:55432` 中的随机测试 schema 与任务新建的最小权限 `astral_audit` 角色，未停止共享 PG。任务专用 Redis 为 `127.0.0.1:39686`、DB15、无持久化；HTTP 夹具进程由测试管理并退出。

回收时核对 Redis 可执行文件、任务目录、端口、Windows PID16692（MSYS内部PID1486）及任务PID文件后，执行 shutdown nosave；复查进程和39686端口均不存在，HTTP夹具2446端口不存在。确认无测试连接/残留角色对象，仅剩本任务数据库授权后，撤回 CONNECT/CREATE 并删除本任务创建的 astral_audit 角色；复查角色不存在，共享 PG 的启动时间仍为2026-12-06 10:01:34.934339 UTC。未移除共享PG及其数据。

自动审批审查曾拒绝清理任务临时目录，原因为 `blocked by policy`。失败 PG 目录及临时代码生成目录保留，没有改用其他工具绕过拒绝。`.verification` 日志和源码/产物指纹保留供复核。
# 后续修订：合并推荐页签与动态平台字典（2026-12-08）

本节记录初次交付之后的增量修改；下文初次交付中的独立推荐路由、测试数量和产物哈希是历史证据，不作为本轮重跑结果。

- 「曲风与推荐」并入轻听API页签，地址 `/dashboard/qt?tab=recommendations`；旧独立页保留自动跳转。面板按需加载，保留用户兴趣、共享曲库和分析规则。仅有推荐查看权限的管理员仍能看到统一入口，不请求无权限的版本管理数据。
- 平台支持统一读取 `qt_rec_platform` 的启用字典项，去掉代码平台白名单和固定5个平台限制。上传每批查询一次，推荐/筛选每请求查询一次；新增后下一请求生效，停用后拒绝新上传/显式筛选，并过滤旧FM结果。全部平台为空时返回候选不足，避免空IN查询。
- 默认平台FM请求的幂等身份不随字典新增变化，新增平台不导致相同requestId重试冲突。`V20261208003`只补波点`bd`初始字典项，不改历史迁移、不覆盖已有自定义项。
- 本轮Java回归：`RecommendationPostgresTest`8项、`FeatureAnalysisTest`3项、`PluginIsolationTest`3项全部通过；真实PG上的空库迁移和波点升级/自定义项保留2项通过。PG使用本地5432的postgres数据库、临时专用角色和随机隔离schema；测试结束schema及专用角色已清理，预览库astral_preview保留。
- 前端本轮ESLint、Prettier、TypeScript检查及Next生产构建通过，相关React回归18项通过。因旧Node路径写入EPERM，构建改用应用附带的同版本Node24.22.3；未改权限策略。
- 后端强制重新打包并核对JAR内插件与迁移输入，前后端本地服务已更新。readiness、加密登录/会话/登出、导航、字典、推荐概览、波点筛选、未注册平台拒绝、全部平台预览共12项HTTP检查通过，26个静态资源返回200。旧Next静态路由通过HTML内置跳转兼容新地址（HTTP200）。
- 浏览器工具打开登录页后丢失标签页会话，本轮浏览器交互未验收；不把HTTP/React结果算作浏览器通过。当前进程、构建输入哈希及详细日志分别见 `.verification/qt-recommend-local/services.json`、`tab-dictionary-inputs.json`、`tab-dictionary-http.json`、`tab-*.log`、`dictionary-*.log`。


## 后续修订：心动、常听、探索三种口味（2026-12-08）

本节为平台字典修订后的增量，仅改Astral；PC/移动端由客户端AI接入，未修改两端代码。基线仍为`6e22ac067a2e7a7dd32c61dc93d6514f3c88834c`及本工作区已有修改，输入指纹见`.verification/qt-recommend-local/taste-inputs.json`。

- 每日推荐GET、FM POST与管理预览统一接收`taste=heart/familiar/explore`，省略/null默认heart；未知/空值返回320，结果回显taste。每日快照按口味隔离；FM同requestId变更taste拒绝，空平台身份仍不随字典扩展变化。
- 心动接入现有未删除的收藏单曲/歌单成员与推荐like偏好，按原始平台+歌曲ID匹配共享库，去重且block优先；未上报歌单成员或不在共享库的歌曲暂不可用。收藏只作为推荐信号，不生成播放历史。
- 常听从全部用户合格历史聚合歌手累计次数，定向召回前12位常听歌手各30首，再结合曲风等排序；探索在召回LIMIT前排除所有已听歌手、已听歌曲及歌手未知记录，合作曲任一熟悉歌手即排除。探索缓存读取也重新检查完整历史。歌手不暴力拆字符串；不自动合并艺名或同名跨源歌曲。
- 三模式每歌手上限分别2/4/1。保留全站候选召回、24小时已听过滤、显式排除/屏蔽及跨口味FM近期批次去重。画像仍有限采样，但探索的已听判定和常听歌手频次使用全部历史。无embedding/AI调用，候选不足不伪造或放松探索条件。
- 新增`V20261208004`的歌手规范化函数与GIN表达式索引（无实体字段变更），补充favorite/familiar_artist推荐理由字典，不改历史迁移checksum或平台白名单。Maven构建执行既有代码生成链；表达式索引与现有tags索引一样由Flyway管理。
- 管理页「轻听API → 曲风与推荐 → 用户兴趣」增加心动/常听/探索切换，独立刷新预览，保留兴趣画像；切换用户/平台/口味、卸载取消旧请求，错误不伪装为空态。联调规范同步更新字段、缺失/冷启动/收藏边界、缓存及请求示例。
- 本轮聚焦Java实际18项：RecommendationPostgresTest 12、FeatureAnalysisTest 3、完整应用推荐HTTP链1、空库迁移及现有库口味升级2，全部零失败/错误/跳过。真实HTTP覆盖三口味每日/FM/管理预览、非法taste、FM重试参数冲突及授权，数据库回归覆盖1101首历史下旧歌手排除、合作曲、跨平台、缓存回读及收藏撤销/屏蔽。
- 前端4项真实React/API回归通过（包含快速切换和迟到响应），改动文件ESLint/Prettier、全前端tsc及Next生产构建通过。改动Java文件Spotless通过。没有把前轮全量测试或静态扫描数字计作本轮重跑。首次两次Spotless参数分别误用了glob和被cmd解释的正则管道，修正为逗号分隔文件正则后apply/check成功；均为验证命令问题。
- 当前后端PID29460/27000，前端PID35300/3000；JAR内plugin和迁移与构建输入一致，预览库成功升级至20261208004。真实本地readiness、加密登录/会话/登出、字典/导航/三口味预览和参数拒绝等17项HTTP检查及26个静态资源通过，服务保留运行。进程/JAR哈希/buildId见services.json。
- 浏览器实际登录成功，但本地初始管理员被引导至强制改密页，未改动凭据或绕过门禁；推荐页浏览器视觉/交互未验收。PC/移动真实联调、生产压测/推荐效果评估和生产部署未执行。探索数据库过滤可能访问多于召回LIMIT的行；未将候选返回上限当作扫描成本保证。
- 测试使用5432的postgres库随机schema及临时astral_audit，结束后确认无测试连接/所属schema并撤回权限、删除临时角色；Redis DB15测试前后为空。预览数据库/Redis DB7保留，未操作其他项目55432实例。详细结果与日志索引见taste-verification.json。

## 后续修订：字典空态转圈与咪咕、汽水平台（2026-12-08）

基线仍为 `6e22ac067a2e7a7dd32c61dc93d6514f3c88834c` 及本工作区已有修改，仅改 Astral。客户端现有注册表使用 `migu`；汽水新增编码约定为 `qs`，未修改客户端或音源包。

- 字典数据未选择类型时，`useAdminLoader` 初始 loading 为 true，原 invalidate 只递增请求代际，既没有请求结算，也不再允许旧请求执行 finalizer，因此加载状态无法结束。公开 invalidate 现在同时恢复空闲并清除旧错误；底层任务的卸载清理、过期响应隔离和写任务锁保持原语义。已核对字典切换、用户角色弹窗和消息模板预览的调用入口。
- 新回归先在真实字典页/React StrictMode 复现未选择时仍显示加载层（`dict-loading-red.log`），修复后通过。另两项真实 Hook 生命周期测试覆盖进行中失效、迟到成功/失败、重试和旧请求不能结束新请求。页面 Select 的合成 DOM 交互夹具曾超时，未作产品失败或浏览器通过的依据；相关状态转换改由真实 Hook 组件验证，真实页面保留初始空态回归。
- 新增迁移 `V20261208005`，只补 `qt_rec_platform` 中缺失的 `migu/咪咕音乐` 和 `qs/汽水音乐`，保留已有ID、标签、排序及停用设置，主键预留高于现有数据和已租用号段。未修改历史迁移，运行时继续查询启用字典，无平台白名单。
- 本次真实 PostgreSQL 回归4项：空库迁移、004升级补齐/序列高水位、已有项保留，以及动态平台在上报/每日推荐/FM/管理端启停生效。全部零失败/错误/跳过。隔离schema与临时astral_audit角色已清理，预览数据保留。
- 相关前端回归33项通过；改动TS源码ESLint、TS/CJS格式检查、全前端tsc、生产构建和改动Java的Spotless通过。一次将CJS测试传入仅配置src的ESLint命令产生环境/import告警，未改规则，按仓库lint范围检查源码，CJS由Node实际执行。Next构建仍有既有 `/_next/static` Cache-Control 提示，未宣称零警告。后端强制重打包成功，打包阶段skipTests不计为测试证据，回归结果来自独立test命令。
- 本地后端PID24456/27000、前端PID21420/3000，成功迁移到20261208005，JAR内plugin及新增SQL与源码一致。真实加密登录/会话/登出、字典类型/分页、两个新增平台的三口味预览等27项HTTP检查及字典页25个静态资源通过；平台接口返回qq/wyy/kg/kw/bili/bd/migu/qs，服务保留运行。
- 本轮未执行浏览器视觉/Select交互验收，未改变初始管理员改密要求。PC/移动端真实联调、音源播放解析和生产部署未执行。完整命令、输入指纹、测试报告及服务信息见 `.verification/qt-recommend-local/dict-verification.json`、`dict-inputs.json`、`dict-local-http.json`、`dict-*.log` 和 `services.json`。
