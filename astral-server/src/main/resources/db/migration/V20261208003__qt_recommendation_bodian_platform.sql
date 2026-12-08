-- Initial dictionary data only. Recommendation services discover enabled platforms at request time.
DO $seed$
DECLARE
    type_id BIGINT;
    next_id BIGINT;
BEGIN
    LOCK TABLE sys_dict_data IN SHARE ROW EXCLUSIVE MODE;
    SELECT id INTO STRICT type_id FROM sys_dict_type WHERE dict_code='qt_rec_platform';
    INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step, version)
    VALUES ('sys_dict_data_id', 1, 1000000, 1000000, 1000, 0)
    ON CONFLICT (biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment WHERE biz_key='sys_dict_data_id' FOR UPDATE;
    IF NOT EXISTS (SELECT 1 FROM sys_dict_data WHERE dict_type_id=type_id AND dict_value='bd') THEN
        SELECT GREATEST(COALESCE(MAX(id),0),
            (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id')) + 1
        INTO next_id FROM sys_dict_data;
        INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
        VALUES (next_id,type_id,'bd','波点',6,1);
        UPDATE sequence_segment SET max_value=next_id+GREATEST(step,1),
            version=COALESCE(version,0)+1,update_time=CURRENT_TIMESTAMP
        WHERE biz_key='sys_dict_data_id';
    END IF;
END
$seed$;
