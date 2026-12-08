# UI 组件指南（astral-front + astral-blog）

> **写任何界面前先读这一页。** 本仓库的 UI 已经收敛成「一套基元 + 一套业务组件」，
> 新增页面时**优先复用这里的组件**，不要在每个页面里临时手写等价实现。

适用范围：`astral-front/src/**`（Next.js 16 + Tailwind v4 + shadcn/ui）与
`astral-blog/src/**`（公开阅读站）。后端无关，改动不涉及 Java 侧。

轻听推荐分析组件：`astral-front/src/components/qt-recommendation/user-analysis.tsx` 的 `UserMusicPanel` 展示多兴趣分布、推荐预览和歌曲证据，推荐预览包含心动/常听/探索口味选择，切换口味只重取候选；切换账号/平台/口味时取消过期响应；`AnalysisMessage` 区分加载、错误和空态。`recommendation-panel.tsx` 在「轻听API → 曲风与推荐」页签内按需加载，入口 `/dashboard/qt?tab=recommendations`，旧 `/dashboard/qt/recommendations` 自动跳转。复用宿主 PageHeader、StatCard / SectionCard 与现有表格、表单基元，推荐面板独立滚动，不重复展示页面标题和版本统计。

---

## 1. 三层结构（先判断你要的东西属于哪一层）

| 层             | 位置                                        | 作用                                                     | 什么时候用                                                                                                                            |
| -------------- | ------------------------------------------- | -------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| **设计令牌**   | `astral-front/src/app/globals.css`          | 颜色 / 圆角 / 阴影 / 间距的唯一定义                      | 只在改整体风格时动；页面里一律用 `var(--color-*)` 或语义类，**不写死色值**                                                            |
| **基元层**     | `astral-front/src/components/ui/*`          | shadcn 原子组件（button/input/card/dialog…）             | 极少数需要完全自定义外观的场合；业务页基本不直接引用这一层                                                                            |
| **兼容层**     | `astral-front/src/components/antd-compat/*` | 用 shadcn 复刻的 antd 同名 API                           | **存量页面**在用（`import { Button, Table, Modal } from '@/components/antd-compat'`）；新代码按 AGENTS.md §4 优先写 `ui/*` + Tailwind |
| **业务组件层** | `astral-front/src/components/*.tsx`         | 跨页面复用的组合件（页面头部 / KPI 卡 / 筛选条 / 空态…） | **所有页面**都直接用这一层                                                                                                            |

> 判断规则：**同一段 JSX 出现第二次，就必须上提到 `components/` 并登记到本文档**。
>
> 想直观看到这套设计语言的落地效果，见仓库根 README 的「📸 界面预览」与 `docs/images/`（仪表盘、数据统计、反馈管理、消息中心、内容管理、AI 助手、日志、登录页、深色主题）。

---

## 2. 设计令牌速查（`globals.css`）

### 2.1 主题与语义色

**当前强制方向：浅色纯白、深色纯黑、主体黑白灰。**
不再使用绿色或青色作为品牌强调色；主操作、当前项、链接和图表主系列统一使用墨色。

| 变量 | 浅色 | 深色 | 用途 |
| ---- | ---- | ---- | ---- |
| `--background` / `--color-bg-base` | `#ffffff` | `#000000` | 页面与内容工作面；两侧不再套黑色外框 |
| `--card` / `--color-bg-white` | `#ffffff` | `#000000` | 卡片、表格、弹窗内容表面 |
| `--foreground` / `--color-text` | `#101828` | `#f4f4f6` | 主文字 |
| `--primary` / `--color-brand` | `#101828` | `#f0f0f2` | 唯一主强调色（主按钮、当前页签、焦点环、图表主系列） |
| `--color-brand-hover` | `#000000` | `#ffffff` | 主操作 hover |
| `--color-brand-text` | `#101828` | `#f0f0f2` | 需要强调色的文字 |
| `--color-brand-soft` | `#f2f3f5` | `#18181d` | 选中态、浅色强调底 |
| `--secondary` / `--muted` | `#f6f7f9` | `#141418` | 次级表面、输入底、表内分区 |
| `--accent` | `#f4f5f7` | `#18181d` | hover / 当前菜单底 |
| `--border` / `--color-border` | `#e4e7ec` | `#202026` | 常规描边 |
| `--color-border-light` | `#eef0f3` | 深色描边 | 表格行、卡片内部分隔线 |
| `--color-text-secondary` | `#344054` | 深色次级文字 | 表头、次要正文 |
| `--muted-foreground` / `--color-text-tertiary` | `#667085` | `#8e94a0` | 说明文字、时间、占位 |
| `--color-nav-bg` | `#ffffff` | `#000000` | 浅色纯白侧栏 / 深色纯黑侧栏 |
| `--color-nav-surface` | `#f4f5f7` | `#141418` | 导航输入与 hover 表面 |
| `--color-nav-text` / `--color-nav-muted` | `#101828` / `#667085` | 近白 / 灰 | 导航主/次文字 |
| `--color-nav-border` | `#eaecf0` | `#202026` | 导航分隔线 |
| `--color-nav-active` | `#f2f3f5` | `#18181d` | 当前导航背景 |
| `--color-nav-accent` | `#101828` | `#f0f0f2` | 当前导航图标与焦点框 |
| `--color-success` | `#101828` | `#f0f0f2` | 成功/正常状态按黑白语义显示，不再使用绿色 |
| `--color-warning` / `--color-warning-text` | `#b4690e` / `#8f5108` | 保留语义 | 告警、待处理 |
| `--color-error` / `--destructive` | `#c4372f` | `#e5706a` | 失败、删除、危险操作 |
| `--color-violet` | `#475467` | 保留语义 | 第二分类色，只区分类别，不表达状态 |

