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
@TableName("job_trigger")
public class JobTrigger {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("definition_id")
    @NotNull
    private Long definitionId;

    @Size(max = 128)
    @NotNull
    private String name;

    @Size(max = 32)
    @NotNull
    private String type;

    @Size(max = 24)
    private String status;

    @Size(max = 256)
    private String expression;

    @Size(max = 64)
    @NotNull
    private String timezone;

    @TableField("interval_seconds")
    private Integer intervalSeconds;

    @TableField("anchor_at")
    private LocalDateTime anchorAt;

    @TableField("window_start")
    @Size(max = 8)
    private String windowStart;

    @TableField("window_end")
    @Size(max = 8)
    private String windowEnd;

    @TableField("once_at")
    private LocalDateTime onceAt;

    @TableField("upstream_definition_id")
    private Long upstreamDefinitionId;

    @TableField("subscription_version")
    private Integer subscriptionVersion;

    @TableField("calendar_id")
    private Long calendarId;

    @TableField("calendar_version")
    private Integer calendarVersion;

    @TableField("start_at")
    private LocalDateTime startAt;

    @TableField("end_at")
    private LocalDateTime endAt;

    @TableField("next_fire_at")
    private LocalDateTime nextFireAt;

    @TableField("schedule_version")
    private Integer scheduleVersion;

    @TableField("misfire_policy")
    @Size(max = 24)
    private String misfirePolicy;

    @TableField("misfire_grace_seconds")
    private Integer misfireGraceSeconds;

    @TableField("catch_up_limit")
    private Integer catchUpLimit;

    @TableField("catch_up_age_seconds")
    private Integer catchUpAgeSeconds;

    @TableField("jitter_seconds")
    private Integer jitterSeconds;

    @TableField("last_materialized_at")
    private LocalDateTime lastMaterializedAt;

    @TableField("last_execution_ref")
    @Size(max = 64)
    private String lastExecutionRef;

    @TableField("delay_pending")
    private Boolean delayPending;

    @TableField("misfire_summary_json")
    private String misfireSummaryJson;

    @TableField("archived_at")
    private LocalDateTime archivedAt;

    @TableField("archived_by")
    private Long archivedBy;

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
