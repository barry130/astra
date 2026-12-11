ALTER TABLE qt_rec_song
    ADD COLUMN pic_url VARCHAR(2048),
    ADD COLUMN catalog_active BOOLEAN NOT NULL DEFAULT TRUE;

CREATE INDEX idx_qt_rec_song_active_popular
    ON qt_rec_song (platform, play_count DESC, id)
    WHERE catalog_active = TRUE;

CREATE INDEX idx_qt_rec_song_active_id
    ON qt_rec_song (id)
    WHERE catalog_active = TRUE;

CREATE INDEX idx_qt_rec_song_active_rule
    ON qt_rec_song (rule_version, id)
    WHERE catalog_active = TRUE;

CREATE INDEX idx_qt_rec_song_empty_tag_archival
    ON qt_rec_song (id)
    WHERE catalog_active = TRUE AND analysis_json IS NOT NULL AND tags_json::jsonb = '[]'::jsonb;

CREATE TABLE qt_rec_anonymous_event (
    installation_id VARCHAR(64) NOT NULL,
    kind VARCHAR(12) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    payload_hash VARCHAR(64) NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (installation_id, kind, event_id)
);
CREATE INDEX idx_qt_rec_anonymous_event_play
    ON qt_rec_anonymous_event (event_id)
    WHERE kind = 'play';

CREATE TABLE qt_rec_anonymous_song (
    installation_id VARCHAR(64) NOT NULL,
    song_id BIGINT NOT NULL REFERENCES qt_rec_song(id) ON DELETE CASCADE,
    play_count BIGINT NOT NULL DEFAULT 1,
    last_played_at BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (installation_id, song_id)
);
CREATE INDEX idx_qt_rec_anonymous_song_song ON qt_rec_anonymous_song (song_id);

CREATE TABLE qt_rec_anonymous_evidence (
    song_id BIGINT NOT NULL REFERENCES qt_rec_song(id) ON DELETE CASCADE,
    installation_id VARCHAR(64) NOT NULL,
    evidence_key VARCHAR(96) NOT NULL,
    analyzed_at BIGINT NOT NULL,
    payload TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (song_id, installation_id, evidence_key)
);
CREATE INDEX idx_qt_rec_anonymous_evidence_recent ON qt_rec_anonymous_evidence (song_id, analyzed_at DESC);

DO $qt_recommend_cleanup_seed$
DECLARE
    definition_key BIGINT;
    trigger_key BIGINT;
    type_key BIGINT;
    label_type_key BIGINT;
    data_key BIGINT;
    label_item RECORD;
    label_sort INTEGER;
    existing_handler TEXT;
    target_table TEXT;
    table_max BIGINT;
    due_at TIMESTAMP;
    now_utc TIMESTAMP := CURRENT_TIMESTAMP AT TIME ZONE 'UTC';
