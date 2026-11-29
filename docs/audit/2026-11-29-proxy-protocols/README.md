# 代理池 SOCKS5 / VLESS 支持验收

日期：2026-11-29。基线 HEAD：`527bc76f32a9e8e63c22d20b85471f494e57d599`；本次在已有未提交变更上继续开发，没有提交或覆盖其他工作。实际输入以 [后端清单](evidence/backend-ui-inputs.json)、[前端清单](evidence/frontend-ui-inputs.json) 为准，交付前重新核对了全部哈希。

## 功能范围

- 原 HTTP / HTTPS CONNECT 保留，新增原生 SOCKS5 TCP CONNECT，可选用户名密码认证。认证各限 255 个 UTF-8 字节，拒绝认证降级。
- VLESS 分享链接解析为白名单 Xray 配置，支持 TCP/RAW、WebSocket、gRPC，以及 TLS / Reality；Vision 限 TCP + TLS/Reality，Reality 不接受 WebSocket。
- HTTP 任务、浏览器网关、账号授权和健康探测共用连接层，继续连接已核验的目标 IPv4，保留 HTTPS 证书、期限、租约校验与事务内禁网络约束。
- VLESS 配置由原有凭据保险库加密存储，列表、详情、错误不回显 UUID 或链接。编辑省略链接保留配置；切换到其他协议清除旧 VLESS 配置。活动租约期间拒绝修改连接信息。
- 前端按协议显示字段，隐藏字段不进入请求。节点切换重置敏感草稿，展示内核配置状态，支持失败后重试。
- 新增 `V20261129001__checkin_proxy_protocols.sql`，增加加密配置列与协议字典；未改历史迁移。实际运行 schema 生成并核对 [生成实体](evidence/CheckinProxyNode.java)。

使用步骤、支持参数、部署环境变量见 [任务使用指南](../../JOB_CHECKIN_GUIDE.md#代理池怎么使用)。

## 验证结果

| 层次 | 结果 | 证据与范围 |
| --- | --- | --- |
| 前端静态检查 | PASS | ESLint、Prettier、tsc，见 evidence 对应日志 |
| 前端真实 React 回归 | 226/226 PASS，0 跳过 | [frontend-tests.log](evidence/frontend-tests.log)，含代理编辑器 14 项 |
| 前端生产构建 | PASS | [build.log](evidence/build.log)，C: 隔离副本构建 |
| 本次 Java 格式 | 15 文件 PASS | [spotless-final.log](evidence/spotless-final.log) |
| 最终 reactor 打包及聚焦后端回归 | 34/34 PASS，0 跳过 | [package.log](evidence/package.log)，逐类与本次 Surefire XML 交叉核对 |
| SOCKS5 转发 | PASS | 实际本地协议握手、认证、拒绝、超时；浏览器网关经过真实 SOCKS5 转发 |
| VLESS 转发 | PASS，限本地夹具 | 真实 Xray 26.11.9 TCP/WS/gRPC 收发，目标 IP 固定、私网拒绝、连接关闭/期限回收 |
| TLS / Reality / Vision 配置 | PASS，限配置加载 | 真实 Xray `-test` 接受生成配置；未执行真实远端 TLS/Reality 握手 |
| PG 与迁移 | PASS | 加密、更新保留/清空、活动租约保护、旧库升级/空库、重复迁移和实际 codegen |
| 完整本地应用 / HTTP | PASS | readiness、RSA 登录、Cookie、CSRF、能力读取、节点写读与拒绝、归档、登出，见 [http.json](evidence/http.json) |
| 实际页面 | PASS，限本次交互 | 连续创建 VLESS/SOCKS5、立即编辑、空链接保留、切协议、校验失败后恢复，无需刷新；见 [browser.json](evidence/browser.json) |

最终 34 项由代理/浏览器网关插件测试 20 项和服务端迁移/schema 测试 14 项组成，明细见 [verification.json](verification.json)。本次前端结果包含先前音源发布/弹层生命周期回归，不将旧任务单独的数量再次累计。

较广后端回归的插件部分为 196 项，184 通过、12 因未提供 `audit.chrome.executable` 跳过。该轮服务端新增迁移测试的夹具漏填非空 `health_policy_json`，随后修正并在最终打包中 14 项全部通过。较广命令整体失败，保留 [backend.log](evidence/backend.log)，不称全量验收通过，也不把其数量与最终聚焦回归相加。

其他验证迭代：Windows 子进程关闭可能产生 RST，期限测试已在确认版本字节、socket 关闭和进程退出的前提下同时接受 EOF/RST；本地 Xray 测试服务的 freedom 出口明确只放行夹具 loopback 目标，生产目标策略未放宽。精确 Spotless 参数首次受 Windows batch 引号影响未运行；后续宽范围检查发现已有范围外格式问题，记录在 [spotless-broad.log](evidence/spotless-broad.log)，没有格式化无关文件。

## 本地交付

- 管理页面：<http://127.0.0.1:3000/dashboard/job?tab=sites>，选择“代理池”；PID `38028`。
- 后端：`127.0.0.1:27000`，PID `42392`，使用本地 `astral_preview` / `astral`、Redis DB 7。
- JAR：`astral-server-f3a3604b01110cde.jar`，SHA-256 `f3a3604b01110cde2354b4ef050baa474ab9007d180f40b929e6566c2f5ee171`。
- Xray：`F:/qtMusic/local/xray-v26.11.9/xray.exe`，版本 `26.11.9`，SHA-256 `1ca7a2cf61ba2c5d20b21a80d405b57933939751081cb289f07bd8ddf7cc3185`。已为本地后端进程配置，无系统 PATH 或系统代理修改。
- 自动调度保持关闭；没有执行用户网站任务或探测真实用户节点。HTTP 和 UI 夹具分组及节点均已归档、历史保留，见 [ui-fixture-cleanup.json](evidence/ui-fixture-cleanup.json)。
- 服务继续运行。配置凭据不进入本审计目录；启动命令、PID、日志归属和输入指纹见验证收据。

未验收范围：真实外部代理服务、远端 TLS/Reality 握手、其他部署平台；当前不支持订阅导入、XHTTP、UDP、IPv6 字面地址、VMess、Shadowsocks、Trojan。VLESS 每连接启动一个受控 Xray 进程，上限 16 个，生命周期与资源约束已记入使用指南。

完整日志及 SHA-256 清单见 [evidence-manifest.json](evidence-manifest.json)。这些结果绑定当前工作树和本地产物，不代表已提交、发布或部署到生产。
