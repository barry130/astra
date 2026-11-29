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
@TableName("job_artifact")
public class JobArtifact {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("artifact_key")
    @Size(max = 192)
    @NotNull
    private String artifactKey;

    @TableField("execution_id")
    @NotNull
    private Long executionId;

    @TableField("attempt_id")
    @NotNull
    private Long attemptId;

    @TableField("owner_namespace")
    @Size(max = 64)
    @NotNull
    private String ownerNamespace;

    @TableField("storage_public_id")
    @Size(max = 64)
    private String storagePublicId;

    @TableField("upload_ref")
    @Size(max = 128)
    private String uploadRef;

    @TableField("object_ref")
    @Size(max = 512)
    private String objectRef;

    @Size(max = 128)
    @NotNull
    private String mime;

    @TableField("size_bytes")
    @NotNull
    private Long sizeBytes;

    @Size(max = 64)
    @NotNull
    private String sha256;

    @Size(max = 24)
    private String state;

    @TableField("expires_at")
    private LocalDateTime expiresAt;

    @TableField("next_cleanup_at")
    private LocalDateTime nextCleanupAt;

    @TableField("cleanup_attempts")
    private Integer cleanupAttempts;

    @TableField("locator_json")
    private String locatorJson;

    @TableField("delete_owner")
    @Size(max = 64)
    private String deleteOwner;

    @TableField("delete_epoch")
    private Long deleteEpoch;

    @TableField("delete_lease_until")
    private LocalDateTime deleteLeaseUntil;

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
