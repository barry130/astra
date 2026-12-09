# 空曲风候选与听感缺失排查（2026-12-08）

## 范围与证据

- 基线：`6cf0862edf3934a4c0f0148bc7c783022147e8a0`；本次修复位于 Astral 工作区，未提交、未部署。
- DBX 只读检查腾讯云 Astral 数据库：32 首共享歌曲、36 条合格播放凭据、0 条特征凭据、0 条 `qt_rec_evidence`。32 首歌曲均已执行规则 v2，结果为 `evidenceCount=0`、`labels={}`、`acoustic=null`、`bpm=null`、`energy=unknown`、`tempo_band=unknown`。
- 这证明查询时没有成功入库的特征，不能凭数据库区分客户端未发送和报告被拒绝，也不能认定下述缺陷解释了全部歌曲。没有修改云端数据或启动此前关闭的本地服务。

## 确认缺陷与修复

- 双端 `sanitizeFeatureReport` 在候选为空时生成 `style: {source:null,candidates:[]}`，其他声学/BPM字段可以有效。服务端却只要收到 style 对象就强制要求 source，导致整条特征报告返回 `rejected/invalid_item`，消息为 `invalid automatic source`。
- 修正 `RecommendContract.validate(Feature, ...)`：仅候选非空时要求 source；空候选允许 null/省略来源，仍拒绝 manual、server、text_hint、空串及未知来源。有候选时仍保留来源必填、标签白名单、置信度及禁止硬猜约束。
- 混合批次和纯 featureReports 补传共用 `ListeningIngestionService` 的同一校验入口；有效特征入库后现有逻辑立即聚合，无需修改定时任务、数据库或分析算法。
- 更新[联调协议](../QT_RECOMMENDATION_V2.md)明确空候选语义。双端源码只读核对，未修改客户端。
- 客户端还需核对逐项拒绝的保留与补传：当前代码把多数 rejected 项从队列移除；PC 命中已有曲风缓存时直接返回，没有在该分支补入待发队列。这些是需客户端负责人核实的恢复路径，不作为本次云端零证据的已证实原因。

## 验证

JDK Temurin 25.0.4.1、Maven 3.9.6；命令在 Astral 根目录执行。

1. 修复前执行 `mvn -B -pl astral-plugin -am -Dtest=FeatureAnalysisTest -Dsurefire.failIfNoSpecifiedTests=false test`：5 项中 1 项因 `invalid automatic source` 报错、0 跳过，命中产品缺陷，日志 `.verification/qt-recommend-local/empty-style-red.log`。
2. 修复后执行 `mvn -B -pl astral-plugin -am -Dtest=FeatureAnalysisTest,QtGlobalExceptionHandlerTest,RecommendationBearerFilterTest -Dsurefire.failIfNoSpecifiedTests=false test spotless:check`：本次实际运行 `FeatureAnalysisTest` 5 项、`QtGlobalExceptionHandlerTest` 1 项，合计 6 项通过、0 失败/错误/跳过；`RecommendationBearerFilterTest` 不在本轮所选 reactor 中，未执行，不计入结果。日志 `.verification/qt-recommend-local/empty-style-green.log`。相关模块及依赖编译、Spotless 均通过。
3. 新增回归验证 style 为 null/空对象/空候选/空来源时仍可由真实声学数据算出 moderate、mid，标签保持为空；非法来源及有标签却无来源继续拒绝。已有空证据、禁猜、频段数学及同引擎聚合回归保持通过。
4. `git diff --check` 与文档相对链接核对通过；本轮输入和日志指纹保存在 `.verification/qt-recommend-local/empty-style-verification.json`。

本轮没有执行真实 HTTP/PG 写入回归、客户端实机重传、全项目全量测试、前端构建或生产部署。修复不能还原已丢失的报告，部署后仍需客户端对已有合格收听曲目补送有效特征；mood 保持原有 unknown 策略。
