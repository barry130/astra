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
@TableName("job_dependency_subscription")
public class JobDependencySubscription {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("trigger_id")
    @NotNull
    private Long triggerId;

    @TableField("upstream_definition_id")
    @NotNull
    private Long upstreamDefinitionId;

    @TableField("subscription_version")
    @NotNull
    private Integer subscriptionVersion;

    @TableField("effective_from")
    @NotNull
    private LocalDateTime effectiveFrom;

    @TableField("effective_to")
    private LocalDateTime effectiveTo;

    @TableField("closed_reason")
    @Size(max = 64)
    private String closedReason;

    @TableField("config_snapshot_json")
    private String configSnapshotJson;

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
