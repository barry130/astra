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
@TableName("job_audit_event")
public class JobAuditEvent {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("event_id")
    @Size(max = 64)
    @NotNull
    private String eventId;

    @TableField("actor_type")
    @Size(max = 16)
    @NotNull
    private String actorType;

    @TableField("actor_id")
    @Size(max = 64)
    @NotNull
    private String actorId;

    @Size(max = 64)
    @NotNull
    private String namespace;

    @TableField("target_type")
    @Size(max = 32)
    @NotNull
    private String targetType;

    @TableField("target_ref")
    @Size(max = 64)
    @NotNull
    private String targetRef;

    @Size(max = 64)
    @NotNull
    private String action;

    @TableField("old_version")
    private Long oldVersion;

    @TableField("new_version")
    private Long newVersion;

    @TableField("request_id")
    @Size(max = 128)
    private String requestId;

    @TableField("change_summary_json")
    private String changeSummaryJson;

    @TableField("evidence_refs")
    private String evidenceRefs;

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
