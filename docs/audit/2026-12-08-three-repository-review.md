# 2026-12-08 三仓近期改动审阅与修复

本轮任务：审阅 qt-pc、qt-uniappx、Astral 最近提交与当前工作区代码，修复已确认的问题。保留任务开始前的工作区改动；本轮不提交、推送或部署。此前的特征补传修复见 [补传记录](2026-12-08-recommendation-feature-recovery.md)，其测试数字不并入本轮。

## 输入与规范

| 仓库 | 固定审阅基线 | 审阅时 HEAD |
| --- | --- | --- |
| Astral | `6e22ac067a2e7a7dd32c61dc93d6514f3c88834c` | `6cf0862edf3934a4c0f0148bc7c783022147e8a0` |
| qt-pc | `ec600b4b16be946fff77738c6331a42cfe48ad6b` | `797efa38fa5a510b7d7753c23d2c09cfaea03756` |
| qt-uniappx | `190acf95b024c55904f56afe790843beca1766fc` | `4fe096a82d574d8ac40ca233b41706bcab689779` |

每仓范围为 `git diff <base>...HEAD`、`git diff HEAD` 和 `git ls-files --others --exclude-standard` 的源码；包含此前未提交的音频、曲风和推荐工作。最近提交分别涉及 94、114、117 个文件，工作区还有新增实现。本记录是重点调用链审阅与回归结果，不宣称所有差异均已逐行证明无缺陷。

