-- Shared recommendation display dictionaries; IDs remain stable wire identifiers.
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
        ('qt_rec_label','推荐多维标签',ARRAY['pop','ballad','rock','metal','punk','indie','electronic','dance','lofi','ambient','hiphop','rnb','soul','funk','folk','country','guofeng','acg','jazz','blues','reggae','latin','classical','soundtrack','instrumental'],ARRAY['流行','抒情','摇滚','金属','朋克','独立','电子','舞曲','Lo-Fi','氛围','说唱','R&B','灵魂乐','放克','民谣','乡村','古风','二次元','爵士','蓝调','雷鬼','拉丁','古典','影视原声','纯音乐']),
        ('qt_rec_platform','推荐音源平台',ARRAY['qq','wyy','kg','kw','bili'],ARRAY['QQ音乐','网易云','酷狗','酷我','哔哩哔哩']),
        ('qt_rec_energy','推荐能量分类',ARRAY['unknown','calm','moderate','energetic'],ARRAY['未知','平静','适中','高能']),
        ('qt_rec_tempo','推荐速度分类',ARRAY['unknown','slow','mid','fast'],ARRAY['未知','慢速','中速','快速']),
        ('qt_rec_reason','推荐原因',ARRAY['taste','co_listen','popular','explore'],ARRAY['兴趣相似','共同收听','全站热门','探索发现']),
        ('qt_rec_mood','推荐氛围',ARRAY['unknown','healing','melancholic','upbeat','intense','chill'],ARRAY['未知','治愈','伤感','轻快','高能','松弛']),
        ('qt_rec_source','推荐特征来源',ARRAY['tag','model','dsp','text_hint','unknown'],ARRAY['原始标签','模型','声学计算','文字线索','未知'])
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
