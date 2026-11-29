-- Additional v5.1 control-plane dictionaries and installation resource defaults.
-- Existing limits, labels, disabled entries and leased ID segments are preserved.
DO $seeds$
DECLARE
    item RECORD;
    target_table TEXT;
    type_id BIGINT;
    type_next BIGINT;
    data_next BIGINT;
    resource_next BIGINT;
    table_max BIGINT;
    i INTEGER;
BEGIN
    LOCK TABLE sys_dict_type, sys_dict_data, job_resource IN SHARE ROW EXCLUSIVE MODE;
    INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step, version)
    SELECT key, 1, 1000000, 1000000, 1000, 0
    FROM unnest(ARRAY['job_resource_id','sys_dict_data_id','sys_dict_type_id']) AS keys(key)
    ORDER BY key
    ON CONFLICT (biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment
    WHERE biz_key IN ('job_resource_id','sys_dict_data_id','sys_dict_type_id')
    ORDER BY biz_key FOR UPDATE;

    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_type_id')) INTO type_next FROM sys_dict_type;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id')) INTO data_next FROM sys_dict_data;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='job_resource_id')) INTO resource_next FROM job_resource;

    FOR item IN SELECT * FROM (VALUES
        ('job_calendar_date_action','任务日历日期规则',ARRAY['ALLOW','DENY'],ARRAY['允许执行','禁止执行']),
        ('job_event_delivery_state','任务通知投递状态',ARRAY['PENDING','IN_FLIGHT','SUCCEEDED','FAILED_RETRYABLE','FAILED_FINAL','DELIVERY_UNKNOWN','SKIPPED'],ARRAY['待投递','投递中','已成功','等待重试','最终失败','结果待核','已跳过']),
        ('job_resource_kind','任务资源类型',ARRAY['HTTP','BROWSER','ACCOUNT','SITE','ORIGIN'],ARRAY['HTTP执行','浏览器执行','账号','站点','来源']),
        ('job_resolve_resolution','任务人工确认结论',ARRAY['CONFIRMED_SUCCESS','CONFIRMED_NOT_DONE'],ARRAY['确认已完成','确认未发生']),
        ('job_snapshot_mode','任务快照来源',ARRAY['SOURCE','LATEST'],ARRAY['原执行快照','最新配置']),
        ('job_reconcile_mode','任务核验模式',ARRAY['AUTO','MANUAL'],ARRAY['自动核验','人工核验']),
        ('job_actor_type','任务操作主体',ARRAY['ADMIN','SYSTEM'],ARRAY['管理员','系统']),
        ('job_node_state','任务节点状态',ARRAY['ACTIVE','STOPPED'],ARRAY['运行中','已停止'])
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

    -- These are conservative installation defaults, not capacity acceptance results.
    FOR item IN SELECT * FROM (VALUES
        ('global:http','HTTP',24), ('global:browser','BROWSER',4),
        ('global:reconcile:http','HTTP',4), ('global:reconcile:browser','BROWSER',2)
    ) AS resources(key,kind,capacity)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM job_resource WHERE resource_key=item.key) THEN
            resource_next := resource_next + 1;
            INSERT INTO job_resource(id,resource_key,kind,max_concurrent,enabled,version,create_time,update_time)
            VALUES(resource_next,item.key,item.kind,item.capacity,true,1,
                CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
        END IF;
    END LOOP;

    FOREACH target_table IN ARRAY ARRAY['job_resource','sys_dict_data','sys_dict_type'] LOOP
        EXECUTE format('SELECT COALESCE(MAX(id),0) FROM %I',target_table) INTO table_max;
        UPDATE sequence_segment
        SET max_value=table_max+GREATEST(step,1),
            version=COALESCE(version,0)+1, update_time=CURRENT_TIMESTAMP
        WHERE biz_key=target_table||'_id' AND max_value < table_max+GREATEST(step,1);
    END LOOP;
END
$seeds$;
