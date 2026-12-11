# 数据库迁移（Flyway）

数据库结构与种子数据的增量变更由 **Flyway** 管理：应用启动时自动按版本号顺序应用本目录下的
`V*.sql`，版本历史记录在数据库的 **`flyway_schema_history`** 表（astral schema）。

## 机制要点

- **全新空库**：从 `V20260914001__init.sql` 全量执行（建表 + 种子 + storage 表），随后执行后续版本…
- **存量库**（表已存在、无 flyway_schema_history）：`baseline-on-migrate` 自动打基线，
  `baseline-version: 20260914001` 意味着 **初始化脚本被跳过不执行**（其内容历史上已手工应用），
  仅执行编号更大的脚本。整个基线化过程零手工操作。
- **正常增量**：每次发布新增一个 `V{yyyyMMddNNN}__描述.sql`，应用启动时自动应用。
- 前置条件只有一个：数据库 `astral` 本身要存在（`CREATE DATABASE astral`），
  schema/表/种子/字典全部由 Flyway 完成。
- 应急关闭：环境变量 `FLYWAY_ENABLED=false`（仅排查问题用，正常部署必须开启）。

## 历史迁移兼容

历史 `V*.sql` 保持已发布字节与校验和。两类前置兼容处理随应用自动注册，无需人工修库或 `repair`：

- `beforeEachMigrate__ensure_sys_notice.sql` 在空库/基线判定后、持有迁移锁时，仅在当前 schema 缺表时补齐通知表。早于正式宿主建表版本的通知增量因此可正常执行；已有通知表与业务数据由原增量转换。
- `HistoricalSeedCompatibilityCallback` 只在指定版本、完整脚本名、已知 SQL 全部匹配时，用同一迁移事务替代三条有条件失败的种子 INSERT。26001 已有 `qt_tester` 时不再误插入；29001 多条规则补 EMAIL 渠道/收件人时使用确定顺序的互异 ID。替代执行失败会回滚，不跳过错误；成功后只跳过对应原语句。

独立使用 `Flyway.configure()` 的工具需显式注册 Java callback，且保留默认 SQL callback 发现；Spring Boot 自动收集 callback bean。隔离 PostgreSQL 回归见 `FreshDatabaseMigrationTest`、`NoticeMigrationCompatibilityTest`，覆盖新库、无 history 基线、旧通知与授权保留、失败重试、并发迁移和校验和稳定。

## 脚本清单

