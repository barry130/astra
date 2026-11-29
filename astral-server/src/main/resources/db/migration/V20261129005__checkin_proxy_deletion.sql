ALTER TABLE checkin_proxy_group ADD COLUMN deleted_at TIMESTAMP;
ALTER TABLE checkin_proxy_node ADD COLUMN deleted_at TIMESTAMP;

DROP INDEX uk_checkin_proxy_group_name;
CREATE UNIQUE INDEX uk_checkin_proxy_group_name ON checkin_proxy_group(name) WHERE deleted_at IS NULL;
