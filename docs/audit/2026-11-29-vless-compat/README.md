# VLESS 订阅默认参数兼容修复

用户订阅显示 58 个节点、仅 14 个可导入，其余 VLESS 节点被笼统标为“链接参数无效或当前不支持该传输配置”。本轮已修复并更新本地后端，同一订阅现在 58/58 个节点均可解析。工作区基线为 `527bc76f32a9e8e63c22d20b85471f494e57d599`，包含既有未提交改动，没有创建提交或使用子代理。输入与产物见 [verification.json](verification.json)，原始证据哈希见 [evidence-manifest.json](evidence-manifest.json)。

## 根因与修改

44 个 VLESS 节点中，23 个使用 TCP + Reality + Vision，21 个使用 WebSocket + TLS。导出器在链接中附加了 `headerType=none`、`quicSecurity=none`、`insecure=0`、空 `pcs`，并保留当前传输未使用的空 `host/path/serviceName`。旧解析器将这些默认值或空字段误判为不支持的配置。

- `VlessProfile` 接受上述默认值，已知可选字段空值按省略处理；等价连接配置保持同一去重标识。
- `insecure` 与 `allowInsecure` 均只允许 `0/false`；非空且冲突的字段、未知或重复参数、非默认占位配置仍拒绝。
- 订阅明文、Base64、Clash 预览保留节点名称，显示具体且不包含输入凭据的错误原因。
- 手动创建、局部编辑、订阅预览与导入继续共用同一配置解析规则。没有数据库迁移或前端代码变更。

使用说明见 [定时任务指南](../../JOB_CHECKIN_GUIDE.md)。真实订阅只读下载用于诊断，URL、UUID、主机和认证值没有写入证据；[修复前](evidence/before-details.json)与[修复后](evidence/after.json)仅保留脱敏参数形状和数量。

## 验证

| 范围 | 结果 |
| --- | --- |
| 缺陷复现 | 原实现运行新回归 3 项，1 失败、1 错误，复现默认参数拒绝与名称丢失；见 [red.log](evidence/red.log) |
| 最终 package | 7 类、45 项，失败/错误/跳过均为 0；最终日志与同批 Surefire XML 逐类交叉核对，见 [package.log](evidence/package.log) |
| 本地协议 | 实际 Xray TCP、WebSocket、gRPC 往返使用附带默认/空字段的 VLESS 链接；TLS/Reality/Vision 配置通过内核校验 |
| PostgreSQL | 手动节点与订阅不同默认写法去重、凭据归档清理及既有持久化回归通过 |
| Java 格式 | 5 个相关 Java 文件 Spotless 通过，见 [check.log](evidence/check.log) |
| 最终 JAR HTTP | readiness、RSA 登录、HttpOnly Cookie、CSRF、预览、导入去重、幂等、局部更新、拒绝后原值不变、登出通过，见 [http-session.json](evidence/http-session.json) |
| 实际浏览器 | 合成链接显示“发现 2 个节点 · 可导入 1 个”；默认参数节点正常识别，`insecure=1` 显示具体证书原因并保留名称；关闭弹窗返回正确分组，见 [browser.json](evidence/browser.json) |
| 管理前端 | INHERITED：与[上一轮](../2026-11-29-proxy-recovery/verification.json)输入清单、源码、C: 副本和构建 ID 一致；沿用其 240 项、静态检查和构建结果，本轮未重跑 |

45 项为最终单批计数，未累加 RED 或历史结果。未执行全仓 Maven 测试、Checkstyle、SpotBugs、窄屏或博客检查。

## 运行与边界

后端产物 SHA-256 为 `38c2f3dc0b23deca04b6d8b16eaf3bf275092f76b729eb5c7802dacd2c50823e`，管理前端 3000、后端 27000、本地 PostgreSQL 5432 与 Redis 6379 保持运行。自动调度关闭。专用 PostgreSQL 29685 已核对 PID、可执行文件、数据目录和监听归属后正常停止，数据保留。

仅归档本轮创建的停用合成分组和节点，见 [cleanup-session.json](evidence/cleanup-session.json)。未导入或探测用户实际节点，58/58 可解析不代表全部节点健康；用户应重新“获取节点”生成预览，再按需导入和检测。早期轻听音源发布无响应反馈不在本轮完成范围。
