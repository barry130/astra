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
@TableName("job_run_log")
public class JobRunLog {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("execution_id")
    @NotNull
    private Long executionId;

    @TableField("attempt_id")
    private Long attemptId;

    @TableField("sequence_no")
    @NotNull
    private Long sequenceNo;

    @TableField("occurred_at")
    @NotNull
    private LocalDateTime occurredAt;

    @Size(max = 32)
    @NotNull
    private String phase;

    @TableField("step_id")
    @Size(max = 96)
    private String stepId;

    @Size(max = 16)
    @NotNull
    private String level;

    @TableField("event_code")
    @Size(max = 64)
    @NotNull
    private String eventCode;

    @TableField("elapsed_ms")
    private Long elapsedMs;

    @TableField("detail_json")
    private String detailJson;

    @TableField("artifact_id")
    private Long artifactId;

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