shadcn 语义变量（`--background` / `--foreground` / `--primary` / `--muted` / `--border` / `--ring` …）
与上表同步，所以 `bg-card`、`text-muted-foreground`、`border-border` 这些类可以直接用。
**禁止**再新增绿色、青色或薄荷色品牌变量；状态色只表达状态，不能拿来当主题色。

### 2.2 圆角与阴影

- 圆角：`--radius-sm 4px` / `--radius-md 6px` / `--radius-lg 8px` / `--radius-xl 12px`。控件用 8px，标签用 6px，卡片与弹窗用 12px。
- 阴影：卡片只用 1px 描边加 `--shadow-xs`；`--shadow-sm` 及以上只给浮层（下拉、弹窗）。层级优先用 1px 分隔线和留白，不叠加装饰性阴影。
- **不要新增色值**：需要新色先加令牌，再改组件；当前项和焦点统一使用 `--color-nav-accent` / `--ring`，不要写死色值。
- **不要在 `globals.css` 新增与 Tailwind 同名的类**（如 `.mt-8`、`.p-4`）：这里的规则不在任何 `@layer` 中，会压过 Tailwind 的 utilities。2026-12-01 曾因旧的 `.mt-8 { margin-top: 8px }` 把 Tailwind 的 `mt-8`（2rem）改成 8px，这组旧间距类已删除。

### 2.3 深色模式

`[data-theme='dark']` 下全部令牌都有对应值；写样式时只用令牌，深色自动生效。
主题键：`astral:theme`（`astral-front/src/app/providers.tsx`）。

### 2.4 页面结构与信息层级

- **控制台骨架**：浅色为纯白侧栏 + 纯白工作面，深色为纯黑侧栏 + 纯黑工作面，不再绘制黑色外框或额外的四周描边。桌面侧栏 248px（折叠后 76px），顶栏 64px，页签条约 44px；`.dashboard-main` 固定为 `100dvh`，**只有中间内容区滚动**，顶栏、页签条、页面标题、筛选区和表格头/分页不随内容滚动。
- **列表页固定骨架**：页面根节点使用 `flex min-h-0 flex-1 flex-col`，`PageHeader` 与筛选/工具栏加 `shrink-0`；卡片与 `ResizableTable` / `DataTable` 必须能收缩到剩余高度。`DataTable` 的 `thead` 固定在表格滚动容器顶部，`TablePagination` 固定在卡片底部；不允许整页滚动时把表头和分页带走。
- **页头密度**：桌面端主标题与副标题同一行，标题 18–20px、行高紧凑；副标题只在 `sm` 以上显示。移动端只保留主标题，不为说明文字额外占一行。右侧操作与标题同行，放不下时才换行。
- **一行优先**：能从数据结构上放进行内展示的字段、筛选、状态和操作，不得拆成两行或多行；表格单元格默认单行省略，完整内容通过 Tooltip / 详情弹窗查看。只有宽度确实不足时才允许换行或切换为卡片布局。
- **弹窗优先**：创建、编辑、详情、确认、更多操作优先使用 `Dialog` / `Drawer` / `Popover`；禁止点击按钮后在页面最底部展开一块内联表单。弹窗内容超长时在弹窗内部滚动，页头与底部操作保持固定。
- **移动端**：≤768px 使用 56px 标题栏与导航抽屉；390×844 宽度不得横向溢出，触控目标不小于 44px。数据表在窄屏自动切换为卡片列表，操作仍使用图标和可访问文案。
- **页签溢出**：页签条自身横向滚动，不撑宽页面；当前页签变化后必须自动滚入可视区，不能出现“切到后面的页面后页签消失”的情况。
- **仪表盘**：通栏白色健康面板（健康结论 + CPU / 内存 / 磁盘读数）在最上；下一行接口质量（1/3）与今日业务（2/3，3 × 2 数据格）并排；JVM / 环境使用非等宽次级栅格；数据库与 Redis 合并在一个依赖工作区，明细逐项成行，不用「·」拼接。不要把所有指标重新排成等权卡片阵。
- **健康状态**：只能由真实资源阈值、接口质量与依赖状态推导；`data === null` 时显示“等待监控数据”，不能显示虚构的健康分数或正常结论。未配置依赖不等于连接故障。
- **登录**：纯白底，左侧品牌叙述与细线特性说明，右侧表单区不套深色外框；移动端改为紧凑品牌头部 + 单列表单，不能只把桌面两栏等比缩小。
- **公开首页**：浅色半透明吸顶顶栏；首屏是一块内嵌圆角墨色舞台，是全页唯一的重色块，底部为三栏工作流索引；应用入口为三列细线大格（`gap-px` 网格，不用阴影卡片）；平台能力为左侧吸顶标题 + 右侧两列细线条目；技术基础为三列纵向清单；页脚为浅色细线。移动端可点击目标用 px（根字号在 ≤768px 时为 14px，`h-11` 只有 38.5px）。
- **移动端信息重排**：导航、资源指标、业务数据带与依赖区按内容重新排列；不能用横向缩放或缩小字体替代移动布局。
- **定时任务的网站配置**：首次空列表用 `SectionCard` + `EmptyState` 提供一个“添加站点”入口，不显示空表头、分页或重复步骤说明；已有站点才显示列表工具栏。加载与失败独立呈现，失败提供重试，不当作首次空列表。网站分区使用轻量文字页签，与主导航区分层级。
- **代理节点详情**：点击“查看节点”立即打开带分组名称的弹窗，列表在弹窗内滚动；关闭新建或订阅弹窗后返回原节点列表和触发按钮，关闭节点弹窗后回到对应分组。桌面侧栏层级为 30，移动导航为 40，均低于弹窗与遮罩的 50，不能遮住宽弹窗。

