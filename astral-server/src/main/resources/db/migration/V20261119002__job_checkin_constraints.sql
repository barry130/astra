-- v5.1 managed constraints. Kept separate from portable, schema-generated CREATE statements.
ALTER TABLE job_resource ALTER COLUMN tokens TYPE NUMERIC(20,6);
ALTER TABLE checkin_site ADD CONSTRAINT ck_checkin_site_proxy
    CHECK (default_use_proxy_pool = (default_proxy_group_id IS NOT NULL));
ALTER TABLE checkin_account ADD CONSTRAINT ck_checkin_account_proxy
    CHECK (use_proxy_pool = (proxy_group_id IS NOT NULL));
ALTER TABLE checkin_daily_result ADD CONSTRAINT ck_checkin_daily_status
    CHECK (status IN ('VERIFIED_SUCCESS', 'VERIFIED_ALREADY_DONE'));
ALTER TABLE checkin_proxy_lease ADD CONSTRAINT ck_checkin_proxy_lease_scope_refs CHECK (
    (scope = 'AUTH' AND auth_attempt_id IS NOT NULL AND execution_id IS NULL AND session_generation IS NULL
        AND scope_ref = auth_attempt_id::text)
    OR (scope = 'EXECUTION' AND execution_id IS NOT NULL AND auth_attempt_id IS NULL AND session_generation IS NULL
        AND scope_ref = execution_id::text)
    OR (scope = 'SESSION' AND session_generation IS NOT NULL AND session_generation >= 0
        AND execution_id IS NULL AND auth_attempt_id IS NULL
        AND scope_ref = account_id::text || ':' || session_generation::text)
);

-- Read the final transaction image. INSERT(account), INSERT(definition), UPDATE(account) may be
-- separate statements, but neither an unbound account nor a reverse mismatch may survive COMMIT.
CREATE FUNCTION checkin_assert_definition_binding(definition_key bigint) RETURNS void
LANGUAGE plpgsql AS $binding$
DECLARE
    definition_row job_definition%ROWTYPE;
    account_row checkin_account%ROWTYPE;
BEGIN
    SELECT * INTO definition_row FROM job_definition WHERE id = definition_key FOR SHARE;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    SELECT * INTO account_row FROM checkin_account WHERE job_definition_id = definition_key FOR SHARE;
    IF NOT FOUND THEN
        IF definition_row.owner_namespace = 'checkin' THEN
            RAISE EXCEPTION 'Checkin definition must bind exactly one account'
                USING ERRCODE = '23514', CONSTRAINT = 'ct_job_definition_checkin_binding';
        END IF;
        RETURN;
    END IF;
    IF definition_row.owner_namespace IS DISTINCT FROM 'checkin'
        OR definition_row.handler_type IS DISTINCT FROM 'CHECKIN'
        OR definition_row.job_code IS DISTINCT FROM 'account:' || account_row.id::text
        OR (definition_row.params_json::jsonb ->> 'accountId') IS DISTINCT FROM account_row.id::text THEN
        RAISE EXCEPTION 'Checkin account and definition binding do not match'
            USING ERRCODE = '23514', CONSTRAINT = 'ct_checkin_account_job_binding';
    END IF;
END;
$binding$;

CREATE FUNCTION checkin_account_binding_constraint() RETURNS trigger
LANGUAGE plpgsql AS $account_binding$
DECLARE
    account_key bigint;
    definition_key bigint;
BEGIN
    account_key := CASE WHEN TG_OP = 'DELETE' THEN OLD.id ELSE NEW.id END;
    SELECT job_definition_id INTO definition_key FROM checkin_account WHERE id = account_key;
    IF FOUND THEN
        IF definition_key IS NULL THEN
            RAISE EXCEPTION 'Checkin account must bind a job definition before commit'
                USING ERRCODE = '23514', CONSTRAINT = 'ct_checkin_account_job_binding';
        END IF;
        PERFORM checkin_assert_definition_binding(definition_key);
    END IF;
    IF TG_OP <> 'INSERT' AND OLD.job_definition_id IS NOT NULL THEN
        PERFORM checkin_assert_definition_binding(OLD.job_definition_id);
    END IF;
    RETURN NULL;
END;
$account_binding$;

CREATE FUNCTION checkin_definition_binding_constraint() RETURNS trigger
LANGUAGE plpgsql AS $definition_binding$
BEGIN
    PERFORM checkin_assert_definition_binding(CASE WHEN TG_OP = 'DELETE' THEN OLD.id ELSE NEW.id END);
    RETURN NULL;