| 版本 | 文件 | 说明 | 存量库 |
|---|---|---|---|
| 20260914001 | `V20260914001__init.sql` | 基线初始化（原手工 V1-V4 按序合并：宿主建表+种子 / 字典基线 / 序列推进 / storage 表） | **跳过**（基线） |
| 20260914002 | `V20260914002__drop_legacy_schema_migrations.sql` | 删除旧的手工版本跟踪表 schema_migrations | 执行 |
| 20260914003 | `V20260914003__storage_dict.sql` | storage 插件枚举登记数据字典（7 个字典类型，原手工 V5） | 执行 |
| 20260914004 | `V20260914004__remove_cluster.sql` | 整体移除集群模式：删菜单/权限/表/序列登记（代码侧同步删除） | 执行 |
| 20260914005 | `V20260914005__qt_source_dict.sql` | 音源包产物路径登记数据字典（qt_source_artifact_path） | 执行 |
| 20260914006 | `V20260914006__qt_source_dict_ext.sql` | 音源包装载结果/发布状态登记数据字典（qt_source_report_result / qt_source_release_state） | 执行 |
| 20260925001 | `V20260925001__storage_folder_upload_policy.sql` | 文件夹级上传策略：storage 表加列 + storage_verify_content 字典 | 执行 |
| 20260926001 | `V20260926001__qt_permission_codes.sql` | 登记轻听测试权限编码 qt_tester（**已废弃**：20260930001 已将其迁移为结果级权限 qt:update:channel:beta / qt:source:channel:beta 并删除） | 执行 |
| 20260928001 | `V20260928001__sequence_segment_unique_key.sql` | 序列号段表唯一键（按业务键 + 号段区间去重，修复并发预加载产生重复号段） | 执行 |
| 20260929001 | `V20260929001__stat_api_hourly_client_dimension.sql` | 接口小时统计增加客户端维度（平台/应用版本/设备/OS，来自统一客户端系统头） | 执行 |
| 20260930001 | `V20260930001__permission_model_refactor.sql` | **权限模型重构**：`sys_role.is_super`（超管角色标志，替代 `*:*:*` 权限行）、`sys_permission.domain`（权限域，按域分组展示）；回填 domain 与 is_super；旧码迁移（qt_admin→qt:admin、qt_tester→qt:update:channel:beta + qt:source:channel:beta）后删除旧行 | 执行 |
| 20260930002 | `V20260930002__permission_type_dict.sql` | 权限类型登记数据字典（permission_type：1目录 2菜单 3按钮 4接口 5数据），修正前端把 1/2/3 误标为「菜单/按钮/接口」的历史不一致 | 执行 |
| 20260930003 | `V20260930003__permission_seed_new_codes.sql` | 登记本次新增的 11 个接口权限码（`system:dict:edit`、`system:config:edit`、`sequence:edit`、`plugin:edit`、`monitor:view`、`feedback:view/edit`、`message:view/edit`、`storage:view/edit`），带中文名/域/类型。**不向任何角色授权**（默认拒绝）：这些接口重构前无校验，需到角色管理页按需勾选；超管角色不受影响 | 执行 |
| 20260930004 | `V20260930004__permission_granular_write_and_tree.sql` | **权限配置收口（一）**：① 修正 `system:menu:view` 非法 `type=0` → 2；② 补 4 个可委派写权限码（`system:user:edit`、`system:role:edit`、`system:menu:edit`、`system:token:edit`），配套代码侧把 UserController/RoleController/SysMenuController/TokenController 的对应写接口从 `@RequiresSuper` 降级为 `@RequiresPermission`（提权类操作——分配角色、重置密码、改用户类型、分配权限、`is_super` 变更、权限定义 CRUD、表结构写——**仍保持超管专属**）；③ 建立 `sys_permission.parent_id` 层级（动作码挂到同资源 `:view` 下，共 19 条子权限）；④ `sys_menu` 仪表盘行接线 `permission='monitor:view'`（其接口本就要求该权限，此前菜单可见但非超管打不开） | 执行 |
| 20260930005 | `V20260930005__role_permission_baseline.sql` | **权限配置收口（二）角色基线**：① 清空超管角色的 `sys_role_permission`（超管语义由 `is_super=1` 表达，绑定行不参与判定，仅误导运维）；② 重置 `USER` 角色为通用只读基线 `monitor:view` + `statistics:view` + `log:view`，移除历史种子留下的 `system:{permission,role,token,schema,menu}:view`、`plugin:view`、`sequence:view`、`system:{config,dict}:view` 等敏感视图越权；③ 不向任何角色授予插件业务权限与 `:edit` 写权限（保持默认拒绝，由管理员在角色权限页勾选） | 执行 |
| 20260930006 | `V20260930006__permission_type_dict_fix.sql` | **修复：`permission_type` 字典实际未落库**。20260930002 硬编码了 `id=911`，而该 id 已被 20260914006 的 `qt_source_report_result` 占用（数据行 9110/9111 同理被占），于是 `ON CONFLICT DO NOTHING` **静默跳过**（Flyway 仍记 success），后续 5 条数据行又因取不到 `dict_type_id` 而全部落空——前端权限管理页「类型」列回退成裸码值。本脚本改按 `MAX(id)+1` 动态取号补齐 5 个码值。**新增字典/权限种子脚本不要硬编码主键 id** | 执行 |
| 20261001001 | `V20261001001__permission_code_side_prefix.sql` | **权限码加「端」段**：旧 `域:资源:操作[:范围]` → 新 `端:域:资源:操作[:范围]`（端 ∈ `admin`/`user`/`all`，与接口路径三层前缀一一对应）。**原地改写** permission_code（id 不变，故 `sys_role_permission` 关联自动继续有效），同时给 `sys_menu.permission` 加同样的前缀（否则菜单整片消失）。⚠️ **破坏性重命名**：必须与代码字面量同一次部署生效，否则注册器会把旧码当缺失重新插回（见 20261001004） | 执行 |
| 20261001003 | `V20261001003__menu_type_dict.sql` | 菜单类型登记数据字典（`menu_type`：0目录 1菜单 2按钮），供 `sys_menu.typ` 走字典渲染。**注意**：与 `permission_type`（1..5）是两套独立编码，差一位，勿混用 | 执行 |
| 20261001004 | `V20261001004__permission_cleanup_legacy_codes.sql` | 清理「端前缀迁移」期间被注册器重新插回的旧码（无前缀 + 无角色引用）。记录了一个真实时序陷阱：迁移先于代码生效时，旧代码启动会补插一批无引用孤儿行（id ≥ 1000001），使权限管理页条目翻倍 | 执行 |
| 20261001005 | `V20261001005__app_user_role_and_permissions.sql` | 新增 App 端默认角色 `APP_USER`（`is_super=0`，持有全部 `user:` 前缀权限），并回填所有 `user_type='APP'` 存量用户。后续新增 `user:` 权限由 `AppUserRoleInitializer` 启动时自动补授，无需再写迁移；管理员可移除（移除后该用户 App 端接口 403，属预期） | 执行 |
| 20261001006 | `V20261001006__cleanup_orphan_unprefixed_permissions.sql` | 再次清理无端前缀孤儿权限。与 20261001004 删除条件**完全一致**（无前缀 + 无角色引用），作为幂等收尾：任何未来的混合态部署都能在下次启动时自动收敛干净 | 执行 |
| 20261001007 | `V20261001007__notice_channel_platform_multi.sql` | 通知渠道 `sys_notice.channel` 值域对齐统计平台并支持多选（逗号分隔，如 `app-android,app-ios`；`all`=不限）。旧值 `app`→`app-android,app-ios`、`pc`→`app-windows` 存量迁移，老客户端继续识别旧值。iOS 字典行用 `COALESCE(MAX(id),0)+1` + `NOT EXISTS` 取号（初版写死 9123 会撞 20261001003 的 menu_type 行、必然失败；修正发生在**部署前**，该版本从未应用到任何库，本地开发库跑的已是修正版） | 执行 |
| 20261001008 | `V20261001008__daka_unique_and_stat_error_composite_index.sql` | ① `qt_user_daka` 建 `(uid,data)` 唯一索引（先清存量重复行，堵住并发双签到/积分翻倍）；② 统计错误表补 `(fingerprint,occur_time)` 复合索引并退役被其左前缀覆盖的旧单列 `idx_stat_error_fingerprint`。①整段带 `to_regclass` 守卫：全新空库（init.sql 流程 / `astral.plugins.qt.enabled=false`）下 Flyway 先于 `QtSchemaInitializer` 执行、`qt_user_daka` 尚不存在，此时跳过，唯一索引由 `qt-schema.sql` 的 `IF NOT EXISTS` 兜底。⚠️ 本地开发库若曾应用**初版** V08（2026-09-30 18:33 前后启动过、当时文件尚无守卫段），需 `flyway repair` 或删除 history 中 20261001008 行让其幂等重跑 | 执行 |
| 20261001009 | `V20261001009__app_user_revoke_data_permissions.sql` | **修复：APP_USER 误持范围权限**。20261001005 按 `user:` 前缀全量授权未排除 `type=5`（DATA），端前缀重命名后 `user:qt:update:channel:beta` / `user:qt:source:channel:beta` 被批发给所有 App 用户（测试版全员可见）。本脚本收回 APP_USER 名下全部 DATA 授权；配套 `syncPermissions()` 改为只授 `type=API` 并每次启动收回 DATA。⚠️ 与该代码**同一次部署** | 执行 |

