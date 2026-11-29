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
@TableName("job_circuit")
public class JobCircuit {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("circuit_key")
    @Size(max = 192)
    @NotNull
    private String circuitKey;

    @TableField("owner_namespace")
    @Size(max = 64)
    private String ownerNamespace;

    @TableField("scope_kind")
    @Size(max = 16)
    private String scopeKind;

    @TableField("scope_ref")
    @Size(max = 128)
    private String scopeRef;

    @TableField("definition_id")
    private Long definitionId;

    @TableField("cycle_epoch")
    private Long cycleEpoch;

    @Size(max = 24)
    private String state;

    @TableField("consecutive_failures")
    private Integer consecutiveFailures;

    @TableField("success_count")
    private Integer successCount;

    @TableField("window_started_at")
    private LocalDateTime windowStartedAt;

    @TableField("opened_at")
    private LocalDateTime openedAt;

    @TableField("next_probe_at")
    private LocalDateTime nextProbeAt;

    @TableField("policy_snapshot_json")
    private String policySnapshotJson;

    @TableField("policy_version")
    @NotNull
    private Integer policyVersion;

    @TableField("last_reason")
    @Size(max = 256)
    private String lastReason;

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
