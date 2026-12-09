# 推荐特征缺失与双端补传修复

## 范围与基线

本次修改 Astral、qt-pc、qt-uniappx，处理“有播放记录但标签、听感均未知”的特征上报链路。代码位于工作区，未提交、未推送、未部署；客户端已有的其他未提交改动保留。此前仅服务端排查的证据见[空曲风候选排查](2026-12-08-recommendation-empty-style.md)，本记录补充后续双端修改和真实 HTTP 验证，不覆盖先前记录。

| 仓库 | HEAD（本次验证包含工作区改动） |
| --- | --- |
| Astral | `6cf0862edf3934a4c0f0148bc7c783022147e8a0` |
| qt-pc | `797efa38fa5a510b7d7753c23d2c09cfaea03756` |
| qt-uniappx | `4fe096a82d574d8ac40ca233b41706bcab689779` |

此前只读数据库检查为 32 首共享歌曲、36 条合格播放凭据、0 条特征凭据、0 条特征证据。这只能证明没有成功入库的特征，不能单凭数据库判断所有报告是未发送还是被拒绝。本次没有修改生产数据，也没有把测试库结果当作线上修复结果。

## 确认问题与最终行为

- **空曲风候选误拒绝**：`style: {source:null,candidates:[]}` 曾导致整条有效声学报告返回 `invalid automatic source`。现允许空候选没有来源，有候选仍要求合法自动来源；manual/server 等仍禁止写入共享分析。
- **声学契约不一致**：PC 清洗器的六频段字段与 acoustic-v1 不一致。已统一 `subBass/bass/lowMid/midVocal/highPresence/air`，两端同步修正质心上界精度、BPM/采样偏移范围和版本检查，不把未知版本伪装成 acoustic-v1。
- **旧缓存不能恢复**：新增认证接口 `POST /api/v1/app/recommend/features/status`，只对账本机提交的歌曲与报告身份，返回当前账号的资格和回执，不提供在线历史列表。每批最多 100 项、64 KiB、每用户每分钟 20 次；使用一次字典读取和一条参数化批量查询。
- **丢失回执与拒绝信息**：两端按账号保存成功回执、被拒原报文及原因，持久化成功后才删除待发项；校验 batchId、逐项索引和原始 ID。旧服务端对空 style 的特定拒绝只修复重试一次，其他永久拒绝隔离保留，避免无限重发。
- **账号和播放资格**：缓存补传只发送该账号已产生合格播放、且没有成功回执的特征，不伪造播放事件。PC SQLite 队列键和限额按账号隔离；移动端资格标记持久化。两端隔离账号切换后的计时、异步响应和队列，真实播放不足 30 秒仍不入队。
- **历史缓存重新分析**：已有有效声学数据可自动补传；缺失 acoustic-v1/有效采样的旧自动缓存在下次真实播放时重新分析。手动标签和服务端标签保持隔离，不用猜测填补未知值。

