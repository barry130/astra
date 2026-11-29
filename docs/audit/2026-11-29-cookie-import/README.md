# Cookie 导入接口与表单修复

## 触发与根因

用户在 AnyRouter 账号的 Cookie 导入弹窗提交后收到“数据不存在”。前端请求 `POST /api/v1/admin/plugin/checkin/accounts/{id}/cookie-imports`，后端已有导入服务却没有对应 Controller 路由；真实同源 HTTP 和 MVC 回归均复现 404。

关联检查发现，表单将请求返回成功等同于会话验证成功，`state=FAILED` 也会关闭弹窗；未发布工作流时缺少配置引导。长 Cookie 和本地存储示例还会影响文本框的内容尺寸。

## 改动

- 在会话 Controller 接入原有导入服务，复用 `admin:checkin:credential:edit` 权限和当前登录人身份。凭据只写入服务，响应不回显。
- 在服务的站点/账号锁内检查已发布工作流，缺少时返回明确提示，不创建授权尝试、不写入凭据、不发出外部请求。
- 表单仅将 `VERIFIED` 视为成功；校验失败显示状态或失败码并保留草稿。未发布时显示前置条件并禁用提交。
- 补充来源、Cookie 请求头和可选本地存储的填写说明。文本域固定行高、内容换行并允许内部滚动。
- 已检查导入 API、会话 Controller、公开 Service、HTTP/BROWSER 分支和设备码入口；设备码走既有独立接口。

## 验证

完整命令、输入指纹、实际结果及服务信息见 [验证收据](verification.json)。

- RED：真实 HTTP 返回 404；后端新增两项分别复现漏路由和缺少工作流前置校验；前端新增两项复现失败关闭与缺少引导。
- 后端相关四类 50 项通过，无失败、无跳过。MVC 测试使用真实 Service、PostgreSQL 和权限切面，仅目标网站身份验证使用夹具替身；验证导入持久化、请求人不能由请求体伪造、无权限拒绝和前置条件失败不写入。
- 前端最终全量 CJS 262 项通过；ESLint、Prettier、TypeScript、生产构建通过。Java 改动范围 Spotless 检查通过。
- 真实 JAR 和同源 HTTP 25 请求通过，包括加密登录、Cookie/CSRF、HTTP 与 BROWSER 前置条件拒绝、账号读取无变化及登出；临时站点和账号已归档。
- 实际浏览器检查桌面和 375px 下导入提示、禁用状态及合成长 Cookie 的布局。未提交用户 Cookie，验证后取消草稿并恢复视口。

## 边界

本次修复不等于 AnyRouter 签到已经配置完成。其当前执行器为 BROWSER，操作流程仍未发布；没有验证用户的真实 Cookie、Linux DO 授权或 AnyRouter 签到。全局自动调度保持关闭，隔离测试 PostgreSQL 停止后保留数据；预览服务继续运行。