---

## 3. 业务组件清单（`astral-front/src/components/`）

### 3.1 页面骨架

| 组件                        | 文件                             | 说明                                                                                                                                                                                                                                                                                                                                                   |
| --------------------------- | -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `PageHeader`                | `page-header.tsx`                | 页面标题栏。桌面端标题与 `description` 同一行，移动端隐藏 `description`；`actions` 放右侧按钮组。固定骨架页面必须传 `className="shrink-0"` |
| `BrandMark` / `BrandLockup` | `brand.tsx`                      | 首页、登录与控制台共用品牌标记/文字组合。`inverted` 只用于确实需要反色的深色块，`subtitle={null}` 可隐藏副标题；不要再手写 Orbit 标志 |
| `FilterBar`                 | `filter-bar.tsx`                 | 列表页筛选条。`children` = 筛选项；`actions` = 右侧按钮；`split` 用于「左右两组内容」                                                                                                                                                                                                                                                                  |
| `PageToolbar`               | `filter-bar.tsx`                 | 右对齐动作行（单独一行放按钮时用）                                                                                                                                                                                                                                                                                                                     |
| `MoreActions`               | `more-actions.tsx`               | 行内次要操作收纳。触发器固定为 `MoreHorizontal` 图标，文字只进 Tooltip；`label` 标识当前记录，`children` 放操作按钮。定时任务的 `TaskMoreActions` 是同一组件的兼容别名。 |
| `ActionIcon`                | `action-icon.tsx`                | 表格行操作统一入口：纯图标按钮 + `aria-label` + Tooltip，支持 `href` / `onClick` / `destructive` / `disabled`；不要让文字按钮把操作列撑宽。 |
| `SectionCard`               | `section-card.tsx`               | **带标题的区块卡片唯一实现**（标题 + 描述 + 右上 `actions` + `contentClassName`）。页面里不要再手写 `<Card><CardHeader><CardTitle>…`；只有「标题行内还要塞统计数字/切换等自定义内容」时才退回 `Card`。标题带图标时写成 `title={<span className="flex items-center gap-2"><Icon className="size-4" />标题</span>}`（直接写 Fragment 会让 svg 独占一行） |
| `DataTable`                 | `data-table/DataTable.tsx`       | 标准数据表（列定义 + 分页 + 移动端自动切卡片列表）                                                                                                                                                                                                                                                                                                     |
| `TablePagination`           | `data-table/TablePagination.tsx` | 标准分页器（每页条数 + 跳页），不经过 `DataTable` 时直接引入                                                                                                                                                                                                                                                                                           |
| `ResizableTable`            | `ResizableTable.tsx`             | 列宽可调 + 列设置的表格（后台列表页主力）                                                                                                                                                                                                                                                                                                              |
| `TableCardList`             | `TableCardList.tsx`              | 移动端卡片式列表（`DataTable` 内部自动调用，页面一般不直接用）                                                                                                                                                                                                                                                                                         |

