ALTER TABLE checkin_proxy_group
    ADD COLUMN subscription_url_cipher TEXT,
    ADD COLUMN subscription_preview_cipher TEXT,
    ADD COLUMN subscription_updated_at TIMESTAMP;