需求依据为用户当前会话的冻结契约与 [推荐 v2 协议](../QT_RECOMMENDATION_V2.md)。规范依据为 Astral 的 [编码规范 §11](../CODING_GUIDE.md#11-2026-11-全项目修复后的强制规则)、[验证规范](../VERIFICATION_GUIDE.md)、[UI 规范](../UI_GUIDE.md)，PC 的 `DESIGN.md` / `docs/UI-COMPONENTS.md`，移动端的 `AGENTS.md` 与组件库规范。Standards 与 Spec 独立审阅，Fowler smell 仅作启发，不作为自动违规。

## Standards

独立规范审阅没有新增可确认违规或需要据此重构的 smell；该结论不重复计入主线程已复现的下列问题。规范审阅重点包括 Astral 存储/授权/迁移、PC 字体/外观生命周期、移动端播放器/字体。

主线程按编码规范 §11.4 修复：

1. **规则编辑器的过期写响应与重复提交。** 保存/重算期间切换页签再回来，旧响应会调用父组件刷新，覆盖新编辑器的草稿；同一事件循环内重复提交会发两次请求。现采用可取消请求和同步互斥引用，在切换版本、权限、卸载时失效旧请求，只有当前请求可以更新界面。失败保留草稿并允许重试；加载失败不继续显示加载状态。取消仅阻止客户端旧响应副作用，不声称撤销已经提交的服务端事务。测试覆盖保存、重算、快速双提交、失败重试。
2. **搜索下拉框的表单生命周期不一致。** native/compound 适配层在表单重置后可能显示旧选项、提交另一选项；异步选项抵达或移除后，native 选择与显示也可能不一致。已基于真实原生选中项同步显示，取消重置时保持原状态，卸载时清理监听和定时器。Chrome 又复现了重置事件的微任务先于原生默认动作运行，因此改到下一任务同步，浏览器回归覆盖实际点击 reset 后的显示与 FormData。

没有为修复生命周期问题整体重写 UI，也未调整静态扫描门槛。

## Spec — Astral

**可靠特征被弱证据覆盖。** 原 BPM/人声/语言选择仅按来源优先级与新旧排序；新的低置信度 BPM 可能先胜出，再被最低门槛过滤，导致另一份可靠 BPM 被丢弃、速度变为未知。现先过滤未过 BPM 门槛的报告，再按 `来源权重 × score`、来源权重、采样时间选取；人声/语言排除未知后使用同一排序。半拍/双拍不做数值平均。

新增 `V20261208006__qt_recommendation_signal_confidence.sql`，仅增加已存在的规则版本，将存量歌曲纳入既有分批重算；不改用户规则参数，不改播放历史，不重写历史迁移。新库无 active 行时保持原初始化语义。协议同步说明此排序。

迁移回归中另有两项测试把“从当前测试版本到最新版本”固定断言为一条迁移，新增迁移后会误报。现在明确将音源迁移测试的 target 固定为 `20261208005`；仍保留全部字典、ID、序列高水位与幂等断言，新版本另有专用测试和完整空库迁移测试。

## Spec — 客户端曲风证据

复现了弱 DSP 候选被无条件作为首选保留的问题：原筛选的首项可以绕过最低门槛，缺乏证据时仍产出 `pop` 等标签。现所有候选都必须过各自现有门槛，允许返回空候选和 0 曲风置信度，同时保留有效声学、采样信息及可用 BPM；上传为 `style: { source: null, candidates: [] }`，与 Astral 的特征补传契约一致。不会用默认标签消除“未知”。

`Background music` / `Lullaby` 是场景线索，不能证明整首无演唱，现仅保留为原始模型标签；`Ambient music` 也不再贡献纯音乐人声属性。明确人声或器乐证据仍按既有门槛处理。

移动端将“明确为空的 candidates”与旧缓存中“未提供 candidates”区分，TSV 存储与恢复保留 `[]` 和 0 置信度。无曲风证据的记录不进入曲风快照、不触发 Auto-EQ；徽章显示可用 BPM 或“待识别”，均衡器说明保留现有音效。补传另用完整缓存键索引，不能因为画像过滤未知曲风而漏掉有效声学报告。此处仅改业务分支与文案，未重排界面。

移动端 `tools/check-song-style.mjs` 新增 STYLE-07，覆盖弱证据、上传、缓存往返、曲风快照、Auto-EQ 和场景标签。先复现首项误报，再通过全部 7 组；证据为 `review-mobile-style-red.log` / `review-mobile-style-final.log`。`tools/check-uvue.mjs` 扫描 224 个文件、0 错误（扫描范围包含已有临时目录中的副本），不能代替原生编译或设备验收。

## Spec — qt-pc 推荐与账号生命周期

1. **App 推荐权限与管理员身份混用。** 新增共享 `src/lib/recommend-permissions.ts`，从已登录会话和既有权限解析器分别判定 `user:qt:recommend:read/write`；推荐来源控件、日推、FM 统一使用读取权限，上报与偏好使用写入权限。普通授权用户可以使用服务端推荐，仅有后台管理权限不会被当作 App 授权；与音乐助手的管理员限制保持各自业务含义。
2. **换号后旧 FM 请求可以接管队列。** FM 订阅登录会话、账号和读权限变更，停止当前会话并使异步响应失效；测试分别挂起首批和补批请求，换号后释放旧响应，确认不替换、不追加当前队列。
3. **FM 补批传输失败生成新请求 ID。** 同一待重试请求保留 ID 及完整参数，避免响应丢失后产生第二批推荐；成功接收、停止或改变口味后失效旧请求，口味 A→B→A 也生成新 ID。测试同时验证调用方后续 count 变化时仍重放原请求参数，成功后下一批再取新参数。
4. **音源签到复用旧账号的在途请求。** `src/lib/source-checkin.ts` 的合并范围加入授权版本、音源策略、开关版本和日期；换号触发新请求，旧响应不能覆盖新账号状态。同一上下文的并发请求仍合并，失败退避和手动重试保留。
5. **空曲风候选进入本地画像与歌单。** `hasIdentifiedSongStyle` 区分自动来源的显式空数组与旧版缺字段，统一供徽章、Auto-EQ 和日推画像使用。SQLite 曲风歌单的列表与计数同时过滤显式空候选，`list_all_track_styles` 仍返回完整缓存供声学补传；手动/服务端标签保留本地使用语义。Rust 回归验证空数组、带空白的空数组、旧缓存、有效候选及两类本地标签，确认列表/计数一致且补传可见性不丢失。

聚焦回归文件为 `tests/server-recommend.test.tsx`、`tests/song-style.test.ts`、`tests/source-checkin.test.ts` 和 `src-tauri/src/db/store/styles.rs` 的测试模块。首次完整运行新增测试有 6 项夹具错误（旧函数名称、把标签数组误当权重字典），修正测试调用与预期后全部通过；不把这些记为产品 RED。

最终完整检查还暴露 `tests/appearance-font.test.tsx` 的时序依赖：字体偏好先乐观更新，持久化未结束时“移除字体”仍禁用，测试过早点击会被忽略。现用可控保存 Promise 验证保存中禁用、完成后启用，再执行移除并验证状态与持久化；没有延长超时或删掉断言。该项是测试稳定性修复，不计为字体产品缺陷。

PC 最终 `npm run check` 单次完整通过：配置一致性、TypeScript、字号/动效令牌、ESLint（`--max-warnings 0`）、Vitest **249 文件 / 2544 项 / 0 失败**；日志 `qt-pc/_tmp/spec-review-20261209/check-full-final.log`。原生检查使用公开配置和隔离目录：音频 314 项通过、5 项忽略；数据库曲风/队列 2 项通过；声学/标签分析 5 项通过。三个过滤范围无重叠，合计 321 项通过、5 项忽略，不代表全部 Rust 用例或模型实际推理已验收。日志为同目录 `native-audio.log`、`native-styles-final.log`、`native-analysis-final.log`；原生链接器有一条库创建信息 warning，未声称零 warning。

```powershell
# qt-pc；Node 25.9.0，当前源码工作区
npm run check
node scripts/check-native.mjs test --offline --lib audio::
node scripts/check-native.mjs test --offline --lib db::store::styles::tests
node scripts/check-native.mjs test --offline --lib style_analysis::
```

## Spec — qt-uniappx 推荐与播放

1. **普通授权用户被管理员门禁错误拒绝。** 读取入口依据 `user:qt:recommend:read`，上报和偏好写入依据 `user:qt:recommend:write`；支持既有权限通配符，后台 `admin:*` 权限不能代替 App 权限。服务端仍是最终授权方，不扩大其它管理员功能。
2. **FM 传输重试生成新批次。** 补歌请求现在按账号、口味、音源、数量和排除项保存待重试 ID；同参数重试使用相同 ID，接受结果、停止、重建会话或改变参数后换 ID，口味 A→B→A 也会失效旧请求。
3. **播放归因被普通播放入口覆盖。** 日推点播将归因作为播放调用参数传入，手动点歌清除旧推荐归因，FM 内前后切歌保持 FM 请求上下文，避免把普通点播记录到上一份推荐名下。
4. **本地队列写失败丢失合格播放。** 失败事件保留在按账号隔离的内存待重试列表中，后续播放/结算/flush 重试使用原事件 ID；成功落盘后再标记资格。存储持续不可用时不能保证进程退出后的持久性，不将内存兜底称为已落盘。
5. **声学补传与画像过滤互相影响。** `recoverCachedFeatureReports` 改用完整缓存索引；新增真实 `song-style.ts` TSV 持久化→恢复→资格查询→补传测试，确认 `candidates: []` 不影响合格报告恢复，也不伪造播放事件。

主要实现文件为移动端 `services/server-recommend.ts`、`stores/radio.ts`、`stores/player.ts`、`pages/daily-recommend/index.uvue`，以及上一节的曲风模块；聚焦测试为 `tools/check-server-recommend.mjs`、`tools/check-playback-intents.mjs`。

聚焦验证：服务端推荐 14 组、播放意图/签名 23 项通过；账号 FM 检查通过，本地 FM 14 组、播放存档恢复 9 组通过。日志位于 `qt-uniappx/.tmp/spec-review-20261209/{server-recommend-final,playback-intents-final,radio-restore}.log`。完整检查首次在 `check-source-collection.mjs` 的 VM 夹具中因缺少 `uni.$emit` 失败；这是夹具未接入已有偏好事件，并非产品 RED。补齐事件替身并新增成功落盘才通知、失败/取消/账号失效不通知的断言后，该检查通过，原有 30 个匹配用例与跨 PC 字节一致性校验全部保留。

完整检查还发现音源管理测试未同步平台字典新契约：完整策略快照已有 `known` 字段，初见平台应默认启用，签到事件已加入页面监听。更新 `check-source-platform-management.mjs` 的精确预期，同时补充用户已关闭的平台在刷新后仍关闭、已保存聚合选择保留、签到监听卸载清理的断言；没有删除完整策略或监听断言。该检查与其调用的 28 组公共排序组件用例通过，日志为 `source-platform-final.log`。

`check-playback-source.mjs` 也存在导入接线未同步：补齐真实平台目录协调调用的测试边界，并在暂停替换音源场景直接加载产品归因函数，验证 FM 上下文不丢失；33 项播放来源回归通过，日志 `playback-source-final.log`。空 catch 的说明补为规范要求的 `// 静默：...` 格式，没有改变拒绝隔离区数据保留行为。

修复上述夹具后，使用 Node 25.9.0 单次执行完整 `npm run check`，从 `check:uvue` 到 `check:recognition` 全部完成，退出码 0，最终日志 `qt-uniappx/.tmp/spec-review-20261209/check-full-verified.log`。不把聚焦运行、分段运行和最终完整运行的数字相加。npm 对本机既有镜像配置键发出兼容性 warning，未修改全局 npm 配置，也未称整条日志无 warning。该结果包含原生桥接源码契约检查，不等同于 Android/iOS/Harmony 编译或设备播放测试。

## Astral 验证

完整日志位于本机 `.verification/qt-recommend-local/review-*`。Java 为 Temurin 25.0.4.1 / Maven 3.9.6，PostgreSQL 17.7、Redis 8.10.3。管理端实际执行环境为 Node 25.9.0，jsdom 来自 `qt-pc/node_modules/jsdom`，浏览器夹具使用本地 esbuild 与 Playwright Core、Chrome 158.0.8127.108。

| 检查 | 结果 | 证据 |
| --- | --- | --- |
| FeatureAnalysis 缺陷复现 | 7 项中 2 项失败，属于产品 RED | `review-signal-red.log` |
| Select 缺陷复现 | 3 项失败，属于产品 RED | `review-select-red.log` |
| RulesEditor 缺陷复现 | 3 项失败，属于产品 RED | `review-rules-red.log` |
| Chrome 原生 reset 时序复现 | 失败；显示与提交值分离 | `review-select-browser-reset-red.log` |
| Java 推荐/鉴权/真实 HTTP/迁移 | 最终 44 项，失败/错误/跳过均 0 | `review-backend-tests.log` + `review-migrations-final.log`；最终 XML 快照在 `review-surefire/` |
| 管理端完整 Node 测试 | 278 项，失败/取消/跳过均 0 | `review-front-tests-verified.log` |
| Chrome 交互 | 11 组通过：搜索、空结果、键盘/IME、多选、树、原生 form、reset、异步选项、弹窗滚轮、字典页面、窄屏 | `review-select-browser-verified.log` 与截图 |
| 管理端生产构建 | PASS：50 页面生成；临时输出目录，不修改持久构建配置 | `review-front-build-verified.log`、`review-build-artifacts.json` |
| 管理端类型 / ESLint / 变更文件 Prettier | PASS | `review-front-types-verified.log`、`review-front-lint-verified.log`、`review-front-format-verified.log` |
| Java Spotless | PASS | `review-migrations-final.log` |
| SQL 夹具安全回归 | 2 项通过 | `review-sql-fixture-safety.log` |
| Checkstyle aggregate | 命令成功，0 error、781 warning；不是零告警 | `review-checkstyle.log`、`target/checkstyle-result.xml` |

44 项是 7 个测试类的去重数量：`QtGlobalExceptionHandlerTest` 1、`FeatureAnalysisTest` 7、`RecommendationPostgresTest` 14、`AdminHttpAcceptanceTest` 1、`RecommendationBearerFilterTest` 1、`AuthInterceptorZoneTest` 10、`FreshDatabaseMigrationTest` 10。初次迁移运行有两项错误预期，最终修复后重跑 10 项，不把重复执行相加。未声称跑过整个 Java reactor 的全部业务测试或 SpotBugs。Checkstyle 推荐相关的 8 条为分支复杂度、布尔复杂度与声明顺序提示，需按后续重构范围处理；不是本轮功能失败，也未宣称已消除整个仓库历史告警。

真实 HTTP 测试启动完整 `AstralApplication.main`，验证认证账号上报、回执对账、推荐/FM、参数拒绝、跨账号隔离与同会话撤权。临时端口 9571、PID 18992、运行目录 `astral-server/target/http-acceptance-3770534900940818506`；退出后已复查，无进程和监听残留。

Chrome 夹具从当前 TSX 打包真实组件，API 数据在请求边界固定，验证的是组件和字典页交互；不冒充连接真实后台的完整登录浏览器验收。类型与 lint 使用实际源码。生产构建只临时覆盖 `distDir` 为 `.next-review-20261208`，结束后原样恢复 `next.config.js`、`tsconfig.json`、`next-env.d.ts`。

主要执行命令（在对应仓库目录执行，实际工具绝对路径及输出见日志）：

```powershell
# Astral：真实服务/数据库回归
mvn -B -pl astral-server -am '-Dtest=AdminHttpAcceptanceTest#recommendationIngestionAndDailyFmUseAuthenticatedAccountsAndSharedCatalog,RecommendationPostgresTest,FeatureAnalysisTest,FreshDatabaseMigrationTest,RecommendationBearerFilterTest,AuthInterceptorZoneTest,QtGlobalExceptionHandlerTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Daudit.postgres.port=55432' '-Daudit.postgres.database=astral_review_20261208' '-Daudit.postgres.user=astral_review_20261208' '-Daudit.redis.port=39688' test spotless:check
# 修正迁移测试目标后，只重跑发生变化的迁移测试及格式检查
mvn -B -pl astral-server -am '-Dtest=FreshDatabaseMigrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Daudit.postgres.port=55432' '-Daudit.postgres.database=astral_review_20261208' '-Daudit.postgres.user=astral_review_20261208' spotless:apply test spotless:check
mvn -B checkstyle:checkstyle-aggregate
python -m unittest discover -s scripts -p test_sql_fixture_safety.py

# astral-front；Node = D:\nodejs\node.exe v25.9.0
$env:FRONT_TEST_JSDOM_PATH='F:\qtMusic\qt-pc\node_modules\jsdom'
$testFiles=@(rg --files tests -g '*.test.cjs')
node --test --test-concurrency=1 @testFiles
node node_modules/typescript/bin/tsc --noEmit
node node_modules/eslint/bin/eslint.js src
# 针对本轮修改的 TSX/API/测试文件执行 prettier --check
node node_modules/next/dist/bin/next build

$env:FRONT_TEST_ESBUILD_PATH='F:\qtMusic\qt-pc\node_modules\esbuild'
$env:FRONT_TEST_PLAYWRIGHT_PATH='F:\qtMusic\local\pw\node_modules\playwright-core'
$env:FRONT_TEST_BROWSER_PATH='C:\Program Files\Google\Chrome\Application\chrome.exe'
node tests/select-search.browser.cjs
```

## 环境与清理边界

- Node 24.22.3 在本机对已有和全新输出路径均报 EPERM，独立文件写探针也失败。没有将它计为产品 RED；构建改用已可正常写入的 Node 25.9.0 并通过。本次不宣称 Node 24 LTS 构建已经验证。
- 首次前端测试缺 jsdom 与 PostgreSQL 本地初始化权限错误均为夹具/环境失败，不计产品 RED。没有降低断言来绕开环境。
- 测试只使用新建的专用数据库/角色 `astral_review_20261208`，以及独占 Redis 39688 的 DB15。数据库和角色已删除；Redis 无持久化实例已正常关闭。既有 55432 PostgreSQL 服务、其它数据库与用户正在运行的 PC 开发服务保留。原 Astral 27000/3000 端口未重新留驻。
- 三个 PG 夹具增加可选 `audit.postgres.database` / `audit.postgres.user`，保留原默认值；数据库标识符受白名单约束。其它夹具不能因此假定也支持这两个属性，详见验证规范。
- 临时 Next 输出 `.next-review-20261208` 的递归删除被自动审批拒绝，仅返回 `blocked by policy`，无更多原因。没有改用其它工具绕过，目录保留；仅在本地 `.git/info/exclude` 排除该目录，防止误纳入提交。构建配置与类型配置已还原，产物哈希记录已保存。
- 本轮未部署，未用生产用户数据试跑，未取得 Android/iOS/Harmony 设备或桌面安装包验收结论。

## 最终证据固定

三仓最终源码、测试、构建配置、审阅基线、HEAD 与工作区状态，以及本轮通过日志的 SHA-256 固定于本机 `.verification/qt-recommend-local/review-three-repository-manifest.json`。范围按近期提交差异、当前已跟踪差异与未跟踪源码取并集；删除路径记录为 missing，不把工作区此前已有代码全部归为本轮新增。审阅文档也纳入指纹，manifest 自身不递归纳入。

三仓按各自现有 Git 换行配置执行 `git diff --check HEAD` 均退出 0。一次临时设置 `core.autocrlf=false` 的检查将现有 CRLF 的 CR 误报为行尾空白；该输出保留作命令配置失败记录，恢复仓库正常配置后的结果才作为最终检查，不改动文件换行来迎合临时配置。未跟踪源码另作尾部空格/制表符检查。

Astral 先前保存的 6 个核心实现输入指纹与收口时一致，故沿用上述已完成验证；最后仅补充审阅文档，不重跑服务。测试退出后再次确认 9571、39688、27000、3000 均无监听；不停止原有 PostgreSQL 和用户 PC 开发进程。所有修复仍位于工作区，未提交、推送或部署。