END;
$definition_binding$;

CREATE CONSTRAINT TRIGGER ct_checkin_account_job_binding
    AFTER INSERT OR UPDATE OR DELETE ON checkin_account
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION checkin_account_binding_constraint();
CREATE CONSTRAINT TRIGGER ct_job_definition_checkin_binding
    AFTER INSERT OR UPDATE OR DELETE ON job_definition
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION checkin_definition_binding_constraint();

-- Current configuration links restrict physical deletion. History uses nullable links where
-- immutable execution references/snapshots allow it to outlive the detailed execution.
ALTER TABLE checkin_account ADD CONSTRAINT fk_checkin_account_job
    FOREIGN KEY (job_definition_id) REFERENCES job_definition(id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE checkin_account ADD CONSTRAINT fk_checkin_account_site
    FOREIGN KEY (site_id) REFERENCES checkin_site(id) ON DELETE RESTRICT;
ALTER TABLE checkin_account ADD CONSTRAINT fk_checkin_account_provider
    FOREIGN KEY (provider_id) REFERENCES checkin_provider(id) ON DELETE RESTRICT;
ALTER TABLE checkin_account ADD CONSTRAINT fk_checkin_account_proxy
    FOREIGN KEY (proxy_group_id) REFERENCES checkin_proxy_group(id) ON DELETE RESTRICT;
ALTER TABLE checkin_site ADD CONSTRAINT fk_checkin_site_proxy
    FOREIGN KEY (default_proxy_group_id) REFERENCES checkin_proxy_group(id) ON DELETE RESTRICT;
ALTER TABLE checkin_site ADD CONSTRAINT fk_checkin_site_workflow
    FOREIGN KEY (published_workflow_id) REFERENCES checkin_workflow_version(id) ON DELETE RESTRICT;
ALTER TABLE checkin_workflow_version ADD CONSTRAINT fk_checkin_workflow_site
    FOREIGN KEY (site_id) REFERENCES checkin_site(id) ON DELETE RESTRICT;
ALTER TABLE checkin_auth_attempt ADD CONSTRAINT fk_checkin_auth_account
    FOREIGN KEY (account_id) REFERENCES checkin_account(id) ON DELETE RESTRICT;
ALTER TABLE checkin_proxy_node ADD CONSTRAINT fk_checkin_proxy_node_group
    FOREIGN KEY (group_id) REFERENCES checkin_proxy_group(id) ON DELETE RESTRICT;
ALTER TABLE checkin_proxy_lease ADD CONSTRAINT fk_checkin_proxy_lease_account
    FOREIGN KEY (account_id) REFERENCES checkin_account(id) ON DELETE RESTRICT;
ALTER TABLE checkin_proxy_lease ADD CONSTRAINT fk_checkin_proxy_lease_group
    FOREIGN KEY (group_id) REFERENCES checkin_proxy_group(id) ON DELETE RESTRICT;
ALTER TABLE checkin_proxy_lease ADD CONSTRAINT fk_checkin_proxy_lease_node
    FOREIGN KEY (node_id) REFERENCES checkin_proxy_node(id) ON DELETE RESTRICT;
ALTER TABLE checkin_proxy_lease ADD CONSTRAINT fk_checkin_proxy_lease_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE RESTRICT;
ALTER TABLE checkin_proxy_lease ADD CONSTRAINT fk_checkin_proxy_lease_auth
    FOREIGN KEY (auth_attempt_id) REFERENCES checkin_auth_attempt(id) ON DELETE RESTRICT;
ALTER TABLE checkin_operation ADD CONSTRAINT fk_checkin_operation_account
    FOREIGN KEY (account_id) REFERENCES checkin_account(id) ON DELETE RESTRICT;
ALTER TABLE checkin_operation ADD CONSTRAINT fk_checkin_operation_site
    FOREIGN KEY (site_id) REFERENCES checkin_site(id) ON DELETE RESTRICT;
ALTER TABLE checkin_operation ADD CONSTRAINT fk_checkin_operation_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE SET NULL;
ALTER TABLE checkin_operation ADD CONSTRAINT fk_checkin_operation_proxy
    FOREIGN KEY (proxy_lease_id) REFERENCES checkin_proxy_lease(id) ON DELETE SET NULL;
ALTER TABLE checkin_daily_result ADD CONSTRAINT fk_checkin_daily_account
    FOREIGN KEY (account_id) REFERENCES checkin_account(id) ON DELETE RESTRICT;
ALTER TABLE checkin_daily_result ADD CONSTRAINT fk_checkin_daily_site
    FOREIGN KEY (site_id) REFERENCES checkin_site(id) ON DELETE RESTRICT;
ALTER TABLE checkin_daily_result ADD CONSTRAINT fk_checkin_daily_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE SET NULL;
ALTER TABLE checkin_daily_result ADD CONSTRAINT fk_checkin_daily_operation
    FOREIGN KEY (operation_id) REFERENCES checkin_operation(operation_id) ON DELETE SET NULL;
ALTER TABLE job_trigger ADD CONSTRAINT fk_job_trigger_definition
    FOREIGN KEY (definition_id) REFERENCES job_definition(id) ON DELETE RESTRICT;
ALTER TABLE job_trigger ADD CONSTRAINT fk_job_trigger_upstream
    FOREIGN KEY (upstream_definition_id) REFERENCES job_definition(id) ON DELETE RESTRICT;
ALTER TABLE job_trigger ADD CONSTRAINT fk_job_trigger_calendar
    FOREIGN KEY (calendar_id) REFERENCES job_calendar(id) ON DELETE RESTRICT;
ALTER TABLE job_calendar_date ADD CONSTRAINT fk_job_calendar_date_calendar
    FOREIGN KEY (calendar_id) REFERENCES job_calendar(id) ON DELETE RESTRICT;
ALTER TABLE job_dependency_subscription ADD CONSTRAINT fk_job_subscription_trigger
    FOREIGN KEY (trigger_id) REFERENCES job_trigger(id) ON DELETE RESTRICT;
ALTER TABLE job_dependency_subscription ADD CONSTRAINT fk_job_subscription_upstream
    FOREIGN KEY (upstream_definition_id) REFERENCES job_definition(id) ON DELETE RESTRICT;
ALTER TABLE job_execution ADD CONSTRAINT fk_job_execution_definition
    FOREIGN KEY (definition_id) REFERENCES job_definition(id) ON DELETE RESTRICT;
ALTER TABLE job_execution ADD CONSTRAINT fk_job_execution_trigger
    FOREIGN KEY (trigger_id) REFERENCES job_trigger(id) ON DELETE SET NULL;
ALTER TABLE job_execution ADD CONSTRAINT fk_job_execution_retry
    FOREIGN KEY (retry_of_execution_id) REFERENCES job_execution(id) ON DELETE SET NULL;
ALTER TABLE job_attempt ADD CONSTRAINT fk_job_attempt_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE RESTRICT;
ALTER TABLE job_permit ADD CONSTRAINT fk_job_permit_resource
    FOREIGN KEY (resource_id) REFERENCES job_resource(id) ON DELETE RESTRICT;
ALTER TABLE job_permit ADD CONSTRAINT fk_job_permit_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE RESTRICT;
ALTER TABLE job_permit ADD CONSTRAINT fk_job_permit_attempt
    FOREIGN KEY (attempt_id) REFERENCES job_attempt(id) ON DELETE RESTRICT;
ALTER TABLE job_artifact ADD CONSTRAINT fk_job_artifact_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE RESTRICT;
ALTER TABLE job_artifact ADD CONSTRAINT fk_job_artifact_attempt
    FOREIGN KEY (attempt_id) REFERENCES job_attempt(id) ON DELETE RESTRICT;
ALTER TABLE job_run_log ADD CONSTRAINT fk_job_log_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE RESTRICT;
ALTER TABLE job_run_log ADD CONSTRAINT fk_job_log_attempt
    FOREIGN KEY (attempt_id) REFERENCES job_attempt(id) ON DELETE SET NULL;
ALTER TABLE job_run_log ADD CONSTRAINT fk_job_log_artifact
    FOREIGN KEY (artifact_id) REFERENCES job_artifact(id) ON DELETE SET NULL;
ALTER TABLE job_dedup ADD CONSTRAINT fk_job_dedup_execution
    FOREIGN KEY (execution_id) REFERENCES job_execution(id) ON DELETE SET NULL;
ALTER TABLE job_event_delivery ADD CONSTRAINT fk_job_delivery_event
    FOREIGN KEY (event_id) REFERENCES job_outbox(event_id) ON DELETE RESTRICT;
