ALTER TABLE checkin_proxy_group ADD COLUMN archived_at TIMESTAMP;
ALTER TABLE checkin_proxy_node ADD COLUMN archived_at TIMESTAMP,
    ADD COLUMN remark VARCHAR(512), ADD COLUMN last_probe_code VARCHAR(64);
ALTER TABLE checkin_proxy_lease ADD COLUMN first_used_at TIMESTAMP;

CREATE INDEX idx_checkin_proxy_node_group ON checkin_proxy_node(group_id, id);
CREATE INDEX idx_checkin_proxy_lease_node_state ON checkin_proxy_lease(node_id, state);
CREATE INDEX idx_checkin_proxy_lease_group_state ON checkin_proxy_lease(group_id, state);
CREATE INDEX idx_checkin_proxy_lease_account_state ON checkin_proxy_lease(account_id, state);
CREATE INDEX idx_checkin_proxy_lease_state_expiry ON checkin_proxy_lease(state, expires_at, id);

-- Registration follows the v5.1 seed lock order and sequence high-water protocol.
LOCK TABLE sys_dict_type, sys_dict_data IN SHARE ROW EXCLUSIVE MODE;
SELECT id FROM sequence_segment
WHERE biz_key IN ('sys_dict_type_id','sys_dict_data_id') ORDER BY biz_key FOR UPDATE;
WITH allocate AS (
    SELECT GREATEST((SELECT COALESCE(MAX(id),0) FROM sys_dict_type),
        (SELECT COALESCE(MAX(max_value),0) FROM sequence_segment WHERE biz_key='sys_dict_type_id'))+1 AS id)
INSERT INTO sys_dict_type(id,dict_code,dict_name,status)
SELECT id,'checkin_proxy_scheme','签到代理协议',1 FROM allocate
WHERE NOT EXISTS (SELECT 1 FROM sys_dict_type WHERE dict_code='checkin_proxy_scheme');

WITH wanted(value,label,sort) AS (VALUES ('HTTP','HTTP CONNECT',1), ('HTTPS','HTTPS CONNECT',2)),
     missing AS (
        SELECT t.id AS type_id, w.* FROM sys_dict_type t CROSS JOIN wanted w
        WHERE t.dict_code='checkin_proxy_scheme' AND NOT EXISTS (
           SELECT 1 FROM sys_dict_data d WHERE d.dict_type_id=t.id AND d.dict_value=w.value))
INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status)
SELECT GREATEST((SELECT COALESCE(MAX(id),0) FROM sys_dict_data),
       (SELECT COALESCE(MAX(max_value),0) FROM sequence_segment WHERE biz_key='sys_dict_data_id'))
       +ROW_NUMBER() OVER (ORDER BY sort),
       type_id,value,label,sort,1 FROM missing;

UPDATE sequence_segment s SET max_value=water.max_id+GREATEST(s.step,1),
    version=COALESCE(s.version,0)+1, update_time=CURRENT_TIMESTAMP
FROM (SELECT 'sys_dict_type_id' AS biz_key, COALESCE(MAX(id),0) AS max_id FROM sys_dict_type
      UNION ALL SELECT 'sys_dict_data_id', COALESCE(MAX(id),0) FROM sys_dict_data) water
WHERE s.biz_key=water.biz_key AND s.max_value<water.max_id+GREATEST(s.step,1);
