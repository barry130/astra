package com.astral.dao.entity;

import com.astral.common.annotation.DatabaseUtc;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@DatabaseUtc
@TableName("job_execution")
public class JobExecution {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("definition_id")
    @NotNull
    private Long definitionId;

    @TableField("trigger_id")
    private Long triggerId;

    @TableField("execution_key")
    @Size(max = 320)
    @NotNull
    private String executionKey;

    @TableField("dedup_kind")
    @Size(max = 24)
    @NotNull
    private String dedupKind;

    @Size(max = 24)
    @NotNull
    private String source;

    @TableField("scheduled_for")
    @NotNull
    private LocalDateTime scheduledFor;

    @TableField("available_at")
    @NotNull
    private LocalDateTime availableAt;

    @TableField("deadline_at")
    @NotNull
    private LocalDateTime deadlineAt;

    @TableField("business_key")
    @Size(max = 256)
    private String businessKey;

    @TableField("business_date")
    private LocalDate businessDate;

    @Size(max = 24)
    @NotNull
    private String state;

    @Size(max = 32)
    private String outcome;

    @TableField("reason_code")
    @Size(max = 64)
    private String reasonCode;

    @TableField("definition_version")
    @NotNull
    private Integer definitionVersion;

    @TableField("schedule_version")
    private Integer scheduleVersion;

    @TableField("calendar_version")
    private Integer calendarVersion;

    @TableField("snapshot_json")
    private String snapshotJson;

    private Integer priority;

    @TableField("effective_priority")
    private Integer effectivePriority;

    @TableField("aging_eligible")
    private Boolean agingEligible;

    @TableField("ready_since")
    private LocalDateTime readySince;

    @TableField("next_age_at")
    private LocalDateTime nextAgeAt;

    @TableField("next_check_at")
    private LocalDateTime nextCheckAt;

    @TableField("attempt_count")
    private Integer attemptCount;

    @TableField("retry_count")
    private Integer retryCount;

    @TableField("owner_id")
    @Size(max = 64)
    private String ownerId;

    @TableField("owner_epoch")
    private Long ownerEpoch;

    @TableField("lease_until")
    private LocalDateTime leaseUntil;

    @TableField("heartbeat_at")
    private LocalDateTime heartbeatAt;

    @TableField("cancel_requested_at")
    private LocalDateTime cancelRequestedAt;

    @TableField("stopped_at")
    private LocalDateTime stoppedAt;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("retry_of_execution_id")
    private Long retryOfExecutionId;

    @TableField("replaces_execution_ids")
    private String replacesExecutionIds;

    @TableField("result_json")
    private String resultJson;

    @TableField("retention_snapshot_json")
    private String retentionSnapshotJson;

    @TableField("next_log_seq")
    private Long nextLogSeq;

    @TableField("log_state")
    @Size(max = 16)
    private String logState;

    @TableField("log_last_committed_at")
    private LocalDateTime logLastCommittedAt;

    @TableField("log_closed_at")
    private LocalDateTime logClosedAt;

    @TableField("has_pending_effects")
    private Boolean hasPendingEffects;

    @TableField("wait_kind")
    @Size(max = 16)
    private String waitKind;

    @TableField("reconcile_mode")
    @Size(max = 16)
    private String reconcileMode;

    @TableField("reconcile_owner")
    @Size(max = 64)
    private String reconcileOwner;

    @TableField("reconcile_epoch")
    private Long reconcileEpoch;

    @TableField("reconcile_lease_until")
    private LocalDateTime reconcileLeaseUntil;

    @TableField("next_reconcile_at")
    private LocalDateTime nextReconcileAt;

    @TableField("reconcile_deadline_at")
    private LocalDateTime reconcileDeadlineAt;

    @TableField("reconcile_attempts")
    private Integer reconcileAttempts;

    @TableField("reconcile_reason")
    @Size(max = 64)
    private String reconcileReason;

    private Integer version;

    @TableField("create_by")
    private Long createBy;

    @TableField("update_by")
    private Long updateBy;

    @TableField(value = "create_time", fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