系统管理页的请求反馈复用 `admin/AdminLoadNotice.tsx`（`error` / `hasData` / `onRetry`）：复用 `ErrorState` 显示失败与重试，并明确标记保留的上次成功数据。同一模块的 `AdminLoadingNotice`（可选 `label`）提供非空、带 `role=status` 的待加载反馈；`AdminOptionNotice`（`error` / `onRetry`）用于必填选项失败，页面须在重试成功前禁用相应提交，不假装自由输入。并发读/单次写使用 `admin/use-admin-task.ts` 的 `useAdminLoader` / `useAdminMutation`，查询快照由 `useAdminQuery` 保留；这些接口不替代共享 axios 出口。

`useAdminLoader.invalidate()` 取消旧响应的界面回写，同时清除加载状态和旧错误；再次调用 `run()` 才进入新一轮加载。字典数据未选择类型时显示「请先选择字典类型」，不显示永久转圈；清空选择或关闭预览后同样立即恢复空闲。底层任务在组件卸载时只作代际失效，不触发卸载后的状态更新。

### 3.2 指标与数据展示

| 组件                   | 文件                   | 说明                                                                                                                                                                                                                                                                                  |
| ---------------------- | ---------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `StatCard`             | `stat-card.tsx`        | **KPI 卡唯一实现**。`label` / `value` / `icon` / `tone` / `progress` / `sub` / `spark` / `size`（`default` 大卡、`compact` 小卡）                                                                                                                                                     |
| `StatTile`             | `stat-card.tsx`        | 卡内浅底数值块（小标题 + 数值 + 备注）                                                                                                                                                                                                                                                |
| `ResourceMeter`        | `resource-meter.tsx`   | 主机/运行时资源读数 + 进度 + 24 点走势。`percent` 为空表示未采样；`inverted` 专用于深色主健康面板，`tone` 仅表达真实状态                                                                                                                                                              |
| `RatioBar`             | `stat-card.tsx`        | 细比例条。`percent` + `tone` 或 `color`                                                                                                                                                                                                                                               |
| `TrendBadge`           | `trend-badge.tsx`      | 环比涨跌标签。`current` / `previous` / `invert`（越大越差时反转配色）                                                                                                                                                                                                                 |
| `Sparkline`            | `sparkline.tsx`        | 迷你走势线（内联 SVG，采样 <2 时画虚线占位）                                                                                                                                                                                                                                          |
| `InfoList` / `InfoRow` | `info-list.tsx`        | 描述列表。`InfoRow` 两种形态：`between`（详情卡，值右对齐）/ `inline`（个人资料，标签定宽）                                                                                                                                                                                           |
| `EmptyState`           | `EmptyState.tsx`       | 空状态（低对比图标 + 标题 + 简短说明 + 可选主操作）；合法空结果不保留宽表头，加载与错误分别展示。 |
| `ErrorState`           | `ErrorState.tsx`       | 加载失败态                                                                                                                                                                                                                                                                            |
| `TableSkeleton`        | `TableSkeleton.tsx`    | 表格骨架屏。`DataTable` / `ResizableTable` 首次加载（无数据）时已自动渲染，页面无需手动调用                                                                                                                                                                                           |
| `markdown-editor`      | `markdown-editor.tsx`  | Markdown 编辑器（CMS 使用）                                                                                                                                                                                                                                                           |
| `RichText`             | `rich-text.tsx`        | **富文本（HTML 片段）渲染唯一实现**：公告/通知正文、任何后台下发 HTML 的地方都用它，不要把 `content` 直接当文本输出或塞 `dangerouslySetInnerHTML`。节点树 + 标签/属性白名单渲染，同时兼容纯文本。附 `sanitizeRichText()`（写库前消毒）、`htmlToText()`（列表摘要）、`looksLikeHtml()` |
| `RichTextEditor`       | `rich-text-editor.tsx` | 富文本编辑器（所见即所得 + 源码切换 + 预览），产出 HTML 片段，直接给 `Form.Item` 用（`value`/`onChange`）。公告正文等 HTML 字段一律用它，不要再写 `Input.TextArea`                                                                                                                    |

### 3.3 全局与壳层