BEGIN
    LOCK TABLE sys_dict_type,sys_dict_data,job_definition,job_trigger IN SHARE ROW EXCLUSIVE MODE;
    INSERT INTO sequence_segment(biz_key,min_value,max_value,current_max_value,step,version)
    SELECT key,1,1000000,1000000,1000,0
    FROM unnest(ARRAY['sys_dict_type_id','sys_dict_data_id','job_definition_id','job_trigger_id']) AS keys(key)
    ORDER BY key ON CONFLICT(biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment
    WHERE biz_key IN ('sys_dict_type_id','sys_dict_data_id','job_definition_id','job_trigger_id')
    ORDER BY biz_key FOR UPDATE;

    SELECT id INTO type_key FROM sys_dict_type WHERE dict_code='job_handler_type';
    IF type_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_type_id'))+1
        INTO type_key FROM sys_dict_type;
        INSERT INTO sys_dict_type(id,dict_code,dict_name,status)
        VALUES(type_key,'job_handler_type','任务处理器类型',1);
    END IF;
    IF NOT EXISTS(SELECT 1 FROM sys_dict_data WHERE dict_type_id=type_key AND dict_value='QT_RECOMMEND_EMPTY_TAG_CLEANUP') THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id'))+1
        INTO data_key FROM sys_dict_data;
        INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
        VALUES(data_key,type_key,'QT_RECOMMEND_EMPTY_TAG_CLEANUP','轻听无标签曲库清理',100,1);
    END IF;

    SELECT id INTO label_type_key FROM sys_dict_type WHERE dict_code='qt_rec_label';
    IF label_type_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_type_id'))+1
        INTO label_type_key FROM sys_dict_type;
        INSERT INTO sys_dict_type(id,dict_code,dict_name,status)
        VALUES(label_type_key,'qt_rec_label','推荐多维标签',1);
    END IF;
    SELECT COALESCE(MAX(dict_sort),0) INTO label_sort FROM sys_dict_data WHERE dict_type_id=label_type_key;
    FOR label_item IN SELECT * FROM (VALUES
        ('brass-military','铜管与军乐'),
        ('children','儿童音乐'),
        ('folk-world-country','民谣 / 世界 / 乡村'),
        ('funk-soul','放克 / 灵魂乐'),
        ('hip-hop','嘻哈 / 说唱'),
        ('non-music','非音乐内容'),
        ('stage-screen','舞台与影视音乐')
    ) AS labels(val,lbl)
    LOOP
        IF NOT EXISTS(SELECT 1 FROM sys_dict_data WHERE dict_type_id=label_type_key AND dict_value=label_item.val) THEN
            SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id'))+1
            INTO data_key FROM sys_dict_data;
            label_sort := label_sort + 1;
            INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
            VALUES(data_key,label_type_key,label_item.val,label_item.lbl,label_sort,1);
        END IF;
    END LOOP;

    SELECT id,handler_type INTO definition_key,existing_handler
    FROM job_definition WHERE owner_namespace='system' AND job_code='system:qt-recommend-empty-tag-cleanup';
    IF definition_key IS NOT NULL AND existing_handler<>'QT_RECOMMEND_EMPTY_TAG_CLEANUP' THEN
        RAISE EXCEPTION 'Reserved recommendation cleanup task uses a different handler';
    END IF;
    IF definition_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='job_definition_id'))+1
        INTO definition_key FROM job_definition;
        INSERT INTO job_definition(
            id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,priority,
            max_parallel,concurrency_policy,description,version,create_time,update_time)
        VALUES(
            definition_key,'system:qt-recommend-empty-tag-cleanup','轻听无标签曲库清理','system',
            'QT_RECOMMEND_EMPTY_TAG_CLEANUP','ACTIVE','{}','{}',0,1,'SERIAL',
            '定期归档已完成分析且没有推荐标签的共享歌曲，分批执行并保留历史与幂等账本',1,
            CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
    END IF;

    SELECT id INTO trigger_key FROM job_trigger WHERE definition_id=definition_key AND name='每六小时清理';
    IF trigger_key IS NULL THEN
        SELECT GREATEST(COALESCE(MAX(id),0),(SELECT max_value FROM sequence_segment WHERE biz_key='job_trigger_id'))+1
        INTO trigger_key FROM job_trigger;
        due_at:=date_trunc('day',now_utc)
            +(floor(extract(hour FROM now_utc)/6)+1)*INTERVAL '6 hours';
        INSERT INTO job_trigger(
            id,definition_id,name,type,status,expression,timezone,misfire_policy,next_fire_at,
            schedule_version,subscription_version,version,create_time,update_time)
        VALUES(
            trigger_key,definition_key,'每六小时清理','CRON','ACTIVE','0 0 */6 * * *','UTC','SKIP',due_at,
            1,1,1,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
    END IF;

    FOREACH target_table IN ARRAY ARRAY['sys_dict_type','sys_dict_data','job_definition','job_trigger'] LOOP
        EXECUTE format('SELECT COALESCE(MAX(id),0) FROM %I',target_table) INTO table_max;
        UPDATE sequence_segment
        SET max_value=GREATEST(max_value,table_max+GREATEST(step,1)),
            version=COALESCE(version,0)+1,update_time=CURRENT_TIMESTAMP
        WHERE biz_key=target_table||'_id';
    END LOOP;
END
$qt_recommend_cleanup_seed$;
