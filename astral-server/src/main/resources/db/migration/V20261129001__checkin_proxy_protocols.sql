ALTER TABLE checkin_proxy_node ADD COLUMN protocol_config_cipher TEXT;

LOCK TABLE sys_dict_type, sys_dict_data IN SHARE ROW EXCLUSIVE MODE;
SELECT id FROM sequence_segment
WHERE biz_key='sys_dict_data_id' ORDER BY biz_key FOR UPDATE;

WITH wanted(value,label,sort) AS (VALUES ('SOCKS5','SOCKS5',3), ('VLESS','VLESS',4)),
     missing AS (
        SELECT t.id AS type_id, w.* FROM sys_dict_type t CROSS JOIN wanted w
        WHERE t.dict_code='checkin_proxy_scheme' AND NOT EXISTS (
           SELECT 1 FROM sys_dict_data d WHERE d.dict_type_id=t.id AND d.dict_value=w.value))
INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
SELECT GREATEST((SELECT COALESCE(MAX(id),0) FROM sys_dict_data),
       (SELECT COALESCE(MAX(max_value),0) FROM sequence_segment WHERE biz_key='sys_dict_data_id'))
       +ROW_NUMBER() OVER (ORDER BY sort),
       type_id,value,label,sort,1 FROM missing;

UPDATE sequence_segment SET
    max_value=(SELECT COALESCE(MAX(id),0) FROM sys_dict_data)+GREATEST(step,1),
    version=COALESCE(version,0)+1, update_time=CURRENT_TIMESTAMP
WHERE biz_key='sys_dict_data_id'
    AND max_value<(SELECT COALESCE(MAX(id),0) FROM sys_dict_data)+GREATEST(step,1);