| 组件                   | 文件                                  | 说明                                                        |
| ---------------------- | ------------------------------------- | ----------------------------------------------------------- |
| `GlobalRequestLoading` | `GlobalRequestLoading.tsx`            | 全局请求进度条                                              |
| `NoticeBell`           | `NoticeBell.tsx`                      | 顶栏通知铃铛                                                |
| `NoticeManagement`     | `admin/NoticeManagement.tsx`          | 通知管理面板                                                |
| AI 相关                | `ai/*`                                | `ChatPanel`、`useAiChat`、`sse`、`AnswerBlocks`、`RichText` |
| 存储相关               | `storage/FileManager.tsx`             | 文件管理器                                                  |
| 存储相关               | `storage/HttpChannelEditorFields.tsx` | CUSTOM_HTTP 渠道配置表单分区（目标存储弹窗内嵌）            |
| 存储相关               | `storage/ServerSideUpload.tsx`        | 两步上传（意图 → 直传/接收 → 提交）流程面板                 |
| 定时任务 | `job/SetupSteps.tsx` | 配置步骤导航，当前步骤使用 `aria-current`，窄屏纵向排列；供任务编辑和网站配置共用。是否可跳转由调用方决定，未完成校验不能向前跳步。 |
| 定时任务 | `job/JobCenter.tsx` / `checkin/CheckinManagement.tsx` | 统一入口与网站配置分区。新建先选择网站或系统任务；分区按查看权限展示并由 URL `tab` 参数恢复，网站配置内嵌，不另设页面标题或侧栏入口。原插件页面重定向到 `?tab=sites`。 |
| 定时任务 | `job/TaskMoreActions.tsx` | 列表次级操作收纳到 Popover，保留每个动作自己的确认弹窗；主操作保持可见。 |
| 定时任务 | `job/JobToolbar.tsx` | 任务域标题、筛选与操作工具栏；窄屏自然换行，按钮不随全站筛选条规则异常拉伸。列表不附加常驻步骤引导。 |
| 定时任务 | `job/JobReadTable.tsx` | 任务域统一加载、错误、空态与数据表；空集不画表头和分页，支持 `emptyHint` / `emptyAction`；首屏单页隐藏分页，非零总数空页或当前页大于 1 仍可翻页；刷新失败保留已有记录。 |
| 定时任务 | `job/job-presentation.ts` | 任务类型、计划摘要和内置任务名称的中文显示；按计划时区显示服务端时刻，不修改用户自定义任务名称或后端标识。 |
| 定时任务 | `job/JobEditDialog.tsx` | 三步配置：做什么、何时执行、确认配置。时间预设不要求手写 Cron；重试、超时、并发和保留策略折叠展示。任务与计划均确认保存后才完成；计划回执不完整时保留已创建任务，避免重复创建。 |
| 定时任务 | `job/JobSettingsPanel.tsx` | 调度开关与保存入口优先显示；高级策略使用紧凑折叠列表，重试方式读取字典。修改选择只是草稿，点击保存才生效；保存保留未编辑组与未知字段，并携带原版本。 |
| 签到相关               | `checkin/CheckinProviderManagement.tsx` | 签到 Provider 管理面板（列表 + 创建/编辑/启停/清除密钥；密钥三态：留空保留、清除走专门操作、永不回显） |
| 签到相关               | `checkin/CheckinJobTemplatePanel.tsx`  | 站点默认任务模板面板（六字段完整保存：触发器按 `job_trigger_type` 字典六类型编辑、payload 按 type 白名单、状态按 `job_trigger_status` 字典且新触发器默认 PAUSED 可编辑；并发策略按 `job_concurrency_policy` 字典、未知值原样保留；policy 三态：null=不设置（应用时保留账号当前覆盖）、JSON 对象=自定义覆盖、{}=应用时清空账号覆盖；账号分页多选单批 ≤100 -> 只读预览差异（policy 展示 before/after 具体值）-> 冻结应用，冻结集合取 before.triggers 全量 id/version 含 ARCHIVED 并经 `applyJobTemplateTargets` 提取，快照残缺/重复 fail-closed 拒绝提交须重新预览；apply 用 `useJobCommand` 的 `freezeIntent` 固定 requestId 与冻结版本集合，冲突整批回滚不自动重试，应用依据必填；全部请求转发 AbortSignal，站点切换由父级 key={siteId} 重挂载隔离） |
| 任务相关 | `job/JobMonitorPanel.tsx` | 概览复用 `StatCard`；节点默认展开，队列/失败保护/审计/投递按需展开，首次展开加载后保留子树与筛选。状态文案使用字典、未知值回退编码；命令复用 `useJobCommand` 的 `freezeIntent`，重试固定 requestId/expectedVersion/reason；投递重放使用服务端资格字段，依据必填，不以客户端状态推测替代服务端判定。 |
| 任务相关 | `job/TriggerForm.tsx` | 所有触发类型按有效字段白名单构造保存和详细预览请求；`preview-details`保留部分结果并显示服务端归一、无后继/预算上限原因，旧List接口保留。草稿变化中止在途预览并立即释放busy，响应按草稿身份隔离；切记录/版本重挂载，依赖事件与前驱完成链不伪造未来周期。 |
| 任务相关 | `job/TriggerActions.tsx` | 触发器级独立动作：DEPENDENCY 回放须填写保留事件 ID 并携带触发器/任务版本，显示去重回执；CRON/FIXED_RATE/FIXED_DELAY/DAILY_WINDOW 可重置锚点，ONCE/DEPENDENCY 隐藏该入口；网络重试保留原意图。 |
| 任务相关 | `job/ExecutionDetail.tsx` | 游标日志每页至多 500 条，使用服务端 nextSequence/hasMore 续页；INCOMPLETE 与 LOG_DROPPED 显示缺口提示，并原样展示 incompleteRanges 的 attemptId/from/to/droppedCount（unknown 显示未知），不推算缺失序号。页面按执行ID重挂载，读取代际隔离迟到响应。 |
| 任务相关 | `job/CalendarManager.tsx` | 日历取消必须先读取影响范围预览，再携带 calendarVersion/contentHash 确认；版本或请求身份冲突清除预览，重新核对，网络失败保留原请求与范围。 |
| 任务相关 | `job/JobConfirmAction.tsx` | 受控确认弹窗，支持 requireReason、reasonMaxLength、retained 和 errorMessage；执行取消支持可选原因并原样传递，账号撤销原因必填且上限 512 字符。 |
| 签到相关 | `checkin/CheckinEditors.tsx` | Cookie 导入按站点 executorType 条件渲染 browserStorage，仅 BROWSER 提交；来源及 UTF8 大小/数组/键值上限与后端一致，不回填已保存秘密。账号代理换路显式撤销旧会话，以返回版本保存停用新路线，再重新授权启用。 |
| 签到相关 | `checkin/CheckinStatisticsPanel.tsx` / `checkin/CheckinStatisticsMatrix.tsx` | 计划机会明确为计划推演，覆盖及计划外覆盖来自已验证日成果；不完整显示未计算，无逐日重复完整度列，正向完整证据仍可显示数值。查询切换中止旧请求并清除旧窗口统计。 |

