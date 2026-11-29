-- v5.1 provider adapter and operational display dictionaries.
-- Reserve IDs above both stored rows and leased sequence high-water marks.
DO $seeds$
DECLARE
    item RECORD;
    type_id BIGINT;
    type_next BIGINT;
    data_next BIGINT;
    target_table TEXT;
    table_max BIGINT;
    i INTEGER;
BEGIN
    LOCK TABLE sys_dict_type, sys_dict_data IN SHARE ROW EXCLUSIVE MODE;
    INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step, version)
    SELECT key, 1, 1000000, 1000000, 1000, 0
    FROM unnest(ARRAY['sys_dict_data_id','sys_dict_type_id']) AS keys(key)
    ORDER BY key ON CONFLICT (biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment WHERE biz_key IN ('sys_dict_data_id','sys_dict_type_id')
    ORDER BY biz_key FOR UPDATE;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_type_id')) INTO type_next FROM sys_dict_type;
    SELECT GREATEST(COALESCE(MAX(id),0),
        (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id')) INTO data_next FROM sys_dict_data;
    FOR item IN SELECT * FROM (VALUES
        ('checkin_provider_adapter_type','签到授权提供者适配器',ARRAY['RFC8628'],ARRAY['标准设备授权（RFC 8628）']),
        ('job_event_delivery_kind','任务事件投递类型',ARRAY['NOTIFY','DEPENDENCY'],ARRAY['通知','任务依赖']),
        ('job_node_state','任务节点状态',ARRAY['OFFLINE'],ARRAY['心跳超时'])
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
    FOREACH target_table IN ARRAY ARRAY['sys_dict_data','sys_dict_type'] LOOP
        EXECUTE format('SELECT COALESCE(MAX(id),0) FROM %I',target_table) INTO table_max;
        UPDATE sequence_segment SET max_value=table_max+GREATEST(step,1),
            version=COALESCE(version,0)+1,update_time=CURRENT_TIMESTAMP
        WHERE biz_key=target_table||'_id' AND max_value<table_max+GREATEST(step,1);
    END LOOP;
END
$seeds$;
