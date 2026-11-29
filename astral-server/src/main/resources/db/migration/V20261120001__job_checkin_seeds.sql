-- v5.1 dictionaries, permission catalog and host task-center navigation.
-- One DO statement is atomic even when replayed outside Flyway's transaction.
-- Do not seed a static checkin menu: CheckinPlugin contributes its navigation only
-- while enabled. Preserve plugin state/configuration and all role assignments.
DO $seeds$
DECLARE
    item RECORD;
    target_table TEXT;
    type_id BIGINT;
    type_next BIGINT;
    data_next BIGINT;
    permission_next BIGINT;
    menu_next BIGINT;
    table_max BIGINT;
    i INTEGER;
BEGIN
    -- Serialize business-key checks, including tables without a unique business key.
    -- Fixed table order; cached runtime IDs remain usable after these locks release.
    LOCK TABLE sys_dict_type, sys_dict_data, sys_permission, sys_menu IN SHARE ROW EXCLUSIVE MODE;

    -- Materialize absent rows before locking them (an empty SELECT FOR UPDATE is not a lock).
    INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step, version)
    SELECT key, 1, 1000000, 1000000, 1000, 0
    FROM unnest(ARRAY['sys_dict_data_id','sys_dict_type_id','sys_menu_id','sys_permission_id']) AS keys(key)
    ORDER BY key
    ON CONFLICT (biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment
    WHERE biz_key IN ('sys_dict_data_id','sys_dict_type_id','sys_menu_id','sys_permission_id')
    ORDER BY biz_key FOR UPDATE;

    -- max_value includes every segment already leased by any node, even unused buffers.
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_type_id')) INTO type_next FROM sys_dict_type;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id')) INTO data_next FROM sys_dict_data;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_permission_id')) INTO permission_next FROM sys_permission;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_menu_id')) INTO menu_next FROM sys_menu;

    -- Values are stable API codes; labels are defaults only. Existing custom labels,
    -- ordering and disabled entries are deliberately retained.
    FOR item IN SELECT * FROM (VALUES
        ('job_definition_status','任务状态',ARRAY['DRAFT','ACTIVE','PAUSED','ARCHIVED'],ARRAY['草稿','已启用','已暂停','已归档']),
        ('job_trigger_status','触发器状态',ARRAY['ACTIVE','PAUSED','COMPLETED','ARCHIVED'],ARRAY['已启用','已暂停','已完成','已归档']),
        ('job_trigger_type','触发器类型',ARRAY['CRON','FIXED_RATE','FIXED_DELAY','DAILY_WINDOW','ONCE','DEPENDENCY'],ARRAY['Cron表达式','固定频率','固定延迟','每日窗口','单次','依赖任务']),
        ('job_execution_state','执行实例状态',ARRAY['SCHEDULED','READY','RUNNING','RETRY_WAIT','WAITING_AUTH','BLOCKED','UNKNOWN','SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED'],ARRAY['待调度','待领取','执行中','等待重试','等待授权','已阻挡','结果待核','已成功','已失败','已超时','已取消','已跳过']),
        ('job_attempt_state','执行尝试状态',ARRAY['RUNNING','SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','LOST','UNKNOWN'],ARRAY['执行中','已成功','已失败','已超时','已取消','已失联','结果待核']),
        ('job_attempt_kind','执行尝试类型',ARRAY['EXECUTE','RECONCILE'],ARRAY['执行','只读核验']),
        ('job_concurrency_policy','任务并发策略',ARRAY['SERIAL','SKIP_IF_RUNNING','PARALLEL','REPLACE'],ARRAY['串行排队','运行中跳过','并行执行','替换旧实例']),
        ('job_misfire_policy','错过触发策略',ARRAY['SKIP','FIRE_ONCE','CATCH_UP'],ARRAY['跳过','合并触发一次','有界补跑']),
        ('job_retry_strategy','重试退避策略',ARRAY['FIXED','LINEAR','EXPONENTIAL'],ARRAY['固定间隔','线性退避','指数退避']),
        ('job_circuit_state','熔断状态',ARRAY['CLOSED','OPEN','HALF_OPEN'],ARRAY['已关闭','已熔断','半开探测']),
        ('job_node_state','任务节点状态',ARRAY['ONLINE','DRAINING','OFFLINE'],ARRAY['在线','排空中','离线']),
        ('job_log_state','执行日志状态',ARRAY['OPEN','CLOSED','INCOMPLETE'],ARRAY['记录中','已完整关闭','存在缺口']),
        ('job_log_level','执行日志级别',ARRAY['DEBUG','INFO','WARN','ERROR'],ARRAY['调试','信息','警告','错误']),
        ('job_retention_mode','任务保留模式',ARRAY['INHERIT','FOREVER','DAYS'],ARRAY['继承配置','永久保留','指定天数']),
        ('job_boolean','任务布尔选项',ARRAY['true','false'],ARRAY['是','否']),
        ('job_permit_state','资源额度状态',ARRAY['ACTIVE','QUARANTINED','RELEASED'],ARRAY['占用中','已隔离','已释放']),
        ('job_artifact_state','执行附件状态',ARRAY['UPLOADING','AVAILABLE','FAILED','DELETING','DELETED'],ARRAY['上传中','可用','失败','删除中','已删除']),
        ('job_command_state','操作回执状态',ARRAY['PENDING','DONE','FAILED'],ARRAY['处理中','已完成','已失败']),
        ('job_wait_kind','执行等待类型',ARRAY['NONE','SCHEDULE','RETRY'],ARRAY['无等待','等待计划','等待重试']),
        ('job_dedup_kind','执行去重类型',ARRAY['SCHEDULE','DEPENDENCY','MANUAL'],ARRAY['计划触发','依赖触发','人工触发']),
        ('job_error_category','任务错误类别',ARRAY['TRANSIENT_BEFORE_SEND','RATE_LIMITED','AUTH_REQUIRED','CONFIGURATION','TEMPLATE_CHANGED','REMOTE_REJECTED','EFFECT_UNKNOWN','CANCEL_REQUESTED'],ARRAY['发送前临时错误','远端限流','需要授权','配置错误','模板已变化','远端拒绝','副作用待核','请求取消']),
        ('checkin_auth_type','签到授权方式',ARRAY['COOKIE_IMPORT','DEVICE_CODE'],ARRAY['导入Cookie','设备码授权']),
        ('checkin_auth_state','签到授权状态',ARRAY['CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING','VERIFIED','DENIED','EXPIRED','CANCELLED','FAILED'],ARRAY['已创建','等待确认','提供方已授权','交换本站会话中','已验证','已拒绝','已过期','已取消','已失败']),
        ('checkin_session_health','签到会话健康',ARRAY['UNVERIFIED','VALID','EXPIRED','REVOKED','CREDENTIAL_UNAVAILABLE'],ARRAY['未验证','有效','已过期','已撤销','凭据不可用']),
        ('checkin_executor_type','签到执行器类型',ARRAY['HTTP','BROWSER'],ARRAY['HTTP请求','浏览器']),
        ('checkin_template_type','签到模板类型',ARRAY['LOGIN_REWARD','RELOGIN_REWARD','BUTTON_REWARD'],ARRAY['登录奖励','重新登录奖励','按钮签到奖励']),
        ('checkin_workflow_state','签到工作流状态',ARRAY['DRAFT','PUBLISHED','REVOKED'],ARRAY['草稿','已发布','已撤销']),
        ('checkin_daily_result_status','签到每日成果状态',ARRAY['VERIFIED_SUCCESS','VERIFIED_ALREADY_DONE'],ARRAY['已验证签到成功','已验证当日已签到']),
        ('checkin_proxy_health_state','签到代理健康状态',ARRAY['UNKNOWN','HEALTHY','UNHEALTHY','DISABLED'],ARRAY['未知','健康','不健康','已停用']),
        ('checkin_proxy_strategy','签到代理选择策略',ARRAY['ROUND_ROBIN','WEIGHTED_RANDOM'],ARRAY['轮询','加权随机']),
        ('checkin_proxy_sticky_scope','签到代理粘性范围',ARRAY['EXECUTION','SESSION'],ARRAY['执行实例','持久会话']),
        ('checkin_proxy_lease_scope','签到代理租约范围',ARRAY['AUTH','EXECUTION','SESSION'],ARRAY['授权尝试','执行实例','持久会话']),
        ('checkin_proxy_lease_state','签到代理租约状态',ARRAY['ACTIVE','QUARANTINED','RELEASED'],ARRAY['使用中','已隔离','已释放']),
        ('checkin_step_type','签到步骤类型',ARRAY['REQUEST','NAVIGATE','FILL','CLICK','WAIT_FOR','EXTRACT','ASSERT','SET_VARIABLE','BRANCH','CLEAR_SITE_SESSION'],ARRAY['发送请求','访问页面','填写表单','点击元素','等待条件','提取数据','断言验证','设置变量','条件分支','清理本站会话']),
        ('checkin_step_effect','签到步骤副作用',ARRAY['READ_ONLY','IDEMPOTENT_WRITE','NON_IDEMPOTENT_WRITE'],ARRAY['只读','幂等写入','非幂等写入']),
        ('checkin_step_on_failure','签到步骤失败策略',ARRAY['ABORT','CONTINUE'],ARRAY['终止','继续']),
        ('checkin_cookie_same_site','Cookie同站策略',ARRAY['STRICT','LAX','NONE'],ARRAY['严格','宽松','不限制']),
        ('checkin_boolean','签到布尔选项',ARRAY['true','false'],ARRAY['是','否']),
        ('checkin_device_flow_availability','设备码授权可用性',ARRAY['NOT_CONFIGURED','DISABLED','MISSING_PROVIDER_CAPABILITY','MISSING_TARGET_BRIDGE','ROUTING_UNAVAILABLE','TRANSPORT_UNAVAILABLE'],ARRAY['未配置','已停用','提供方能力缺失','本站会话桥接缺失','路由不可用','传输不可用'])
    ) AS definitions(code,name,vals,labels)
    LOOP
        SELECT id INTO type_id FROM sys_dict_type WHERE dict_code=item.code;
        IF type_id IS NULL THEN
            type_next := type_next + 1;
            type_id := type_next;
            INSERT INTO sys_dict_type(id,dict_code,dict_name,status) VALUES(type_id,item.code,item.name,1);
        END IF;
        FOR i IN 1..cardinality(item.vals) LOOP
            IF NOT EXISTS (SELECT 1 FROM sys_dict_data WHERE dict_type_id=type_id AND dict_value=item.vals[i]) THEN
                data_next := data_next + 1;
                INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
                VALUES(data_next,type_id,item.vals[i],item.labels[i],i,1);
            END IF;
        END LOOP;
    END LOOP;

    -- Same API type/domain/parent convention as PermissionRegistry; never grant roles here.
    FOR item IN SELECT * FROM (VALUES
        ('admin:job:definition:view','查看任务定义'),('admin:job:definition:edit','编辑任务定义'),
        ('admin:job:trigger:view','查看任务触发器'),('admin:job:trigger:edit','编辑任务触发器'),
        ('admin:job:execution:view','查看任务执行'),('admin:job:execution:execute','执行任务'),
        ('admin:job:execution:cancel','取消任务执行'),('admin:job:execution:reconcile','核验任务执行'),
        ('admin:job:calendar:view','查看任务日历'),('admin:job:calendar:edit','编辑任务日历'),
        ('admin:job:circuit:view','查看任务熔断'),('admin:job:circuit:edit','编辑任务熔断'),
        ('admin:job:monitor:view','查看任务监控'),('admin:job:config:view','查看任务配置'),
        ('admin:job:config:edit','编辑任务配置'),('admin:job:audit:view','查看任务审计'),
        ('admin:job:notification:replay','重投任务通知'),
        ('admin:checkin:site:view','查看签到站点'),('admin:checkin:site:edit','编辑签到站点'),
        ('admin:checkin:account:view','查看签到账号'),('admin:checkin:account:edit','编辑签到账号'),
        ('admin:checkin:workflow:view','查看签到工作流'),('admin:checkin:workflow:edit','编辑签到工作流'),
        ('admin:checkin:credential:edit','编辑签到凭据'),('admin:checkin:run:view','查看签到执行'),
        ('admin:checkin:run:execute','执行签到'),('admin:checkin:run:reconcile','核验签到结果'),
        ('admin:checkin:artifact:view','查看签到附件'),('admin:checkin:provider:view','查看签到授权提供方'),
        ('admin:checkin:provider:edit','编辑签到授权提供方'),('admin:checkin:proxy:view','查看签到代理'),
        ('admin:checkin:proxy:edit','编辑签到代理')
    ) AS permissions(code,name)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM sys_permission WHERE permission_code=item.code) THEN
            permission_next := permission_next + 1;
            INSERT INTO sys_permission(id,permission_code,permission_name,domain,parent_id,type,sort,status)
            VALUES(permission_next,item.code,item.name,split_part(item.code,':',2),0,4,0,1);
        END IF;
    END LOOP;

    IF NOT EXISTS (SELECT 1 FROM sys_menu WHERE path='/dashboard/job') THEN
        menu_next := menu_next + 1;
        INSERT INTO sys_menu(id,parent_id,name,icon,path,permission,sort,visible,type)
        VALUES(menu_next,0,'任务中心','CalendarClock','/dashboard/job','admin:job:definition:view',75,1,1);
    END IF;

    -- Bump version with the boundary: an allocator that read the old max/version
    -- before our lock must fail its CAS rather than return a segment containing seeds.
    FOREACH target_table IN ARRAY ARRAY['sys_dict_data','sys_dict_type','sys_menu','sys_permission'] LOOP
        EXECUTE format('SELECT COALESCE(MAX(id),0) FROM %I',target_table) INTO table_max;
        UPDATE sequence_segment
        SET max_value=table_max+GREATEST(step,1),
            version=COALESCE(version,0)+1, update_time=CURRENT_TIMESTAMP
        WHERE biz_key=target_table||'_id' AND max_value < table_max+GREATEST(step,1);
    END LOOP;
END
$seeds$;
