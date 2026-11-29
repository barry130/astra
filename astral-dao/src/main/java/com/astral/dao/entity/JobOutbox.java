package com.astral.dao.entity;

import com.astral.common.annotation.DatabaseUtc;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@DatabaseUtc
@TableName("job_outbox")
public class JobOutbox {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("event_id")
    @Size(max = 64)
    @NotNull
    private String eventId;

    @TableField("aggregate_type")
    @Size(max = 32)
    @NotNull
    private String aggregateType;

    @TableField("aggregate_id")
    @NotNull
    private Long aggregateId;

    @TableField("event_type")
    @Size(max = 64)
    @NotNull
    private String eventType;

    @TableField("occurred_at")
    @NotNull
    private LocalDateTime occurredAt;

    @TableField("payload_json")
    private String payloadJson;

    @Size(max = 24)
    private String state;

    @TableField("next_attempt_at")
    @NotNull
    private LocalDateTime nextAttemptAt;

    @TableField("attempt_count")
    private Integer attemptCount;

    @TableField("lease_owner")
    @Size(max = 64)
    private String leaseOwner;

    @TableField("lease_epoch")
    private Long leaseEpoch;

    @TableField("lease_until")
    private LocalDateTime leaseUntil;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("expanded_at")
    private LocalDateTime expandedAt;

    @TableField("plan_hash")
    @Size(max = 64)
    private String planHash;

    @TableField("expires_at")
    private LocalDateTime expiresAt;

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
