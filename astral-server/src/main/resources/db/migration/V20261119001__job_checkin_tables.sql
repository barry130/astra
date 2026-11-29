-- v5.1 schema baseline. UTC timestamp values are filled by the host handler.

CREATE TABLE IF NOT EXISTS "checkin_account" (
    "id" BIGINT PRIMARY KEY,
    "site_id" BIGINT NOT NULL,
    "label" VARCHAR(128) NOT NULL,
    "expected_subject" VARCHAR(256),
    "job_definition_id" BIGINT,
    "auth_type" VARCHAR(32) NOT NULL,
    "provider_id" BIGINT,
    "site_adapter_type" VARCHAR(64) NOT NULL,
    "cookie_jar_cipher" TEXT,
    "browser_storage_cipher" TEXT,
    "access_token_cipher" TEXT,
    "refresh_token_cipher" TEXT,
    "extra_secrets_cipher" TEXT,
    "credential_version" BIGINT NOT NULL DEFAULT 0,
    "session_generation" BIGINT NOT NULL DEFAULT 0,
    "auth_generation" BIGINT NOT NULL DEFAULT 0,
    "token_expires_at" TIMESTAMP,
    "session_health" VARCHAR(32) NOT NULL DEFAULT 'UNVERIFIED',
    "last_verified_at" TIMESTAMP,
    "refresh_owner" VARCHAR(64),
    "refresh_epoch" BIGINT NOT NULL DEFAULT 0,
    "refresh_lease_until" TIMESTAMP,
    "next_refresh_at" TIMESTAMP,
    "use_proxy_pool" BOOLEAN NOT NULL DEFAULT FALSE,
    "proxy_group_id" BIGINT,
    "user_agent" VARCHAR(512),
    "enabled" BOOLEAN NOT NULL DEFAULT FALSE,
    "archived_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_account_site_label" ON "checkin_account"("site_id", "label");
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_account_job_definition" ON "checkin_account"("job_definition_id");

-- 表与字段注释
COMMENT ON TABLE "checkin_account" IS '签到账号与加密凭据';

CREATE TABLE IF NOT EXISTS "checkin_auth_attempt" (
    "id" BIGINT PRIMARY KEY,
    "account_id" BIGINT NOT NULL,
    "generation" BIGINT NOT NULL,
    "kind" VARCHAR(32) NOT NULL,
    "state" VARCHAR(32) NOT NULL,
    "device_code_cipher" TEXT,
    "user_code_cipher" TEXT,
    "candidate_credentials_cipher" TEXT,
    "verification_uri" VARCHAR(2048),
    "expires_at" TIMESTAMP,
    "next_poll_at" TIMESTAMP,
    "poll_interval_seconds" INT,
    "lease_owner" VARCHAR(64),
    "lease_epoch" BIGINT NOT NULL DEFAULT 0,
    "lease_until" TIMESTAMP,
    "base_credential_version" BIGINT NOT NULL,
    "requested_by" BIGINT NOT NULL,
    "failure_code" VARCHAR(64),
    "create_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_auth_account_generation" ON "checkin_auth_attempt"("account_id", "generation");
CREATE INDEX IF NOT EXISTS "idx_checkin_auth_state_poll" ON "checkin_auth_attempt"("state", "next_poll_at", "id");
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_auth_active" ON "checkin_auth_attempt"("account_id") WHERE "state" IN ('CREATED', 'PENDING', 'PROVIDER_AUTHORIZED', 'EXCHANGING');

-- 表与字段注释
COMMENT ON TABLE "checkin_auth_attempt" IS '签到授权尝试';

CREATE TABLE IF NOT EXISTS "checkin_daily_result" (
    "id" BIGINT PRIMARY KEY,
    "site_id" BIGINT NOT NULL,
    "account_id" BIGINT NOT NULL,
    "business_date" DATE NOT NULL,
    "status" VARCHAR(32) NOT NULL,
    "execution_id" BIGINT,
    "execution_ref" VARCHAR(64) NOT NULL,
    "operation_id" VARCHAR(64),
    "remote_subject" VARCHAR(256) NOT NULL,
    "verified_at" TIMESTAMP NOT NULL,
    "expires_at" TIMESTAMP,
    "retention_source" VARCHAR(64) NOT NULL,
    "retention_version" INT NOT NULL,
    "evidence_json" TEXT NOT NULL,
    "reward_summary_json" TEXT,
    "create_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_daily_site_account_date" ON "checkin_daily_result"("site_id", "account_id", "business_date");
CREATE INDEX IF NOT EXISTS "idx_checkin_daily_expires" ON "checkin_daily_result"("expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "checkin_daily_result" IS '目标站已验证的签到日成果';

CREATE TABLE IF NOT EXISTS "checkin_operation" (
    "id" BIGINT PRIMARY KEY,
    "operation_id" VARCHAR(64) NOT NULL,
    "execution_id" BIGINT,
    "execution_ref" VARCHAR(64) NOT NULL,
    "attempt_no" INT NOT NULL,
    "site_id" BIGINT NOT NULL,
    "account_id" BIGINT NOT NULL,
    "credential_version" BIGINT NOT NULL,
    "proxy_lease_id" BIGINT,
    "business_date" DATE NOT NULL,
    "step_id" VARCHAR(96) NOT NULL,
    "effect_type" VARCHAR(32) NOT NULL,
    "state" VARCHAR(32) NOT NULL,
    "request_hash" VARCHAR(64) NOT NULL,
    "remote_reference" VARCHAR(256),
    "evidence_json" TEXT,
    "sent_at" TIMESTAMP,
    "confirmed_at" TIMESTAMP,
    "expires_at" TIMESTAMP,
    "create_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_operation_identity" ON "checkin_operation"("operation_id");
CREATE INDEX IF NOT EXISTS "idx_checkin_operation_account_day_state" ON "checkin_operation"("account_id", "business_date", "state");

-- 表与字段注释
COMMENT ON TABLE "checkin_operation" IS '签到外部动作账本';

CREATE TABLE IF NOT EXISTS "checkin_provider" (
    "id" BIGINT PRIMARY KEY,
    "provider_code" VARCHAR(64) NOT NULL,
    "name" VARCHAR(128) NOT NULL,
    "adapter_type" VARCHAR(64) NOT NULL,
    "issuer" VARCHAR(1024),
    "device_endpoint" VARCHAR(1024),
    "token_endpoint" VARCHAR(1024),
    "revoke_endpoint" VARCHAR(1024),
    "client_id" VARCHAR(256) NOT NULL,
    "client_secret_cipher" TEXT,
    "scopes_json" TEXT NOT NULL,
    "capabilities_json" TEXT NOT NULL,
    "enabled" BOOLEAN NOT NULL DEFAULT FALSE,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_provider_code" ON "checkin_provider"("provider_code");

-- 表与字段注释
COMMENT ON TABLE "checkin_provider" IS '签到授权提供方';

CREATE TABLE IF NOT EXISTS "checkin_proxy_group" (
    "id" BIGINT PRIMARY KEY,
    "name" VARCHAR(128) NOT NULL,
    "strategy" VARCHAR(24) NOT NULL,
    "sticky_scope" VARCHAR(24) NOT NULL,
    "enabled" BOOLEAN NOT NULL DEFAULT FALSE,
    "health_check_url" VARCHAR(2048),
    "health_policy_json" TEXT NOT NULL,
    "selection_cursor" BIGINT NOT NULL DEFAULT 0,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_proxy_group_name" ON "checkin_proxy_group"("name");

-- 表与字段注释
COMMENT ON TABLE "checkin_proxy_group" IS '签到代理分组';

CREATE TABLE IF NOT EXISTS "checkin_proxy_lease" (
    "id" BIGINT PRIMARY KEY,
    "account_id" BIGINT NOT NULL,
    "execution_id" BIGINT,
    "auth_attempt_id" BIGINT,
    "session_generation" BIGINT,
    "group_id" BIGINT NOT NULL,
    "node_id" BIGINT NOT NULL,
    "scope" VARCHAR(24) NOT NULL,
    "scope_ref" VARCHAR(128) NOT NULL,
    "state" VARCHAR(24) NOT NULL,
    "expires_at" TIMESTAMP,
    "last_used_at" TIMESTAMP NOT NULL,
    "create_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_proxy_lease_live_scope" ON "checkin_proxy_lease"("scope", "scope_ref") WHERE "state" IN ('ACTIVE', 'QUARANTINED');

-- 表与字段注释
COMMENT ON TABLE "checkin_proxy_lease" IS '签到代理粘性路由';

CREATE TABLE IF NOT EXISTS "checkin_proxy_node" (
    "id" BIGINT PRIMARY KEY,
    "group_id" BIGINT NOT NULL,
    "scheme" VARCHAR(16) NOT NULL,
    "host" VARCHAR(256) NOT NULL,
    "port" INT NOT NULL,
    "username_cipher" TEXT,
    "password_cipher" TEXT,
    "weight" INT NOT NULL,
    "enabled" BOOLEAN NOT NULL DEFAULT FALSE,
    "health_state" VARCHAR(24) NOT NULL DEFAULT 'UNKNOWN',
    "last_checked_at" TIMESTAMP,
    "next_probe_at" TIMESTAMP,
    "last_latency_ms" INT,
    "consecutive_failures" INT NOT NULL DEFAULT 0,
    "consecutive_successes" INT NOT NULL DEFAULT 0,
    "probe_owner" VARCHAR(64),
    "probe_epoch" BIGINT NOT NULL DEFAULT 0,
    "probe_lease_until" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS "idx_checkin_proxy_node_enabled_probe" ON "checkin_proxy_node"("enabled", "next_probe_at", "id");

-- 表与字段注释
COMMENT ON TABLE "checkin_proxy_node" IS '签到代理节点';

CREATE TABLE IF NOT EXISTS "checkin_site" (
    "id" BIGINT PRIMARY KEY,
    "site_code" VARCHAR(96) NOT NULL,
    "name" VARCHAR(128) NOT NULL,
    "base_url" VARCHAR(1024) NOT NULL,
    "allowed_origins_json" TEXT NOT NULL,
    "template_type" VARCHAR(32) NOT NULL,
    "executor_type" VARCHAR(16) NOT NULL,
    "business_timezone" VARCHAR(64) NOT NULL,
    "day_reset_at" VARCHAR(8) NOT NULL,
    "published_workflow_id" BIGINT,
    "default_job_template_json" TEXT,
    "default_use_proxy_pool" BOOLEAN NOT NULL DEFAULT FALSE,
    "default_proxy_group_id" BIGINT,
    "enabled" BOOLEAN NOT NULL DEFAULT FALSE,
    "archived_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_site_code" ON "checkin_site"("site_code");

-- 表与字段注释
COMMENT ON TABLE "checkin_site" IS '签到站点';

CREATE TABLE IF NOT EXISTS "checkin_workflow_version" (
    "id" BIGINT PRIMARY KEY,
    "site_id" BIGINT NOT NULL,
    "version_no" INT NOT NULL,
    "state" VARCHAR(24) NOT NULL,
    "executor_type" VARCHAR(16) NOT NULL,
    "steps_json" TEXT NOT NULL,
    "input_schema_json" TEXT NOT NULL,
    "capabilities_json" TEXT NOT NULL,
    "content_hash" VARCHAR(64) NOT NULL,
    "published_at" TIMESTAMP,
    "published_by" BIGINT,
    "revoked_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_checkin_workflow_site_version" ON "checkin_workflow_version"("site_id", "version_no");

-- 表与字段注释
COMMENT ON TABLE "checkin_workflow_version" IS '签到工作流版本';

CREATE TABLE IF NOT EXISTS "job_alert_bucket" (
    "id" BIGINT PRIMARY KEY,
    "aggregate_key" VARCHAR(192) NOT NULL,
    "namespace" VARCHAR(64) NOT NULL,
    "event_type" VARCHAR(64) NOT NULL,
    "first_event_id" VARCHAR(64) NOT NULL,
    "opened_at" TIMESTAMP NOT NULL,
    "emit_at" TIMESTAMP NOT NULL,
    "suppressed_count" INT NOT NULL DEFAULT 0,
    "last_event_id" VARCHAR(64) NOT NULL,
    "state" VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_alert_bucket_1" ON "job_alert_bucket"("aggregate_key", "opened_at");
CREATE INDEX IF NOT EXISTS "idx_job_alert_bucket_2" ON "job_alert_bucket"("state", "emit_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_alert_bucket" IS '任务告警聚合';

CREATE TABLE IF NOT EXISTS "job_artifact" (
    "id" BIGINT PRIMARY KEY,
    "artifact_key" VARCHAR(192) NOT NULL,
    "execution_id" BIGINT NOT NULL,
    "attempt_id" BIGINT NOT NULL,
    "owner_namespace" VARCHAR(64) NOT NULL,
    "storage_public_id" VARCHAR(64),
    "upload_ref" VARCHAR(128),
    "object_ref" VARCHAR(512),
    "mime" VARCHAR(128) NOT NULL,
    "size_bytes" BIGINT NOT NULL,
    "sha256" VARCHAR(64) NOT NULL,
    "state" VARCHAR(24) NOT NULL DEFAULT 'UPLOADING',
    "expires_at" TIMESTAMP,
    "next_cleanup_at" TIMESTAMP,
    "cleanup_attempts" INT NOT NULL DEFAULT 0,
    "locator_json" TEXT,
    "delete_owner" VARCHAR(64),
    "delete_epoch" BIGINT NOT NULL DEFAULT 0,
    "delete_lease_until" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_artifact_1" ON "job_artifact"("artifact_key");
CREATE INDEX IF NOT EXISTS "idx_job_artifact_2" ON "job_artifact"("state", "next_cleanup_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_artifact_3" ON "job_artifact"("execution_id", "id");

-- 表与字段注释
COMMENT ON TABLE "job_artifact" IS '任务私有附件';

CREATE TABLE IF NOT EXISTS "job_attempt" (
    "id" BIGINT PRIMARY KEY,
    "execution_id" BIGINT NOT NULL,
    "attempt_no" INT NOT NULL,
    "kind" VARCHAR(16) NOT NULL,
    "owner_id" VARCHAR(64) NOT NULL,
    "owner_epoch" BIGINT NOT NULL,
    "state" VARCHAR(24) NOT NULL,
    "started_at" TIMESTAMP,
    "finished_at" TIMESTAMP,
    "attempt_deadline_at" TIMESTAMP,
    "duration_ms" BIGINT,
    "error_category" VARCHAR(64),
    "error_code" VARCHAR(64),
    "summary" VARCHAR(1000),
    "checkpoint_json" TEXT,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_attempt_1" ON "job_attempt"("execution_id", "attempt_no");
CREATE INDEX IF NOT EXISTS "idx_job_attempt_2" ON "job_attempt"("state", "attempt_deadline_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_attempt" IS '任务执行尝试';

CREATE TABLE IF NOT EXISTS "job_audit_event" (
    "id" BIGINT PRIMARY KEY,
    "event_id" VARCHAR(64) NOT NULL,
    "actor_type" VARCHAR(16) NOT NULL,
    "actor_id" VARCHAR(64) NOT NULL,
    "namespace" VARCHAR(64) NOT NULL,
    "target_type" VARCHAR(32) NOT NULL,
    "target_ref" VARCHAR(64) NOT NULL,
    "action" VARCHAR(64) NOT NULL,
    "old_version" BIGINT,
    "new_version" BIGINT,
    "request_id" VARCHAR(128),
    "change_summary_json" TEXT NOT NULL DEFAULT '{}',
    "evidence_refs" TEXT,
    "expires_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_audit_event_1" ON "job_audit_event"("event_id");
CREATE INDEX IF NOT EXISTS "idx_job_audit_event_2" ON "job_audit_event"("namespace", "target_ref", "create_time", "id");
CREATE INDEX IF NOT EXISTS "idx_job_audit_event_3" ON "job_audit_event"("expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_audit_event" IS '任务审计事件';

CREATE TABLE IF NOT EXISTS "job_calendar" (
    "id" BIGINT PRIMARY KEY,
    "name" VARCHAR(128) NOT NULL,
    "timezone" VARCHAR(64) NOT NULL,
    "excluded_weekdays" TEXT NOT NULL DEFAULT '{}',
    "enabled" BOOLEAN NOT NULL DEFAULT TRUE,
    "description" VARCHAR(1000),
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_calendar_1" ON "job_calendar"("name");

-- 表与字段注释
COMMENT ON TABLE "job_calendar" IS '任务日历';

CREATE TABLE IF NOT EXISTS "job_calendar_date" (
    "id" BIGINT PRIMARY KEY,
    "calendar_id" BIGINT NOT NULL,
    "local_date" DATE NOT NULL,
    "action" VARCHAR(16) NOT NULL,
    "remark" VARCHAR(256),
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_calendar_date_1" ON "job_calendar_date"("calendar_id", "local_date");

-- 表与字段注释
COMMENT ON TABLE "job_calendar_date" IS '任务日历例外日期';

CREATE TABLE IF NOT EXISTS "job_circuit" (
    "id" BIGINT PRIMARY KEY,
    "circuit_key" VARCHAR(192) NOT NULL,
    "state" VARCHAR(24) NOT NULL DEFAULT 'CLOSED',
    "consecutive_failures" INT NOT NULL DEFAULT 0,
    "success_count" INT NOT NULL DEFAULT 0,
    "window_started_at" TIMESTAMP,
    "opened_at" TIMESTAMP,
    "next_probe_at" TIMESTAMP,
    "policy_snapshot_json" TEXT NOT NULL DEFAULT '{}',
    "policy_version" INT NOT NULL,
    "last_reason" VARCHAR(256),
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_circuit_1" ON "job_circuit"("circuit_key");

-- 表与字段注释
COMMENT ON TABLE "job_circuit" IS '任务熔断状态';

CREATE TABLE IF NOT EXISTS "job_command_receipt" (
    "id" BIGINT PRIMARY KEY,
    "namespace" VARCHAR(64) NOT NULL,
    "command_kind" VARCHAR(32) NOT NULL,
    "target_ref" VARCHAR(64) NOT NULL,
    "request_id" VARCHAR(128) NOT NULL,
    "request_hash" VARCHAR(64) NOT NULL,
    "actor_id" BIGINT NOT NULL,
    "state" VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    "result_json" TEXT NOT NULL DEFAULT '{}',
    "expires_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_command_receipt_1" ON "job_command_receipt"("namespace", "command_kind", "target_ref", "request_id");
CREATE INDEX IF NOT EXISTS "idx_job_command_receipt_2" ON "job_command_receipt"("expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_command_receipt" IS '任务控制命令回执';

CREATE TABLE IF NOT EXISTS "job_dedup" (
    "id" BIGINT PRIMARY KEY,
    "kind" VARCHAR(24) NOT NULL,
    "request_identity" VARCHAR(256) NOT NULL,
    "request_hash" VARCHAR(64) NOT NULL,
    "dedup_generation" VARCHAR(64) NOT NULL,
    "execution_id" BIGINT,
    "execution_ref" VARCHAR(64) NOT NULL,
    "execution_key" VARCHAR(320) NOT NULL,
    "window_expires_at" TIMESTAMP,
    "protected_until" TIMESTAMP,
    "summary_json" TEXT NOT NULL DEFAULT '{}',
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_dedup_1" ON "job_dedup"("request_identity", "dedup_generation");
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_dedup_2" ON "job_dedup"("execution_key");
CREATE INDEX IF NOT EXISTS "idx_job_dedup_3" ON "job_dedup"("request_identity", "create_time", "id");
CREATE INDEX IF NOT EXISTS "idx_job_dedup_4" ON "job_dedup"("window_expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_dedup" IS '任务去重回执';

CREATE TABLE IF NOT EXISTS "job_definition" (
    "id" BIGINT PRIMARY KEY,
    "job_code" VARCHAR(96) NOT NULL,
    "name" VARCHAR(128) NOT NULL,
    "owner_namespace" VARCHAR(64) NOT NULL,
    "handler_type" VARCHAR(64) NOT NULL,
    "status" VARCHAR(24) NOT NULL DEFAULT 'PAUSED',
    "params_json" TEXT NOT NULL DEFAULT '{}',
    "policy_json" TEXT NOT NULL DEFAULT '{}',
    "priority" INT NOT NULL DEFAULT 0,
    "max_parallel" INT NOT NULL DEFAULT 1,
    "concurrency_policy" VARCHAR(32) NOT NULL DEFAULT 'SERIAL',
    "description" VARCHAR(1000),
    "archived_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_definition_1" ON "job_definition"("owner_namespace", "job_code");

-- 表与字段注释
COMMENT ON TABLE "job_definition" IS '任务定义';

CREATE TABLE IF NOT EXISTS "job_dependency_subscription" (
    "id" BIGINT PRIMARY KEY,
    "trigger_id" BIGINT NOT NULL,
    "upstream_definition_id" BIGINT NOT NULL,
    "subscription_version" INT NOT NULL,
    "effective_from" TIMESTAMP NOT NULL,
    "effective_to" TIMESTAMP,
    "closed_reason" VARCHAR(64),
    "config_snapshot_json" TEXT NOT NULL DEFAULT '{}',
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_dependency_subscription_1" ON "job_dependency_subscription"("trigger_id", "subscription_version");
CREATE INDEX IF NOT EXISTS "idx_job_dependency_subscription_2" ON "job_dependency_subscription"("upstream_definition_id", "effective_to", "trigger_id");

-- 表与字段注释
COMMENT ON TABLE "job_dependency_subscription" IS '依赖订阅历史版本';

CREATE TABLE IF NOT EXISTS "job_event_delivery" (
    "id" BIGINT PRIMARY KEY,
    "event_id" VARCHAR(64) NOT NULL,
    "kind" VARCHAR(16) NOT NULL,
    "target_key" VARCHAR(256) NOT NULL,
    "target_snapshot_json" TEXT NOT NULL DEFAULT '{}',
    "quota_state" VARCHAR(16) NOT NULL DEFAULT 'NONE',
    "quota_ref" VARCHAR(128),
    "replay_generation" INT NOT NULL DEFAULT 0,
    "state" VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    "next_attempt_at" TIMESTAMP,
    "attempt_count" INT NOT NULL DEFAULT 0,
    "owner_id" VARCHAR(64),
    "owner_epoch" BIGINT NOT NULL DEFAULT 0,
    "lease_until" TIMESTAMP,
    "result_json" TEXT,
    "finished_at" TIMESTAMP,
    "expires_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_event_delivery_1" ON "job_event_delivery"("event_id", "kind", "target_key");
CREATE INDEX IF NOT EXISTS "idx_job_event_delivery_2" ON "job_event_delivery"("state", "next_attempt_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_event_delivery_3" ON "job_event_delivery"("expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_event_delivery" IS '任务事件独立投递';

CREATE TABLE IF NOT EXISTS "job_execution" (
    "id" BIGINT PRIMARY KEY,
    "definition_id" BIGINT NOT NULL,
    "trigger_id" BIGINT,
    "execution_key" VARCHAR(320) NOT NULL,
    "dedup_kind" VARCHAR(24) NOT NULL,
    "source" VARCHAR(24) NOT NULL,
    "scheduled_for" TIMESTAMP NOT NULL,
    "available_at" TIMESTAMP NOT NULL,
    "deadline_at" TIMESTAMP NOT NULL,
    "business_key" VARCHAR(256),
    "business_date" DATE,
    "state" VARCHAR(24) NOT NULL,
    "outcome" VARCHAR(32),
    "reason_code" VARCHAR(64),
    "definition_version" INT NOT NULL,
    "schedule_version" INT,
    "calendar_version" INT,
    "snapshot_json" TEXT NOT NULL DEFAULT '{}',
    "priority" INT NOT NULL DEFAULT 0,
    "effective_priority" INT NOT NULL DEFAULT 0,
    "aging_eligible" BOOLEAN NOT NULL DEFAULT FALSE,
    "ready_since" TIMESTAMP,
    "next_age_at" TIMESTAMP,
    "next_check_at" TIMESTAMP,
    "attempt_count" INT NOT NULL DEFAULT 0,
    "retry_count" INT NOT NULL DEFAULT 0,
    "owner_id" VARCHAR(64),
    "owner_epoch" BIGINT NOT NULL DEFAULT 0,
    "lease_until" TIMESTAMP,
    "heartbeat_at" TIMESTAMP,
    "cancel_requested_at" TIMESTAMP,
    "stopped_at" TIMESTAMP,
    "started_at" TIMESTAMP,
    "finished_at" TIMESTAMP,
    "retry_of_execution_id" BIGINT,
    "replaces_execution_ids" TEXT NOT NULL DEFAULT '[]',
    "result_json" TEXT NOT NULL DEFAULT '{}',
    "retention_snapshot_json" TEXT NOT NULL DEFAULT '{}',
    "next_log_seq" BIGINT NOT NULL DEFAULT 0,
    "log_state" VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    "log_last_committed_at" TIMESTAMP,
    "log_closed_at" TIMESTAMP,
    "has_pending_effects" BOOLEAN NOT NULL DEFAULT FALSE,
    "wait_kind" VARCHAR(16) NOT NULL DEFAULT 'NONE',
    "reconcile_mode" VARCHAR(16) NOT NULL DEFAULT 'NONE',
    "reconcile_owner" VARCHAR(64),
    "reconcile_epoch" BIGINT NOT NULL DEFAULT 0,
    "reconcile_lease_until" TIMESTAMP,
    "next_reconcile_at" TIMESTAMP,
    "reconcile_deadline_at" TIMESTAMP,
    "reconcile_attempts" INT NOT NULL DEFAULT 0,
    "reconcile_reason" VARCHAR(64),
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_execution_1" ON "job_execution"("execution_key");
CREATE INDEX IF NOT EXISTS "idx_job_execution_2" ON "job_execution"("state", "available_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_execution_3" ON "job_execution"("state", "deadline_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_execution_4" ON "job_execution"("state", "next_check_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_execution_5" ON "job_execution"("definition_id", "scheduled_for", "id");
CREATE INDEX IF NOT EXISTS "idx_job_execution_6" ON "job_execution"("state", "next_reconcile_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_execution_7" ON "job_execution"("state", "reconcile_lease_until", "id");
CREATE INDEX IF NOT EXISTS "idx_job_execution_ready" ON "job_execution"("effective_priority" DESC, "scheduled_for", "id") WHERE "state" = 'READY';
CREATE INDEX IF NOT EXISTS "idx_job_execution_aging" ON "job_execution"("next_age_at", "id") WHERE "aging_eligible" = TRUE;
CREATE INDEX IF NOT EXISTS "idx_job_execution_running" ON "job_execution"("lease_until", "id") WHERE "state" = 'RUNNING';

-- 表与字段注释
COMMENT ON TABLE "job_execution" IS '任务执行实例';

CREATE TABLE IF NOT EXISTS "job_node" (
    "id" BIGINT PRIMARY KEY,
    "node_id" VARCHAR(64) NOT NULL,
    "host_label" VARCHAR(128) NOT NULL,
    "process_id" VARCHAR(32) NOT NULL,
    "started_at" TIMESTAMP NOT NULL,
    "heartbeat_at" TIMESTAMP NOT NULL,
    "state" VARCHAR(24) NOT NULL,
    "capabilities_json" TEXT NOT NULL DEFAULT '{}',
    "build_version" VARCHAR(64) NOT NULL,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_node_1" ON "job_node"("node_id");
CREATE INDEX IF NOT EXISTS "idx_job_node_2" ON "job_node"("state", "heartbeat_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_node" IS '任务工作节点';

CREATE TABLE IF NOT EXISTS "job_outbox" (
    "id" BIGINT PRIMARY KEY,
    "event_id" VARCHAR(64) NOT NULL,
    "aggregate_type" VARCHAR(32) NOT NULL,
    "aggregate_id" BIGINT NOT NULL,
    "event_type" VARCHAR(64) NOT NULL,
    "occurred_at" TIMESTAMP NOT NULL,
    "payload_json" TEXT NOT NULL DEFAULT '{}',
    "state" VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    "next_attempt_at" TIMESTAMP NOT NULL,
    "attempt_count" INT NOT NULL DEFAULT 0,
    "lease_owner" VARCHAR(64),
    "lease_epoch" BIGINT NOT NULL DEFAULT 0,
    "lease_until" TIMESTAMP,
    "finished_at" TIMESTAMP,
    "expanded_at" TIMESTAMP,
    "plan_hash" VARCHAR(64),
    "expires_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_outbox_1" ON "job_outbox"("event_id");
CREATE INDEX IF NOT EXISTS "idx_job_outbox_2" ON "job_outbox"("state", "next_attempt_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_outbox_3" ON "job_outbox"("expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_outbox" IS '任务事务事件';

CREATE TABLE IF NOT EXISTS "job_permit" (
    "id" BIGINT PRIMARY KEY,
    "resource_id" BIGINT NOT NULL,
    "execution_id" BIGINT NOT NULL,
    "attempt_id" BIGINT NOT NULL,
    "owner_epoch" BIGINT NOT NULL,
    "state" VARCHAR(24) NOT NULL,
    "lease_until" TIMESTAMP,
    "released_at" TIMESTAMP,
    "reason" VARCHAR(256),
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS "idx_job_permit_1" ON "job_permit"("state", "lease_until", "resource_id", "attempt_id");
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_permit_active" ON "job_permit"("resource_id", "attempt_id") WHERE "state" IN ('ACTIVE', 'QUARANTINED');

-- 表与字段注释
COMMENT ON TABLE "job_permit" IS '任务资源许可';

CREATE TABLE IF NOT EXISTS "job_resource" (
    "id" BIGINT PRIMARY KEY,
    "resource_key" VARCHAR(192) NOT NULL,
    "kind" VARCHAR(32) NOT NULL,
    "max_concurrent" INT,
    "rate_capacity" INT,
    "rate_per_minute" INT,
    "tokens" NUMERIC(10,2),
    "refilled_at" TIMESTAMP,
    "enabled" BOOLEAN NOT NULL DEFAULT TRUE,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_resource_1" ON "job_resource"("resource_key");

-- 表与字段注释
COMMENT ON TABLE "job_resource" IS '任务共享资源';

CREATE TABLE IF NOT EXISTS "job_run_log" (
    "id" BIGINT PRIMARY KEY,
    "execution_id" BIGINT NOT NULL,
    "attempt_id" BIGINT,
    "sequence_no" BIGINT NOT NULL,
    "occurred_at" TIMESTAMP NOT NULL,
    "phase" VARCHAR(32) NOT NULL,
    "step_id" VARCHAR(96),
    "level" VARCHAR(16) NOT NULL,
    "event_code" VARCHAR(64) NOT NULL,
    "elapsed_ms" BIGINT,
    "detail_json" TEXT NOT NULL DEFAULT '{}',
    "artifact_id" BIGINT,
    "expires_at" TIMESTAMP,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS "uk_job_run_log_1" ON "job_run_log"("execution_id", "sequence_no");
CREATE INDEX IF NOT EXISTS "idx_job_run_log_2" ON "job_run_log"("expires_at", "id");

-- 表与字段注释
COMMENT ON TABLE "job_run_log" IS '任务运行日志';

CREATE TABLE IF NOT EXISTS "job_trigger" (
    "id" BIGINT PRIMARY KEY,
    "definition_id" BIGINT NOT NULL,
    "name" VARCHAR(128) NOT NULL,
    "type" VARCHAR(32) NOT NULL,
    "status" VARCHAR(24) NOT NULL DEFAULT 'PAUSED',
    "expression" VARCHAR(256),
    "timezone" VARCHAR(64) NOT NULL,
    "interval_seconds" INT,
    "anchor_at" TIMESTAMP,
    "window_start" VARCHAR(8),
    "window_end" VARCHAR(8),
    "once_at" TIMESTAMP,
    "upstream_definition_id" BIGINT,
    "subscription_version" INT,
    "calendar_id" BIGINT,
    "calendar_version" INT,
    "start_at" TIMESTAMP,
    "end_at" TIMESTAMP,
    "next_fire_at" TIMESTAMP,
    "schedule_version" INT NOT NULL DEFAULT 1,
    "misfire_policy" VARCHAR(24) NOT NULL DEFAULT 'SKIP',
    "misfire_grace_seconds" INT NOT NULL DEFAULT 60,
    "catch_up_limit" INT NOT NULL DEFAULT 10,
    "catch_up_age_seconds" INT NOT NULL DEFAULT 86400,
    "jitter_seconds" INT NOT NULL DEFAULT 0,
    "last_materialized_at" TIMESTAMP,
    "last_execution_ref" VARCHAR(64),
    "delay_pending" BOOLEAN NOT NULL DEFAULT FALSE,
    "misfire_summary_json" TEXT,
    "archived_at" TIMESTAMP,
    "archived_by" BIGINT,
    "version" INT NOT NULL DEFAULT 1,
    "create_by" BIGINT,
    "update_by" BIGINT,
    "create_time" TIMESTAMP NOT NULL,
    "update_time" TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS "idx_job_trigger_1" ON "job_trigger"("status", "next_fire_at", "id");
CREATE INDEX IF NOT EXISTS "idx_job_trigger_2" ON "job_trigger"("definition_id", "id");
CREATE INDEX IF NOT EXISTS "idx_job_trigger_3" ON "job_trigger"("type", "delay_pending", "id");

-- 表与字段注释
COMMENT ON TABLE "job_trigger" IS '任务触发器';