共用下拉组件：`ui/select-search.tsx` 提供名称/值/补充编码筛选与键盘操作；`ui/select.tsx` 保持组合式 Select API；`ui/searchable-native-select.tsx` 用于已有 `<option>` / `<optgroup>` 表单，保留原生 change 事件和表单值。兼容层 Select / TreeSelect 也默认提供搜索。

### 3.4 色调约定

`StatCard` 的 `tone` 只有四档：`normal` / `success` / `warn` / `danger`。
配套工具函数（同在 `stat-card.tsx`）：

- `usageTone(value, warn, danger)`：资源使用率，越线才着色。
- `ratioTone(value, good, warn)`：成功率类，越高越好。
- `STAT_TONE_TEXT` / `STAT_TONE_BAR`：需要自己拼 className 时取色用。

标签、状态点等小色块统一走 `astral-front/src/lib/tone.ts`：
- `Tone`（`'neutral' | 'brand' | 'success' | 'warning' | 'danger' | 'violet'`）、`TONE_CLASS` 与 `PRESET_TONE`（兼容层 `Tag` 自动映射，不再在业务页手写 Tailwind 调色板类）。

图表统一走 `astral-front/src/lib/chart-colors.ts` 的 `CHART_COLORS`（`brand` / `neutral` / `success` / `warning` / `danger` / `violet` / `muted`），与 `globals.css` 令牌一一对应。

**数值颜色只表达状态**，不要拿 `tone` 当主题色用。当前 `success` 与 `brand` 都是黑白墨色：
正常、成功、进行中只靠文案与图标区分；只有 `warning` / `danger` 保留橙红语义色。

---

## 4. 兼容层（`@/components/antd-compat`）导出清单

> **定位**：这是「让存量 antd 页面零改动继续跑」的过渡层，不是新代码的方向。
> 新增页面按 AGENTS.md §4 应优先直接写 `components/ui/*` + Tailwind；
> 业务组件层（第 3 节）和存量页面继续从兼容层引入即可。
> 无论哪种，**禁止** `import … from 'antd'`（`package.json` 中已无 antd）。
> 图标一律从 `@/components/antd-compat/icons` 引入。

- **基础**：`Button`
- **布局**：`Card` `Space` `Row` `Col` `Divider` `Typography`
- **反馈**：`message` `notification` `Spin` `Empty` `Alert` `Result` `Tooltip` `Popconfirm` `Pagination`
- **表单**：`Form` `useForm` `useWatch` `createFormInstance`
  - 条件分区卸载 `Form.Item` 后，该字段停止参与校验并清理错误；草稿值仍保留，重新挂载时恢复规则。旧异步校验结果不得覆盖重新挂载后的状态。
- **输入**：`Input` `InputNumber` `Select` `Switch` `Checkbox` `Radio` `RadioButton` `RadioGroup` `AutoComplete` `DatePicker` `RangePicker` `TreeSelect` `Upload` `UploadDragger` `Image` `InputPassword` `InputTextArea` `InputSearch` `InputGroup`
- **弹层**：`Modal` `Drawer` `Tabs`
  - `DialogContentSurface` 通过 `DialogPortalContainerContext` 提供当前内容节点，`PopoverContent` 仅使用所属弹窗的节点；页面上的弹层默认挂在 body。禁止查询并缓存全局第一个弹窗，否则保存时新挂载的行操作会引用已关闭的窗口，必须刷新才恢复。
  - 弹窗和抽屉内的下拉框、自动补全、确认框仍需挂在所属内容节点内，保留 `react-remove-scroll` 的滚动放行范围。嵌套窗口使用最近的上下文，关闭、重新打开及新增后立即操作须回归验证。
