# AnyRouter 工作流配置与发布回归

日期：2026-11-29。包含当前工作区未提交改动，没有提交或覆盖其他变更。输入、产物和服务归属见 [verification.json](verification.json)。

## 实际配置

已在本地预览的 AnyRouter 站点保存、静态校验并发布工作流版本 1。流程使用实际网站已观察到的 `GET /api/user/self` 验证当前用户名，使用空请求体 `POST /api/user/sign_in` 请求签到；两者带网站实际用户 ID 对应的 `New-Api-User` 头。用户 ID 不能从用户名后缀推导。

网站依据来自本轮先前读取的用户 Chrome 已有 Network 响应及已加载脚本。没有重新提交真实签到请求。身份响应没有今日签到日期；签到响应为 HTTP 200 的 JSON 业务成功值，响应 `Date` 已观察。没有据此推断奖励金额、首次领取或奖励日切时间。Cookie 等凭据不写入工作流或审计记录。

账号沿用现有代理分组。站点、账号、全局调度保持停用；账号仍待本地 Cookie 导入和真实会话验证。原站点 `Asia/Shanghai / 04:00` 未改动，官网奖励日切尚未核实。

## 实现与修复

- 浏览器工作流增加 JSON 身份检查和 `completion: RESPONSE`，与原 DOM 今日状态模式二选一。Cookie 导入只读身份接口，不打开会自动签到的控制台。
- 回执模式限制为唯一显式写请求，并校验 HTTP 状态、JSON 内容类型、严格业务值、响应大小、服务器日期、业务窗口和操作前后身份；确认回执按账号及业务日去重。
- 响应丢失或身份改变保留未决结果，只读核验不重发；仍经过原浏览器请求限制、代理、凭据隔离及操作日志。
- 保存草稿成功后关闭编辑弹窗，同时刷新工作流、父站点版本和站点列表。站点版本刷新失败时阻止继续写入，重试后恢复。
- 发布错误保留确认弹窗和错误信息，修复原先无条件返回成功而关闭弹窗的问题。

共享编译入口覆盖静态校验、发布和运行；Cookie 导入与任务共用身份检查。原 DOM 工作流、请求变量规则及写入持久化回归一并执行。此次没有声称修复历史轻听音源发布问题。

## 验证

| 边界 | 结果与证据 |
| --- | --- |
| 后端有效 RED | 新 completion 字段被旧编译器以 UNKNOWN_FIELD 拒绝，见 [red.log](evidence/red.log) |
| 后端回归与打包 | 8 类共 53 项，0 失败/错误/跳过；含真实 PostgreSQL、独立 Chrome 会话、身份导入和未决副作用，见 [package-results.json](evidence/package-results.json) |
| 前端有效 RED | 保存不关闭、发布失败关闭确认、刷新期间可提交旧版本三项失败，见 [frontend-red-public-api-focused.log](evidence/frontend-red-public-api-focused.log) |
| 前端行为回归 | 新增 3 项通过，全部 CJS 回归 265/265，0 跳过；真实 React 与 axios 请求边界，见 [frontend-final-tests.log](evidence/frontend-final-tests.log) |
| 静态与构建 | ESLint、Prettier、tsc、选定 Java 文件 Spotless、生产前端构建和 Maven package 通过 |
| 真实本地 HTTP | readiness、RSA 登录、Cookie 会话、CSRF 拒绝、隔离站点保存/校验/发布及归档、登出；最后读取实际已发布配置，见 [fixture-http.json](evidence/fixture-http.json)、[final-http.json](evidence/final-http.json) |
| 浏览器 | 实际页面校验、发布、无页面刷新同步状态、打开 Cookie 导入已无前置拦截，见 [browser-observations.json](evidence/browser-observations.json) |

前端第一次生产构建因 Next.js 依赖安全提示退出，同命令重试成功；本次未升级依赖，该提示不等于已修复。Spotless 首次遇到 JVM 加载失败，重试通过。早期测试夹具选择器、路由错误及断言打印 DOM 对象导致的停滞已纠正，不计为产品 RED。

本机服务保留运行，预览数据保留。隔离测试 PostgreSQL 29685 在交付检查时已无进程或监听，数据目录保留。真实网站通过所选代理的会话导入和签到尚未执行，不能把本地夹具通过当作真实站点端到端成功。
