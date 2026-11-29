-- Browser session rotation candidates are encrypted, execution-scoped and never API output.
CREATE TABLE checkin_browser_session_candidate (
    id BIGINT PRIMARY KEY,
    account_id BIGINT NOT NULL,
    definition_id BIGINT NOT NULL,
    execution_id BIGINT NOT NULL,
    attempt_id BIGINT NOT NULL,
    owner_epoch BIGINT NOT NULL,
    source_version BIGINT NOT NULL,
    auth_generation BIGINT NOT NULL,
    session_generation BIGINT NOT NULL,
    cookie_cipher TEXT NOT NULL,
    storage_cipher TEXT NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    create_time TIMESTAMP NOT NULL,
    CONSTRAINT fk_checkin_browser_candidate_account FOREIGN KEY(account_id) REFERENCES checkin_account(id) ON DELETE RESTRICT,
    CONSTRAINT fk_checkin_browser_candidate_execution FOREIGN KEY(execution_id) REFERENCES job_execution(id) ON DELETE CASCADE,
    CONSTRAINT ck_checkin_browser_candidate_epoch CHECK (owner_epoch > 0 AND source_version >= 0 AND auth_generation >= 0 AND session_generation >= 0)
);
CREATE UNIQUE INDEX uk_checkin_browser_candidate_owner ON checkin_browser_session_candidate(execution_id,attempt_id,owner_epoch);
CREATE INDEX idx_checkin_browser_candidate_expiry ON checkin_browser_session_candidate(expires_at,id);
COMMENT ON TABLE checkin_browser_session_candidate IS '浏览器执行凭据加密候选';

-- Preserve all original two-way deferred ownership checks, admitting exactly the site-selected registered executor.
CREATE OR REPLACE FUNCTION checkin_assert_definition_binding(definition_key bigint) RETURNS void
LANGUAGE plpgsql AS $binding$
DECLARE
    definition_row job_definition%ROWTYPE;
    account_row checkin_account%ROWTYPE;
    site_executor varchar(32);
BEGIN
    SELECT * INTO definition_row FROM job_definition WHERE id = definition_key FOR SHARE;
    IF NOT FOUND THEN RETURN; END IF;
    SELECT * INTO account_row FROM checkin_account WHERE job_definition_id = definition_key FOR SHARE;
    IF NOT FOUND THEN
        IF definition_row.owner_namespace = 'checkin' THEN
            RAISE EXCEPTION 'Checkin definition must bind exactly one account'
                USING ERRCODE = '23514', CONSTRAINT = 'ct_job_definition_checkin_binding';
        END IF;
        RETURN;
    END IF;
    SELECT executor_type INTO site_executor FROM checkin_site WHERE id=account_row.site_id;
    IF definition_row.owner_namespace IS DISTINCT FROM 'checkin'
        OR definition_row.handler_type IS DISTINCT FROM (CASE WHEN site_executor='BROWSER' THEN 'CHECKIN_BROWSER' ELSE 'CHECKIN' END)
        OR definition_row.job_code IS DISTINCT FROM 'account:' || account_row.id::text
        OR (definition_row.params_json::jsonb ->> 'accountId') IS DISTINCT FROM account_row.id::text THEN
        RAISE EXCEPTION 'Checkin account and definition binding do not match'
            USING ERRCODE = '23514', CONSTRAINT = 'ct_checkin_account_job_binding';
    END IF;
END;
$binding$;

-- Upgrade previously-created browser drafts atomically; the deferred triggers still validate every final row.
UPDATE job_definition d SET handler_type='CHECKIN_BROWSER'
FROM checkin_account a JOIN checkin_site s ON s.id=a.site_id
WHERE a.job_definition_id=d.id AND d.owner_namespace='checkin' AND d.handler_type='CHECKIN'
  AND s.executor_type='BROWSER' AND d.job_code='account:' || a.id::text
  AND d.params_json::jsonb->>'accountId'=a.id::text;