- **展示**：`Tag` `Statistic` `Timeline` `Badge` `Descriptions` `Table`

> `Statistic` 仍保留用于兼容旧页面，但**新的指标卡一律用 `StatCard`**。

### 4.1 与基元层的关系

`ui/` 下的原子组件（`button` `input` `card` `dialog` `table` `tabs` `badge` `progress` `select` `tooltip` …）
只应被 `antd-compat/*` 和本文档第 3 节的业务组件引用。
如果页面里需要某个基元而没有对应的兼容层包装，**先考虑加包装**，不要直接引 `ui/*` 破坏一致性
（现有少数历史直引，如 `astral-front/src/app/dashboard/layout.tsx`，属存量，不扩大）。

---

## 5. 复用规则（评审会看这几条）

1. **先查再写**：动手前先翻本文档第 3、4 节，确认没有现成组件。
2. **同段 JSX 出现第二次 → 上提**到 `components/`，并在本文档登记（文件、props、一句用法）。
3. **禁止行内样式改版式**：不写 `style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between' }}`，
   用 `className`（`space-y-4`、`mb-4`、`flex`…）或组件 props。
4. **禁止在页面内定义 `StatCard` / `TrendBadge` / `InfoRow` / `FilterBar` 之类的同名组件**——名字撞车说明你该复用它。
5. **禁止写死色值**（`#52c41a`、`text-emerald-600` 之类）：小色块走 `tone.ts`（`TONE_CLASS`）或 `globals.css` 令牌；ECharts 画布直接引入 `@/lib/chart-colors` 的 `CHART_COLORS`，不在业务页散落字面色值。
6. **页面级编排留在页面里**：`GridCell`、`OverviewItem` 这种只服务一个页面的小组件可以留在该页，
   但一旦第二个页面要用，立刻上提。
7. **新组件必须自带类型**：导出 `XxxProps` 接口，props 全可选时给默认值，不接收 `any`。

### 5.1 列表、输入与导航

- 列表页先搭固定骨架：页头、筛选、表格头与分页固定，中间记录区滚动。不能为了多放一行说明或筛选而拆成多行，滚动空间优先留给内容。
- 空列表先说明当前状态，必要时提供一个明确的下一步；不堆叠空表头、零统计和多份新增按钮。筛选后无结果与尚未创建数据使用不同文案。
- 单页分页只展示总数及可选的每页条数；当前页越界时仍提供返回首页的入口。`DataTable` / `ResizableTable` 只负责展示，内存数据由调用方先按页切片，服务端分页不得再次切片。
- 行内操作**只用图标**：统一用 `ActionIcon`（Tooltip + `aria-label`），不显示“编辑 / 删除 / 发送测试邮件”等常驻文字；“更多”统一用 `MoreActions` 的 `···` 图标。避免操作按钮撑高整行；危险操作仍保留确认与权限校验。
- 创建、编辑、详情与确认优先弹窗/抽屉；不要点击按钮后在页面底部展开内联表单，也不要把表格高度让给常驻编辑区。
- 搜索框的宽度作用于完整控件，允许在窄屏收缩。中文输入法组词期间的 Enter 不触发搜索；加载和显式取消的 Enter 不重复提交。
- 管理端的选择类下拉默认支持搜索，包括单选、多选、树形和分页条数；新页面不要直接使用不可搜索的原生 `<select>`。普通选项按显示名称和值进行不区分大小写的包含匹配；额外字典编码可通过 `searchText` 提供。保留远程 `onSearch` / `filterOption=false` 的语义，不能再用本地筛选丢弃远程结果。筛选不修改已选值，关闭后清空查询，中文输入法组词中的 Enter 不触发选择或新增标签。
- 可清空输入框在空值与非空值之间保持同一个输入节点，避免首次输入丢失焦点。只读/禁用输入不提供可用的清空按钮。
- 清空按钮与自动补全选项操作结束后将焦点交回输入框；自动补全浮层使用输入锚点，展开和筛选不得抢走输入焦点。
- 对话区仅在有消息时跟随消息滚动，空白对话保持顶部说明可见；窄屏下输入区不收缩，对话列表按需展开。
- 标签页使用统一下划线选中态；方向键、Home、End 跳过禁用标签，已访问面板保留必要草稿。长标签组在容器内横向滚动，不撑宽页面；当前页签必须在变化后自动进入可视区。
- 当前菜单按最长合法父路径匹配，编辑子页保持所属模块高亮；不得用无边界的字符串前缀匹配误选同名页面。
- 默认提示使用低对比边框和底色，长错误允许换行。数据读取失败提供重试，过期响应不能覆盖当前筛选结果。

---

## 6. 页面模板（照抄即可）

