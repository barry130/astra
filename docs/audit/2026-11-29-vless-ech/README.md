# VLESS ECH 订阅兼容修复

## 问题与原因

基线 HEAD `527bc76f32a9e8e63c22d20b85471f494e57d599`，包含工作区未提交改动，无新提交。
用户的「订阅演示-20261129」订阅能成功下载，但 58 个 VLESS 节点全部提示“链接包含未支持的参数”。
读取该分组加密预览中的订阅地址后，通过现有安全下载器确认：所有节点均为 WebSocket + TLS，包含非空 `ech`，其形状为 `域名+HTTPS DNS 地址`。
此前 CF 订阅的兼容结果不适用于这批节点。

根因是共享 `VlessProfile` 参数白名单缺少 `ech`，而本地 Xray `26.11.9` 已支持 `tlsSettings.echConfigList`。
参数诊断仅记录字段名、形状和统计，不记录订阅 URL、UUID、节点主机或认证信息。

## 修复

- VLESS 手动新增、编辑、订阅导入和运行时共用解析器，支持 Base64 ECHConfigList、HTTPS / UDP DNS 地址及 `域名+DNS地址`。
- 将 ECH 完整映射到 TLS 配置，原始 `+` 与 `%2B` 等价，避免解码成空格。原有 SNI、WebSocket Host/path 和证书验证保留。
- 非空 ECH 仅限 TLS；无效地址、截断配置、none / Reality 组合均明确拒绝。空 ECH 按未配置处理；不同 ECH 连接不去重为同一节点。
- 支持范围及限制记录在[使用指南](../../JOB_CHECKIN_GUIDE.md)。Clash `ech-opts`、h2c ECH 解析器地址不在本次支持范围。

内核映射依据：[官方 TLS 文档](https://xtls.github.io/config/transports/tls.html#tlsobject)及
[固定版本 ECH 实现](https://github.com/XTLS/Xray-core/blob/v26.11.9/transport/internet/tls/ech.go)。

## 验证

本次完整结果、输入及产物 SHA-256 见 [verification.json](verification.json)。

| 层次 | 结果与范围 |
| --- | --- |
| 产品 RED | 新增 ECH 兼容用例在旧实现报未支持参数；5 项中 1 failure、1 error、0 skip |
| 聚焦回归及打包 | 最终 7 个测试类 58/58，通过且无跳过；含真实 PostgreSQL、Xray TCP/WS/gRPC、Hysteria2、ECH 及导入回归 |
| ECH 握手 | 本地监听器捕获实际 Xray ClientHello，确认 ECH 扩展及外层 SNI，内部 SNI 不出现在外层；覆盖内联配置及本地 DNS HTTPS 记录 |
| 持久化 | 订阅预览/导入、手动创建/编辑、加密保存、等价链接去重、无效编辑不改变旧配置与版本 |
| 静态及构建 | 修改文件 Spotless check 与 Maven package 成功，运行新不可变 JAR |
| 用户订阅 | 修复前 0/58；修复后解析 58/58，58 项均通过 Xray 配置检查；新服务公开 HTTP 预览也为 58/58 |
| HTTP | readiness、RSA 登录、Cookie/CSRF、代理能力、导入去重/重放、编辑失败保留、登出均通过 |
| 浏览器 | 更新后重新加载，脱敏 ECH 链接显示“发现 1 个节点 · 可导入 1 个”，确认导入可用；取消后回到用户分组 |
| 前端构建 | 本轮前端无改动；283 项源码及 staging 输入与前次构建收据一致，不将历史测试冒充本次执行 |

第一次聚焦回归有一项测试预期漏掉分享链接的 `#ECH` 名称片段，实际持久化按既有契约完整保留；已修正测试预期，失败日志单独保留，不计作产品 RED。
HTTP 诊断 Java helper 默认 HTTP/2 升级与本地 Next 代理不兼容，改为 HTTP/1.1 后通过；该问题仅属于诊断工具，不涉及产品修复。

未导入或探测用户实际节点，没有执行外部网站任务；解析和配置检查通过不等于真实节点健康。
HTTP/浏览器使用的临时禁用分组与节点已归档。专用测试 PG 已停止，预览数据库、Redis、前后端继续运行，自动调度保持关闭。

## 复现命令

本机辅助脚本在 `F:/qtMusic/local/astral-preview/`：

```powershell
python verify_vless_ech.py check final-check
python verify_vless_ech.py package final-package
node verify_vless_ech_http.cjs
python diagnose_vless.py jp-subscription-http-20261129 订阅演示-20261129 --http-preview
```

实际 Maven 参数、日志、脱敏测试报告、订阅统计、浏览器观察和输入清单保存在 [evidence](evidence/)。
打包执行了实际生成器；这些是聚焦回归，不代表全仓测试已重新执行。保留了所有其他既有改动。