## 命名规范

```
V{yyyyMMddNNN}__{下划线小写描述}.sql    例：V20260915001__add_user_avatar.sql
```

- 版本号 = **当天日期（yyyyMMdd）+ 当日三位序号（001 起）**；按 Flyway 数值比较**严格递增**，
  新脚本取「今天日期 + 当日已有最大序号 +1」；
- **只增不改**：Flyway 对已应用脚本做校验和（checksum）比对，已发布文件一经修改，
  下次启动会因 checksum 不一致直接失败——改历史脚本等于拒绝启动，这是刻意的防漂移机制；
- 尽量写成幂等语句（`IF NOT EXISTS` / `ON CONFLICT DO NOTHING`），降低排障成本；
- 破坏性操作（删列/改类型/清数据）先在本地验证，并在脚本头部注释写明影响；
- 真实凭据不进脚本。

| 20261001010 | `V20261001010__admin_console_hardening.sql` | 管理端硬化批次：① `stat_error_log` 增加来源列（服务端自身 500 也登记，此前只收客户端上报）；② `sys_user` 增加安全列（TOTP 二次验证 / 首登强制改密 / 封禁理由）等 | 执行 |
| 20261002001 | `V20261002001__mail_scene_registry.sql` | 邮件模板按 `scene`（事件码）× channel 绑定，唯一索引 + 存量模板回填 scene | 执行 |
| 20261002002 | `V20261002002__notify_channel_failclosed.sql` | 通知渠道 fail-closed 收口 | 执行 |
| 20261002003 | `V20261002003__sms_channel.sql` | 短信渠道（provider/template/log 表 + 字典 + 权限） | 执行 |
| 20261002004 | `V20261002004__inapp_notice.sql` | 阶段③过渡表 `sys_announcement` / `sys_notify_inapp`（**已被 20261002006 废弃删除**） | 执行 |
| 20261002005 | `V20261002005__notify_rule.sql` | 事件订阅规则表 `sys_notify_rule` | 执行 |
| 20261002006 | `V20261002006__unify_notice.sql` | 阶段⑤统一通知存储：`sys_notice` 增 `read_time`/`scene` 列 + `idx_sys_notice_user_read`；废弃 `sys_announcement` 并释放其序列/字典；菜单「邮箱管理」更名「消息中心」 | 执行 |
| 20261002007 | `V20261002007__feedback_rule_notify.sql` | 阶段⑥：反馈插件 5 个通知规则化，种子 5 模板 + 5 规则 | 执行 |
| 20261006001 | `V20261006001__qt_source_artifact_dict.sql` | 音源包产物路径字典 | 执行 |
| 20261007001 | `V20261007001__storage_file_upload_id_unique.sql` | `sys_storage_file.upload_id` 建唯一索引，堵住并发重复登记（两条登记路径都是「先查后插」，原普通索引在数据库层不设防）。先清理存量重复：同一 `upload_id` 保留 `id` 最大的一行，其余置 `upload_id=NULL` + `status='DELETED'`（**不产生远端删除任务**——重复行指向同一远端对象，误删会让保留行变死链）。配套代码 `StorageFileMapper#lockUploadKey` 取 `pg_advisory_xact_lock` 串行化同一 uploadId 的幂等检查 | 执行 |
| 20261008001 | `V20261008001__platform_linux_macos.sql` | 平台字典新增 Linux(`app-linux`) / macOS(`app-macos`) 与更新类型 1104/1105（qt-pc 由 Windows 单平台扩为三平台）：① `stat_platform` 加两行 sort4/5 并把 web 顺延 sort6；② `qt_update_platform` 加 `1104`/`1105`；③ `notice_channel` 加两行 sort4/5 并把 web→6、all→7。三处一律 `MAX(id)+ROW_NUMBER()` 动态取号 + `dict_type_id+dict_value` 的 `NOT EXISTS` 守卫（写死 id 的教训见 20261001007 / 20260930006）。配套代码侧 `QtAppUpdate`/`QtSourceRelease`/`ClientHeaders`/`NoticeChannel`/`NoticeConstants` 与前端兜底文案表已同批放开 | 执行 |
| 20261009001 | `V20261009001__platform_harmony.sql` | 平台字典新增 HarmonyOS(`app-harmony` / 更新类型 `1106`)。鸿蒙是自研的第二份平台实现（AVPlayer + AVSession + AUDIO_PLAYBACK 长时任务），不是安卓换皮，故需独立平台号；1101–1105 已满，取 1106。① **列宽**：`sys_notice.channel` 与 `sys_notify_rule.platform` 由 `VARCHAR(64)` 抬到 `VARCHAR(96)`——逗号分隔全选拼接从 55 涨到 67 字符，超 64 会让 PostgreSQL 直接抛 `22001`（不静默截断），且两处 `ALTER` 用 `to_regclass` 判表存在（`sys_notice` 由 feedback 插件的 `@PostConstruct` 初始化器建表，晚于 Flyway，全新空库上裸 `ALTER` 会让迁移失败）；② `stat_platform` 加 `app-harmony` sort6、web→7；③ `qt_update_platform` 加 `1106` sort6；④ `notice_channel` 加 `app-harmony` sort6、web→7、all→8。配套代码侧 `QtAppUpdate.TYPE_HARMONY`、`QtSourceRelease.PLATFORM_HARMONY`、`ClientHeaders.UT_HARMONY`、`NoticeConstants.CHANNEL_HARMONY`、`NoticeChannel.PLATFORMS`（`MAX_STORED_LENGTH` 64→96）、`NotifyRuleController.KNOWN_PLATFORMS` 与前端兜底文案表已同批放开；表结构元数据 `sys_notice.json` / `sys_notify_rule.json` 的 `length` 同步改为 96，`feedback-schema.sql`（feedback 插件建表口径）亦已改为 `VARCHAR(96)` | 执行 |
| 20261010001 | `V20261010001__update_artifact_arch.sql` | 版本更新「一版本多产物」（UPDATE_ARTIFACT_DESIGN）：Windows 三架构 / macOS 双架构下同一 versionCode 只能存一条 `download_url`，x86/arm64 会拿到 x64 包并在 MD5 校验失败。下载字段下沉到子表 `qt_app_update_artifact`（由 `QtSchemaInitializer` 幂等建表，见 `qt-schema.sql`），本脚本只补架构字典 `qt_update_arch`（x64/x86/arm64，留空=不限）。同样 `MAX(id)+ROW_NUMBER()` 动态取号 + `dict_type_id+dict_value` 的 `NOT EXISTS` 守卫；插件表由 Initializer 建、晚于 Flyway，故本脚本不涉及 DDL | 执行 |
| 20261010002 | `V20261010002__update_artifact_backfill.sql` | 同上改造的**数据面**：把主表 `qt_app_update` 的历史单产物回填成 `qt_app_update_artifact` 一行（只迁「主表有地址 + 产物表零行」的版本，`NOT EXISTS` 守卫可重复执行；`platform`=主表 `type`，`arch` 留空=不限架构，`sort=0`）。不回填则后台编辑该版本时看不到任何产物行，而 `PUT /updates/{id}/artifacts` 是**全量覆盖**语义，一点保存就把历史地址清掉。**本脚本自带 `CREATE TABLE IF NOT EXISTS`（DDL 与 `qt-schema.sql`:45-59 一致）**——插件表由 Initializer 建且晚于 Flyway，不先建表就 INSERT 会让迁移失败并阻断启动；Initializer 随后执行同一句只是 no-op（故这两处是同一份定义的两个入口，改列须同步）。`id` 显式取 `MAX(id)+ROW_NUMBER()`（落预留段内）并按规范把 `sequence_segment.max_value` 抬到 `MAX(id)+1000`；`to_regclass('qt_app_update')` 判表存在，全新空库跳过回填 | 执行 |
| 20261011001 | `V20261011001__qt_update_platforms.sql` | 版本更新改「一行多平台」（与公告 `sys_notice.channel` 同款）：`qt_app_update` 加 `platforms VARCHAR(64) NOT NULL DEFAULT ''`（逗号分隔平台号 `1101,1106`），存量 `type` 单值平移到 `platforms` 后 **DROP COLUMN `type`**（旧列 NOT NULL 且被 `(type, version_code)` 索引覆盖，无法原地加宽，只能建新列→平移→删旧列），索引换成 `idx_qt_update_version (version_code, channel)`。⚠️ **破坏性删列**，代码侧 `QtAppUpdate` 的 `TYPE_*` 常量与 `isSupportedType()` 同批改为 `PLATFORM_*` / `isSupportedPlatform()` + `platforms` CSV 工具方法，**必须同一次部署**；`qt-pc`/`qt-uniappx` 契约不变（仍送单值 `type`，服务端在 `platforms` 里做包含判断）。平台匹配一律在 Java 侧精确拆分，**禁用 SQL LIKE**（平台号互为子串会误命中）。整段带 `to_regclass('qt_app_update')` 守卫：插件表由 Initializer 建、晚于 Flyway，全新空库跳过、由 `qt-schema.sql` 的新结构直接建 `platforms`。`platforms` 空值兜底 `1101` 只为「半途执行过」的库收口，否则 `SET NOT NULL` 会阻断启动 | 执行 |
| 20261018001 | `V20261018001__user_role_change_notify.sql` | 用户角色变更站内信：种 `userRolesChangedInapp` 模板 + 默认启用规则，只通知角色发生变更的用户，全部平台可见 | 执行 |
| 20261018002 | `V20261018002__plugin_menu_directory.sql` | 「插件管理」一级节点改为纯目录，原插件列表页迁为同名二级菜单（保留原目录 ID，已有子菜单继续挂在原节点下） | 执行 |
| 20261018003 | `V20261018003__storage_file_manager_dict.sql` | 文件管理筛选项改由字典提供（`storage_file_category` / `storage_file_sort`），不调整存储对象与既有文件标识 | 执行 |
| 20261019001 | `V20261019001__ai_dict.sql` | AI 模块数据字典（`ai_agent_type` / `ai_agent_status` 等），前端下拉不得硬编码 | 执行 |
| 20261019002 | `V20261019002__ai_schema.sql` | AI 模块表结构（Flyway 迁移版，与 `ai-schema.sql` 定义一致）；主键由全局序列填充，不设自增 | 执行 |
| 20261019003 | `V20261019003__qt_update_version_info_widen.sql` | 发版公告 `qt_app_update.version_info` 由 `VARCHAR(512)` 加宽到 `VARCHAR(5000)`：公告已是 HTML 富文本（整页 ~2.6K 字符），512 直接报 `22001 value too long`，后台发布一直「系统错误」。`to_regclass` 守卫（插件表由 Initializer 建、晚于 Flyway，全新空库跳过，`qt-schema.sql` 建表口径已同步为 `VARCHAR(5000)`）+ `qt_app_update.json` 的 `length` 同批改 5000 | 执行 |
| 20261020001 | `V20261020001__notice_read_seconds_terms_version.sql` | `sys_notice` 增 `read_seconds BIGINT`（开屏弹窗读秒，NULL/0=不读秒）与 `terms_version VARCHAR(32)`（条款版本号）。用途：把 qt-pc 首次启动的免责声明/开源通知从硬编码改成后台下发——判定「这条公告是免责声明」的唯一依据是 `terms_version` 非空（不新增 `scene` 常量，避免牵连 `NotifyEventRegistry` 里反馈回复通知的全平台规则）；`terms_version` 一变客户端就重新弹一次。两列都可空、纯增列。**必须用 `to_regclass('sys_notice')` 守卫**：该表由 feedback 插件 `@PostConstruct` 初始化器建（`feedback-schema.sql`），**晚于 Flyway**，全新空库上裸 `ALTER` 会 `relation does not exist` 并阻断启动，而 `ADD COLUMN IF NOT EXISTS` 只对「列」幂等、不管「表不存在」；表缺失时跳过是安全的（`feedback-schema.sql` 的 CREATE 已是带两列的新结构）。`sys_notice.json` 同批加两字段 | 执行 |
| 20261022001 | `V20261022001__cms_dict.sql` | 内容管理（CMS）数据字典（`cms_content_status` / `cms_comment_status` 等），前端下拉不得硬编码 | 执行 |
| 20261024001 | `V20261024001__cms_private_share_dict.sql` | CMS 新增「私密」内容状态 + 分享目标类型字典（`dict_code` 守卫 + `(dict_type_id, dict_value)` 幂等） | 执行 |
| 20261027001 | `V20261027001__sys_notice_to_host.sql` | **站内通知表建表权收归宿主**：承接通知表、索引和注释，宿主与插件共享 `astral-dao` 实体/mapper。更早通知增量的空库缺表问题已由 `beforeEachMigrate__ensure_sys_notice.sql` 兼容处理；所有历史版本与校验和保持不变。 | 执行 |
| 20261027002 | `V20261027002__notice_type_announce_notice.sql` | **通知类型三值收敛为两值**：`notice_type` 字典保留 `announce`（公告）并新增 `notice`（通知，sort 2），把 `feedback`(id=131)/`request`(id=132) 置 `status=0`（禁用而非删除，存量行值不变、历史数据仍可解释）。`sys_notice.notice_type` 的存量 `feedback`/`request` 行**不做 UPDATE**——服务端查询按 `notice_type IN ('notice','feedback','request')` 兼容、前端渲染把非 `announce` 一律显示「通知」。种子按 `COALESCE(MAX(id),0)+ROW_NUMBER()` 取号 + `dict_type_id+dict_value` 的 `NOT EXISTS` 守卫；`notice_type` 字典的 id 段与 `sequence_segment` 高水位同批抬高 | 执行 |

