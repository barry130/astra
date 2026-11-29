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
@TableName("job_dedup")
public class JobDedup {

    @TableId(type = IdType.INPUT)
    private Long id;

    @Size(max = 24)
    @NotNull
    private String kind;

    @TableField("request_identity")
    @Size(max = 256)
    @NotNull
    private String requestIdentity;

    @TableField("request_hash")
    @Size(max = 64)
    @NotNull
    private String requestHash;

    @TableField("dedup_generation")
    @Size(max = 64)
    @NotNull
    private String dedupGeneration;

    @TableField("execution_id")
    private Long executionId;

    @TableField("execution_ref")
    @Size(max = 64)
    @NotNull
    private String executionRef;

    @TableField("execution_key")
    @Size(max = 320)
    @NotNull
    private String executionKey;

    @TableField("window_expires_at")
    private LocalDateTime windowExpiresAt;

    @TableField("protected_until")
    private LocalDateTime protectedUntil;

    @TableField("summary_json")
    private String summaryJson;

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
