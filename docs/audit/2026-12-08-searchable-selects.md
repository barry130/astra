# 管理端下拉搜索（2026-12-08）

基线为 `6e22ac067a2e7a7dd32c61dc93d6514f3c88834c` 和当前工作区已有修改。本轮仅修改 Astral 管理前端，保留推荐、动态平台字典和加载状态的先前修改。

## 实现范围

- 兼容层 Select 默认开启搜索，按显示文字、值与可选 `searchText` 做去空白、不区分大小写的包含匹配；支持 JSX 标签。保留多选、tags、远程搜索和自定义筛选。
- TreeSelect 搜索保留匹配项的祖先；筛选只改变展示，父节点勾选仍处理原始子树。
- 组合式 `ui/select` 使用共享搜索菜单；异步选项更新会同步已选标签。原生下拉的18个调用文件迁移为 `SearchableNativeSelect`，保留 option/optgroup、change 事件和表单值。源码中的原生 select 仅剩共用组件内部表单桥接。
- 字典类型额外提供 `dictCode` 搜索。字典、推荐、内容管理、任务、签到、存储、表结构和分页条数等入口使用同一规则。
- 支持方向键、Enter、Escape，中文输入法组词中 Enter 不选择或新增标签；清空按钮的键盘事件不再冒泡打开下拉。隐式 label 优先关联可见按钮，原生表单桥接保留在后。

## 验证

- 全前端 ESLint、TypeScript、生产构建通过；改动源码与新增测试的 Prettier 检查通过，UI 目录使用空 ignore 文件显式检查。构建仍有已有的静态资源 Cache-Control 提示。
- 最终全量前端回归272项，失败/取消/跳过均0，见 `.verification/qt-recommend-local/search-front-tests-verified.log`。中途4项订阅测试仍将 label.control 当成原生 select；调整测试 helper 优先操作保留的原生表单控件，所有业务断言保留。可见下拉交互由独立浏览器测试覆盖。
- Chrome 158 无头浏览器9组检查通过：名称/编码/富文本搜索、空结果、选择/清空/键盘、复选和中文输入法、远程搜索、树形语义、表单值0/空字符串、隐式标签/禁用、弹窗滚轮与选择、真实字典页面组件和窄屏浮层。检查浅色桌面及深色窄屏截图。
- 浏览器测试 `astral-front/tests/select-search.browser.cjs` 使用实际源组件、真实 React StrictMode 与当前生产 CSS；仅在认证 Hook 和 HTTP adapter 外部边界提供隔离夹具。运行需配置 `FRONT_TEST_ESBUILD_PATH`、`FRONT_TEST_PLAYWRIGHT_PATH`、`FRONT_TEST_BROWSER_PATH`；可选 `FRONT_TEST_SCREENSHOT` 保存截图。夹具最初缺少浏览器 process.env 定义和响应 msg，已修正，未作为产品故障。
- 本地生产前端已重建并启动，PID9752/3000，buildId `pK04-QWDmNkkLKdmLUWTb`。后端沿用PID24456/27000，readiness UP；公钥/加密登录、会话、字典类型/分页、登出共7项真实HTTP检查通过，三个页面及29个静态资源正常。数据与服务保留。
- 中途把CJS测试传给仅配置src的ESLint产生环境规则错误；最终按仓库命令检查完整src，未关闭规则。CJS脚本通过实际Node执行和格式检查。

## 证据与边界

输入指纹为 `.verification/qt-recommend-local/search-inputs.json`；检查结果索引为 `search-verification.json`，浏览器为 `search-browser-verified.log`，真实HTTP为 `search-local-http.json`，服务记录为 `services.json`。

浏览器结果限于隔离组件/字典页夹具，并非已登录生产站点验收；本轮未修改登录凭据或初始改密门禁，未部署生产，也未更改PC/移动客户端。后端无本轮源码改动，不把既有Java测试计入本轮。
