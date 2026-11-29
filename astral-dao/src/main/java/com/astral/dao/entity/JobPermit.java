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
@TableName("job_permit")
public class JobPermit {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("resource_id")
    @NotNull
    private Long resourceId;

    @TableField("execution_id")
    @NotNull
    private Long executionId;

    @TableField("attempt_id")
    @NotNull
    private Long attemptId;

    @TableField("owner_epoch")
    @NotNull
    private Long ownerEpoch;

    @Size(max = 24)
    @NotNull
    private String state;

    @TableField("lease_until")
    private LocalDateTime leaseUntil;

    @TableField("released_at")
    private LocalDateTime releasedAt;

    @Size(max = 256)
    private String reason;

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