```tsx
"use client";

import { useState } from "react";
import { FilterBar } from "@/components/filter-bar";
import { PageHeader } from "@/components/page-header";
import { Button, Card, Input, Modal } from "@/components/antd-compat";
import { PlusOutlined, ReloadOutlined } from "@/components/antd-compat/icons";
import { ResizableTable } from "@/components/ResizableTable";

export default function DemoPage() {
  const [open, setOpen] = useState(false);

  return (
    <div className="flex min-h-0 flex-col gap-4 md:flex-1">
      {/* 桌面标题与副标题同一行；移动端自动只显示标题 */}
      <PageHeader
        className="shrink-0"
        title="示例列表"
        description="一句话说明这个页面干什么"
        actions={
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setOpen(true)}>
            新建
          </Button>
        }
      />

      <Card
        className="md:flex md:min-h-0 md:flex-1 md:flex-col"
        bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
      >
        <FilterBar
          className="shrink-0"
          actions={<Button icon={<ReloadOutlined />}>刷新</Button>}
        >
          <Input.Search placeholder="搜索名称" allowClear className="w-[260px] max-w-full" />
        </FilterBar>

        {/* 表格头与分页由表格组件固定在各自容器边界，仅记录区滚动 */}
        <ResizableTable
          resizeKey="demo"
          columns={[]}
          dataSource={[]}
          rowKey="id"
          pagination={{ current: 1, pageSize: 20, total: 0, onChange: () => {} }}
        />
      </Card>

      {/* 创建 / 编辑 / 详情一律走弹窗或抽屉，不占用列表底部空间 */}
      <Modal open={open} onCancel={() => setOpen(false)} onOk={() => setOpen(false)}>
        表单内容
      </Modal>
    </div>
  );
}
```

---

## 7. 自检清单（提交前）

表单和异步行为必须遵守 [编码规范 §11.4](CODING_GUIDE.md#114-条件表单与异步界面)，检查命令与证据边界见 [验证规范](VERIFICATION_GUIDE.md)。本节浏览器项目在环境就绪且已有授权时执行；不可执行就记录未验证，不以合成 DOM 或历史截图替代。

- [ ] `cd astral-front && npx tsc --noEmit` 0 错
- [ ] `cd astral-front && npm run lint` 0 error
- [ ] `cd astral-front && npm run build` 通过
- [ ] 明色 + 深色各看一眼（截图脚本见下）
- [ ] 390×844 窄屏不横向溢出，触控目标 ≥44px
- [ ] 桌面 1440×900 下页头/页签/筛选固定，表格头与分页固定，仅内容区滚动
- [ ] 行内操作只有图标，Tooltip/可访问文案齐全，“更多”为 `···` 图标
- [ ] 创建/编辑/详情走弹窗，没有页面底部内联表单
- [ ] 子标题与主标题同行；移动端不显示副标题
- [ ] 长页签组中当前页签自动进入可视区
- [ ] 本次新增的复用组件已补进本文档第 3 节
- [ ] 条件字段卸载后不再阻止保存，草稿保留，重挂载/StrictMode 恢复规则，旧验证结果不回写
- [ ] payload 只校验/解析选中渠道的字段；完整表单清空与局部更新省略语义分别验证
- [ ] 切换记录/关闭弹窗后旧请求不会覆盖当前状态；失败保留草稿，忙碌状态正常结束
- [ ] 列表开关、单字段保存及失败反馈通过实际请求行为回归

### 截图要求

- README 截图统一 1440×900、JPEG quality 80，单张尽量控制在 120KB 以内；优先使用纯色大面积与较低噪点，避免 PNG 原图。
- 浅色默认纯白主题，深色只截工作台；每张截图新开一个页面，保证页签条只有一个当前页签。
- 必须走 `http://localhost:3000`（`127.0.0.1` 会被 Next 的 `allowedDevOrigins` 拦成白屏）。
- 截图前先登录，等待数据与图表稳定；不得截到加载骨架、遮罩弹窗或滚动到一半的表格。
- 截图脚本属于本机工具，不提交到仓库；仓库只提交最终 `docs/images/*.jpg`。

---

## 8. 博客前台（`astral-blog`）视觉对齐说明

`astral-blog/src/app/globals.css` 与后台共用黑白主题：`#ffffff` 纯白画布与表面、
`#101828` 主字与墨色强调、`#f4f5f7` 次级表面、`#e4e7ec` 细线描边。
博客不提供深色模式，状态栏 `themeColor` 与画布一样为 `#ffffff`。

面向长文阅读与 Wiki 浏览保持衬线标题与极简细线布局；组件层通过 `ui/*`、
`PageHeader`、`EmptyState`、`TagChip`、`Toc` 对齐同一视觉语言。
公开阅读区不套后台式卡片，编辑工作台使用纯白表面与黑色主按钮；
移动端触控目标不小于 44px，正文不得产生横向溢出。