混合批次和纯特征批次共用既有摄取与聚合入口；特征状态接口由 Controller 和公开 Service 进入同一 Store 校验。平台继续由字典决定。客户端每轮最多对账 100 条、至少间隔两分钟轮转，接口未部署时不阻塞正常播放上报。完整报文和清理语义见[推荐协议](../QT_RECOMMENDATION_V2.md#特征补传与旧缓存恢复)。

## 验证结果

运行环境：JDK Temurin 25.0.4.1、Maven 3.9.6、Node 25.9.0；依赖来自工作区现有安装。本次没有重新安装依赖，也不声明已验证 Node 24 或移动端原生打包环境。

| 范围 | 最终结果 | 证据 |
| --- | --- | --- |
| Astral 聚焦 reactor 编译、代码生成、Spotless | PASS | `recovery-http-tests.log` |
| Astral 测试 | 30 项通过，0 失败/错误/跳过 | FeatureAnalysisTest 5、RecommendationPostgresTest 13、AdminHttpAcceptanceTest 指定场景 1、RecommendationBearerFilterTest 1、AuthInterceptorZoneTest 10 |
| PC TypeScript / 修改文件 ESLint | PASS | `recommend-pc-types.log`、`recommend-pc-lint.log` |
| PC 前端行为回归 | 23 项通过 | `recommend-pc-tests.log` |
| PC 原生播放/SQLite 回归 | 3 项通过 | `recommend-listening-tests.log`、`recommend-native-tests.log` |
| PC 配置同步检查 / Vite 生产构建 | PASS | `recommend-pc-build.log`；构建前配置检查退出码 0 |
| 移动端推荐 / 曲风脚本 | 11 + 6 组通过 | `recommend-mobile-tests.log` |
| 三仓库 diff 与文档链接 | PASS | `recovery-verification.json` |

最终后端命令（Astral 根目录，JAVA_HOME 指向上述 JDK）：

```powershell
mvn -B -pl astral-server -am '-Dtest=AdminHttpAcceptanceTest#recommendationIngestionAndDailyFmUseAuthenticatedAccountsAndSharedCatalog,RecommendationPostgresTest,FeatureAnalysisTest,RecommendationBearerFilterTest,AuthInterceptorZoneTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Daudit.postgres.port=55432' '-Daudit.redis.port=39687' test spotless:check
```

PC 命令（qt-pc 根目录）：

```text
node node_modules/typescript/bin/tsc --noEmit
node node_modules/eslint/bin/eslint.js src/lib/recommend-upload-recovery.ts src/lib/server-recommend.ts src/lib/song-style.ts src/stores/song-style.ts src/hooks/useSongStyleCoordinator.ts src/services/ipc.ts tests/server-recommend.test.tsx tests/song-style.test.ts
node node_modules/vitest/vitest.mjs run tests/server-recommend.test.tsx tests/song-style.test.ts
node scripts/sync-config.mjs --check
node node_modules/vite/bin/vite.js build
node scripts/check-native.mjs test --lib audio::listening:: -- --test-threads=1
node scripts/check-native.mjs test --lib db::store::styles::tests -- --test-threads=1
```

移动端命令（qt-uniappx 根目录）：

```text
node --disable-warning=ExperimentalWarning tools/check-server-recommend.mjs
node --disable-warning=ExperimentalWarning tools/check-song-style.mjs
```

真实 HTTP 场景启动了 `AstralApplication.main` 子 JVM，验证 readiness、登录、未认证拒绝、同会话撤权、合格播放、特征补传和管理端分析结果；声学报告使能量不再为 unknown、速度为 mid，补传不增加播放次数。PG 回归另覆盖账号隔离、歌曲分 P 身份、平台停用、重复报告和批量边界。

客户端回归覆盖低于 30 秒、暂停和账号切换、重启后的补传、丢失/非法回执、持久化失败、拒绝保留和一次性修复重试。PC Rust 用真实 SQLite；前端及移动端脚本执行实际业务函数，以原生和网络边界替身提供输入，不能替代客户端实机端到端验收。Rust 有一条 MSVC linker 库创建信息告警，未声明零告警。

只统计上述最终日志和对应五个 Surefire XML，不混计更早轮次或目录中无关 XML。日志快照、各仓库状态、相关源码/构建输入 SHA-256 和命令结果保存在本地 `.verification/qt-recommend-local/recovery-verification.json`；本次客户端日志也复制到该目录。此目录是本机证据，不是部署产物。

## 环境与清理

- 单独初始化 PostgreSQL 的尝试遇到本机 NTFS 权限错误，没有启动该新实例；属于夹具准备失败，不是产品失败。随后使用已有 loopback PostgreSQL 17.7 的 55432 端口，仅创建临时 `astral_audit` 角色和测试拥有的随机 schema；未清空共享数据库。该实例不是本次独占的 PG 服务。
- Redis 8.10.3 为本次专用进程，端口 39687、DB 15、禁用持久化。最初 MSYS Windows 绝对路径解析失败，改为专用工作目录内的相对配置路径后启动成功。
- HTTP 子进程 PID 15404，地址 `http://127.0.0.1:5726`，schema `http_acceptance_03f1d43a4d2f498b97a731f06d9276b1`；运行目录为 `astral-server/target/http-acceptance-16096413201115915234`。
- 测试后 HTTP 进程已退出、专用 Redis PID 11516 已正常关闭、临时数据库角色已撤权删除。未关闭原有共享 PG。27000、3000、39687 均无监听。归属和停止记录见本地 `recovery-services-stopped.json`，日志保留。

## 交付边界

没有执行全项目全量测试、Checkstyle/SpotBugs 全量扫描、浏览器验收、PC 安装包发布、HBuilderX/Android/iOS 构建或实机播放验证，也没有部署到生产。

生效顺序为先部署 Astral，再发布两个客户端。合格歌曲已有的有效缓存会自动补传；没有原始特征的歌曲需要后续真实播放重新采样。不能恢复已经彻底丢失的采样，也不会从歌名臆造曲风。本次保留现有 mood=unknown 策略；未识别的曲风仍为空，有有效声学/BPM 的歌曲可计算能量、速度等听感。