## 新增一个变更的流程

1. 本地写好 `V{yyyyMMddNNN}__xxx.sql` 并验证（本地库跑一次启动即应用）；
2. 提交仓库；
3. 部署发布时**无需任何手工数据库操作**——backend 启动时 Flyway 自动应用。

## 查看已应用版本

```sql
SELECT installed_rank, version, description, success, installed_on
FROM astral.flyway_schema_history ORDER BY installed_rank;
```

## 与旧机制的关系（历史说明）

- 2026-09 起迁移机制为 Flyway（本目录）；
- 更早的手工机制（`sql/migrations/V*.sql` + 人工登记 `schema_migrations`）已移除：
  原 V1-V4 合并为本目录 `V20260914001__init.sql`（存量库基线化、不再执行），原 V5 重新编号为 20260914003，
  旧跟踪表由 V2 脚本在存量库上删除；
- 插件自建表（qt/feedback 的 `*SchemaInitializer` 启动幂等建表）不受 Flyway 影响，维持原样
  （例外：`sys_notice` 已于 `V20261027001` 收归宿主建表，feedback 初始化器不再创建/改它）；
  注意：插件 Initializer 是 `@PostConstruct`，**晚于 Flyway**，因此任何动到插件表的迁移都必须先判表存在
  （`IF to_regclass('...') IS NULL THEN RETURN;`，见 `V20261001008`），否则全新空库会因表不存在启动中止；
