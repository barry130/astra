# CNB SQL 标识符与测试凭据告警修复

## 基线与告警

- 基线：`967235c5ae04b95fd10891f1b366e444d555a388`，修复前工作区干净。
- 用户截图指向 `JobTriggerPlannerTest`、`CheckinCoverageReplayPostgresTest` 的 schema 清理，以及旧提交 `2a944131` 中的 `AdminHttpAcceptanceTest` 测试密码。
- 前两处 schema 名由固定前缀和 UUID 生成，未发现用户可控输入链。本次补齐执行边界的白名单，避免测试辅助方法后续接收任意标识符。
- 密码截图关联旧版本；基线的普通测试用户已使用随机密码，但管理员仍通过字符数组拼装默认密码。本次移除这类规避扫描的写法。
- CNB 截图显示 154 条告警，当前未登录 CNB 安全详情页，未获得完整告警清单，也未执行远端复扫。以下数字是本次源码检查与回归结果，不是 CNB 已关闭告警数量。

## 修复范围

1. 29 个测试文件中的 59 处 schema 创建/清理统一在执行前调用 `com.astral.common.util.SqlIdentifiers.requireSafe`。
2. 6 处动态表名查询/建表调用相同校验器。校验器仅接受单个 ASCII 标识符，长度为 1–63，拒绝分号、注释、空白、引号、点分限定名和控制字符。值仍使用 JDBC 参数绑定；`String.format` 仅用于组装已验证的标识符。
3. HTTP 验收在隔离 schema 完成真实 Flyway 迁移后，将当次随机管理员密码的 BCrypt 摘要通过参数化 UPDATE 写入，再执行真实 RSA 加密登录、Cookie/CSRF 和权限验收。普通测试账号、改密及 MOCK 短信密钥也使用当次随机值。
4. 新增 `SqlIdentifiersTest`、`SqlIdentifiersPostgresTest` 和 `scripts/test_sql_fixture_safety.py`。源码检查只覆盖明确列出的模式，不替代数据流分析、真实 PG 或完整 SAST。
5. 保留历史 Flyway 校验和、生产认证逻辑和扫描配置。没有排除测试目录、忽略 CNB 风险或通过拆分字符串隐藏凭据。

## 同类入口审阅

| 位置 | 输入来源与处置 |
| --- | --- |
| `JobRetentionLedgerService` | 表名来自私有方法的固定字符串或 Ledger 枚举分支；ID 为绑定参数。未发现请求字符串直接进入标识符。 |
| `CheckinRetentionParticipant` | 账本到表名使用固定 switch；ID、引用及过期时间绑定。 |
| `JobOperationsService`、`JobDefinitionService`、`JobExecutionAdminService` | 动态 WHERE/SET 来自固定列名，用户筛选值和更新值进入参数数组，分页绑定。 |
| `HostJobNotificationBridge` | enabled 查询的表名只有固定短信供应商、邮件账号两个调用点。 |
| `CheckinBrowserCredentials` | epoch 列名仅来自 reconciliation 布尔值选择的两个常量。 |
| `SequenceSegmentMapper.selectMaxId` | 唯一调用方 `SequencePlugin.alignHighWatermark` 在查询前对白名单标识符校验，来源是内部 schema 元数据。 |
| `SysMenuPatchTest`、`UserRoleNotificationTest` | 夹具转换 MyBatis 参数占位符为 JDBC `?` 并独立传值，未将参数值拼入 SQL。 |
| 固定协议响应、假 Token 与脱敏测试字符串 | 用于确定性负例/断言，无真实账户凭据；未因扫描可能误报而删除或改变这些用例。 |

本表是已追踪调用链的说明，不表示已证明全项目没有其他安全问题。

## 验证与证据

实际命令、输入 SHA-256、RED/GREEN 测试数量、静态检查与停止服务结果见 [verification.json](verification.json)。日志和去除环境属性的 Surefire 报告保存在 `evidence/`。

- 在基线 215 个 Java 测试源码上运行新增的源码约束检查，得到 59 处 schema 与 6 处表名失败；修复后同一检查通过。
- Java 回归显式传入隔离 PG、Redis 和 Chrome 路径。缺配置导致的条件跳过不得计作通过。
- 33 个 Java 测试类共 416 项通过，0 失败、0 错误、0 跳过，其中包括 13 项真实 HTTP 验收。最终审阅将 PG 负例中的第二条 SQL 改为无害 `SELECT 1`，防止校验器未来退化时影响夹具以外的 schema；该类单独重跑通过，其他输入哈希未变，重复结果不累加。
- 6 项 Python 脚本回归通过，全 reactor Spotless 通过。Checkstyle 首次因 512 MiB 堆在既有 `UploadOperationService` 解析阶段耗尽内存，增加至 4 GiB 后完成：785 warning、0 error；本轮未改变该工具配置范围内的生产 Java 文件，不把完成检查表述为零告警。
- 本次仅修改测试及验证文档，无生产 Java、前端、Docker 或依赖变更；前端检查、生产镜像和第三方网站任务不在本次运行范围。
- 本地人工预览服务保持停止；测试专用 PG/Redis 在回归后停止，数据和诊断日志保留。
