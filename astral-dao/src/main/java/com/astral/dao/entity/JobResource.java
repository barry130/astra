package com.astral.dao.entity;

import com.astral.common.annotation.DatabaseUtc;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@DatabaseUtc
@TableName("job_resource")
public class JobResource {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("resource_key")
    @Size(max = 192)
    @NotNull
    private String resourceKey;

    @Size(max = 32)
    @NotNull
    private String kind;

    @TableField("max_concurrent")
    private Integer maxConcurrent;

    @TableField("rate_capacity")
    private Integer rateCapacity;

    @TableField("rate_per_minute")
    private Integer ratePerMinute;

    private BigDecimal tokens;

    @TableField("refilled_at")
    private LocalDateTime refilledAt;

    private Boolean enabled;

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