- `spring.sql.init.mode: never` 维持不变，避免任何双轨执行。

| 20261028001 | `V20261028001__message_template_channel_merge.sql` | **消息模板合并**：邮箱模板 / 站内信模板 / 短信模板 → 一套「消息模板」（事件 × 渠道 + 模板明细），为管理端「消息模板」页提供统一数据源 | 执行 |
| 20261028002 | `V20261028002__notify_delivery_dicts.sql` | 消息模板/通知规则枚举字典化（`notify_delivery_channel` 等）；只补字典，不动 `sys_mail_template` / `sys_sms_template` / `sys_notify_rule` 数据 | 执行 |
| 20261028003 | `V20261028003__admin_enum_dicts.sql` | 管理端剩余写死枚举全部字典化（`user_type` 等），前端不再硬编码「值→文案」映射 | 执行 |
| 20261029001 | `V20261029001__notify_rule_channel_split.sql` | **通知规则三表拆分**：`sys_notify_rule`（事件级规则）→ `sys_notify_rule_channel`（渠道明细：template_id / daily_limit / platform）→ `sys_notify_rule_recipient`（收件人 FIXED / PAYLOAD_FIELD / ROLE）。同一事件可建多条规则、每条规则可挂多渠道多收件人；旧单表 `channel` / `template_id` / `recipient` 数据迁移后删除 | 执行 |
| 20261029002 | `V20261029002__notify_rule_dicts.sql` | 通知规则拆分配套字典：投递渠道 / 收件人类型 / 限额口径（只补字典，幂等） | 执行 |
| 20261029003 | `V20261029003__notice_sender.sql` | `sys_notice` 补「来源标识」列 `sender`——站内信已是通用投递渠道（反馈/告警/账号安全/AI 都会发），来源改由发送方在事件定义里显式声明，消息中心与统计不再靠事件码前缀猜发送方 | 执行 |
| 20261029004 | `V20261029004__drop_mail_plugin_auth.sql` | **删除「插件发信授权」整套**（表 `sys_mail_plugin_auth` + 权限码）——授权入口 `MailService.send(pluginId,…)` / `SmsService.send(pluginId,…)` 已全仓零调用，发信改由通知规则决定渠道 | 执行 |
| 20261029005 | `V20261029005__menu_message_statistics.sql` | 菜单数据修正：「邮箱统计」→「消息统计」，路径 `/dashboard/system/mail/log` → `/dashboard/system/message/statistics`（侧边栏渲染的是 `sys_menu` 表，只改前端代码不生效） | 执行 |
| 20261029006 | `V20261029006__notice_type_personal_fix.sql` | 「用户角色变更 / 系统告警 / 找回密码验证码」历史站内信 `notice_type` 由 `announce` 改回 `notice`（事件定义 `NotifyEventRegistry` 已同批修正）；手工新建公告不受影响 | 执行 |

