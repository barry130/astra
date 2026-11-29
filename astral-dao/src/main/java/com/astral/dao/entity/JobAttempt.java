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
@TableName("job_attempt")
public class JobAttempt {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("execution_id")
    @NotNull
    private Long executionId;

    @TableField("attempt_no")
    @NotNull
    private Integer attemptNo;

    @Size(max = 16)
    @NotNull
    private String kind;

    @TableField("owner_id")
    @Size(max = 64)
    @NotNull
    private String ownerId;

    @TableField("owner_epoch")
    @NotNull
    private Long ownerEpoch;

    @Size(max = 24)
    @NotNull
    private String state;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("attempt_deadline_at")
    private LocalDateTime attemptDeadlineAt;

    @TableField("duration_ms")
    private Long durationMs;

    @TableField("error_category")
    @Size(max = 64)
    private String errorCategory;

    @TableField("error_code")
    @Size(max = 64)
    private String errorCode;

    @Size(max = 1000)
    private String summary;

    @TableField("checkpoint_json")
    private String checkpointJson;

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
