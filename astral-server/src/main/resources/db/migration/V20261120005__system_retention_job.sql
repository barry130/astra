-- Registered internal cleanup; dispatcher remains globally disabled until the administrator enables it.
DO $retention_seed$
DECLARE
    definition_key BIGINT;
    trigger_key BIGINT;
    type_key BIGINT;
    data_key BIGINT;
    existing_handler TEXT;
    target_table TEXT;
    table_max BIGINT;
    due_at TIMESTAMP;
BEGIN
    LOCK TABLE sys_dict_type,sys_dict_data,job_definition,job_trigger IN SHARE ROW EXCLUSIVE MODE;
    INSERT INTO sequence_segment(biz_key,min_value,max_value,current_max_value,step,version)
    SELECT key,1,1000000,1000000,1000,0 FROM unnest(ARRAY['sys_dict_type_id','sys_dict_data_id','job_definition_id','job_trigger_id']) AS keys(key)
    ORDER BY key ON CONFLICT(biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment WHERE biz_key IN ('sys_dict_type_id','sys_dict_data_id','job_definition_id','job_trigger_id') ORDER BY biz_key FOR UPDATE;

    SELECT id INTO type_key FROM sys_dict_type WHERE dict_code='job_handler_type';
    IF type_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_type_id'))+1 INTO type_key FROM sys_dict_type;
        INSERT INTO sys_dict_type(id,dict_code,dict_name,status) VALUES(type_key,'job_handler_type','任务处理器类型',1);
    END IF;
    IF NOT EXISTS(SELECT 1 FROM sys_dict_data WHERE dict_type_id=type_key AND dict_value='SYSTEM_RETENTION') THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id'))+1 INTO data_key FROM sys_dict_data;
        INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status) VALUES(data_key,type_key,'SYSTEM_RETENTION','系统保留清理',90,1);
    END IF;

    SELECT id,handler_type INTO definition_key,existing_handler FROM job_definition WHERE owner_namespace='system' AND job_code='system:retention';
    IF definition_key IS NOT NULL AND existing_handler<>'SYSTEM_RETENTION' THEN
        RAISE EXCEPTION 'Reserved retention definition uses a different handler';
    END IF;
    IF definition_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='job_definition_id'))+1 INTO definition_key FROM job_definition;
        INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,priority,max_parallel,concurrency_policy,description,version,create_time,update_time)
        VALUES(definition_key,'system:retention','System retention','system','SYSTEM_RETENTION','ACTIVE','{"mode":"CLEANUP","batchSize":1000}','{}',0,1,'SERIAL','Bounded private artifact, execution and independent ledger retention',1,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
    END IF;
    SELECT id INTO trigger_key FROM job_trigger WHERE definition_id=definition_key AND name='Daily retention';
    IF trigger_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='job_trigger_id'))+1 INTO trigger_key FROM job_trigger;
        due_at:=date_trunc('day',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')+INTERVAL '3 hours 30 minutes';
        IF due_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' THEN due_at:=due_at+INTERVAL '1 day'; END IF;
        INSERT INTO job_trigger(id,definition_id,name,type,status,expression,timezone,misfire_policy,next_fire_at,schedule_version,subscription_version,version,create_time,update_time)
        VALUES(trigger_key,definition_key,'Daily retention','CRON','ACTIVE','0 30 3 * * *','UTC','SKIP',due_at,1,1,1,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
    END IF;
    FOREACH target_table IN ARRAY ARRAY['sys_dict_type','sys_dict_data','job_definition','job_trigger'] LOOP
        EXECUTE format('SELECT COALESCE(MAX(id),0) FROM %I',target_table) INTO table_max;
        UPDATE sequence_segment SET max_value=GREATEST(max_value,table_max+GREATEST(step,1)),version=COALESCE(version,0)+1,update_time=CURRENT_TIMESTAMP
        WHERE biz_key=target_table||'_id';
    END LOOP;
END
$retention_seed$;
