-- Artist identity is conservative: trim and lowercase each original array member; never split AC/DC or aliases.
-- Expression GIN indexes are maintained by Flyway, like the existing tags_json index (no entity column change).
CREATE FUNCTION qt_rec_artist_keys(artists TEXT) RETURNS JSONB
LANGUAGE SQL IMMUTABLE PARALLEL SAFE AS $function$
    SELECT COALESCE(jsonb_agg(DISTINCT lower(btrim(a.value)))
                    FILTER (WHERE btrim(a.value)<>''), '[]'::jsonb)
    FROM jsonb_array_elements_text(COALESCE(artists,'[]')::jsonb) a(value)
$function$;

CREATE INDEX idx_qt_rec_song_artists ON qt_rec_song USING gin (qt_rec_artist_keys(artists_json));

DO $seed$
DECLARE
    type_id BIGINT;
    next_id BIGINT;
    entry RECORD;
BEGIN
    LOCK TABLE sys_dict_data IN SHARE ROW EXCLUSIVE MODE;
    SELECT id INTO STRICT type_id FROM sys_dict_type WHERE dict_code='qt_rec_reason';
    INSERT INTO sequence_segment (biz_key,min_value,max_value,current_max_value,step,version)
    VALUES ('sys_dict_data_id',1,1000000,1000000,1000,0) ON CONFLICT (biz_key) DO NOTHING;
    PERFORM id FROM sequence_segment WHERE biz_key='sys_dict_data_id' FOR UPDATE;
    FOR entry IN SELECT * FROM (VALUES ('favorite','收藏偏好',5),('familiar_artist','常听歌手',6)) AS v(value,label,sort)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM sys_dict_data WHERE dict_type_id=type_id AND dict_value=entry.value) THEN
            SELECT GREATEST(COALESCE(MAX(id),0),
                (SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id')) + 1
            INTO next_id FROM sys_dict_data;
            INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
            VALUES (next_id,type_id,entry.value,entry.label,entry.sort,1);
            UPDATE sequence_segment SET max_value=next_id+GREATEST(step,1),
                version=COALESCE(version,0)+1,update_time=CURRENT_TIMESTAMP
            WHERE biz_key='sys_dict_data_id';
        END IF;
    END LOOP;
END
$seed$;
