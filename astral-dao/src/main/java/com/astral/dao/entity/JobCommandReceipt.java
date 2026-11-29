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
@TableName("job_command_receipt")
public class JobCommandReceipt {

    @TableId(type = IdType.INPUT)
    private Long id;

    @Size(max = 64)
    @NotNull
    private String namespace;

    @TableField("command_kind")
    @Size(max = 32)
    @NotNull
    private String commandKind;

    @TableField("target_ref")
    @Size(max = 64)
    @NotNull
    private String targetRef;

    @TableField("request_id")
    @Size(max = 128)
    @NotNull
    private String requestId;

    @TableField("request_hash")
    @Size(max = 64)
    @NotNull
    private String requestHash;

    @TableField("actor_id")
    @NotNull
    private Long actorId;

    @Size(max = 24)
    private String state;

    @TableField("result_json")
    private String resultJson;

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