## 2026-11 审阅修复增量

| 版本 | 作用 |
|---|---|
| 20261107001 / 07002 | 工具调用来源与执行配置 plan hash |
| 20261108001 | 请求执行租约、工具结果身份、分阶段用量与额度账本 |
| 20261108002 / 08003 | 存储持久计数与旧上传票据，独立全局序列 |
| 20261108004 | 知识检索索引和一次性归一评分 |
| 20261108005 / 08006 / 08007 | 用量/工具人工核对及状态字典 |
| 20261108008 | 知识任务持久游标、活动任务索引与默认状态；无游标的旧未完成任务转失败供显式重试 |

## 2026-12 轻听推荐

| 版本 | 文件 | 作用 |
|---|---|---|
| 20261208001 | `V20261208001__qt_recommendation.sql` | 共享推荐曲库、收听事件、用户画像、推荐结果与规则表 |
| 20261208002 | `V20261208002__qt_recommendation_dictionaries.sql` | 推荐平台与曲风相关字典 |
| 20261208003 | `V20261208003__qt_recommendation_bodian_platform.sql` | 新增波点音源推荐平台 |
| 20261208004 | `V20261208004__qt_recommendation_tastes.sql` | 用户口味偏好与推荐缓存字段 |
| 20261208005 | `V20261208005__qt_recommendation_migu_qishui_platforms.sql` | 新增咪咕与汽水音源推荐平台 |
| 20261208006 | `V20261208006__qt_recommendation_signal_confidence.sql` | 推荐特征信号置信度字段 |
| 20261211001 | `V20261211001__qt_recommend_anonymous_uploads_and_covers.sql` | 支持匿名共享曲库上报（独立事件/资格/按设备隔离证据表）、歌曲封面、Discogs 曲风标签字典补充与空标签歌曲软归档（`catalog_active` + 局部索引），并通过现有任务模块登记每六小时分批归档已完成分析且无推荐标签的共享歌曲 |

已经发布的历史迁移文件和校验和不修改。`beforeEachMigrate__ensure_sys_notice.sql` 在正式迁移锁内补齐历史通知表前置依赖；`HistoricalSeedCompatibilityCallback` 只对三个精确匹配的历史种子语句执行等价纠偏，替换失败仍中止事务。

PostgreSQL 启动由 `PostgresMigrationStrategy` 在调用 Flyway 前获取按 schema/history 表区分的事务 advisory lock，覆盖空库检查、自动baseline与整条迁移链，避免两个实例同时首次启动时空历史表竞态。最多等待锁5分钟，失败直接中止启动；独立连接事务在完成/异常时回滚释放锁。连接池需能提供该锁连接及Flyway自己的连接。其他数据库不使用PostgreSQL锁；当前运行库仍是PostgreSQL。

插件auto-schema与08008使用相同的一次性cursor安装条件：从旧表转换失败任务；已由另一入口升级的durable任务保留当前状态和游标。不得每次启动无条件把RUNNING重置为FAILED。
