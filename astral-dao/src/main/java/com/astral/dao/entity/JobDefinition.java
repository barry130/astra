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
@TableName("job_definition")
public class JobDefinition {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("job_code")
    @Size(max = 96)
    @NotNull
    private String jobCode;

    @Size(max = 128)
    @NotNull
    private String name;

    @TableField("owner_namespace")
    @Size(max = 64)
    @NotNull
    private String ownerNamespace;

    @TableField("handler_type")
    @Size(max = 64)
    @NotNull
    private String handlerType;

    @Size(max = 24)
    private String status;

    @TableField("params_json")
    private String paramsJson;

    @TableField("policy_json")
    private String policyJson;

    private Integer priority;

    @TableField("max_parallel")
    private Integer maxParallel;

    @TableField("concurrency_policy")
    @Size(max = 32)
    private String concurrencyPolicy;

    @Size(max = 1000)
    private String description;

    @TableField("archived_at")
    private LocalDateTime archivedAt;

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
