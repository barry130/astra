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
@TableName("job_event_delivery")
public class JobEventDelivery {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("event_id")
    @Size(max = 64)
    @NotNull
    private String eventId;

    @Size(max = 16)
    @NotNull
    private String kind;

    @TableField("target_key")
    @Size(max = 256)
    @NotNull
    private String targetKey;

    @TableField("target_snapshot_json")
    private String targetSnapshotJson;

    @TableField("quota_state")
    @Size(max = 16)
    private String quotaState;

    @TableField("quota_ref")
    @Size(max = 128)
    private String quotaRef;

    @TableField("replay_generation")
    private Integer replayGeneration;

    @Size(max = 32)
    private String state;

    @TableField("next_attempt_at")
    private LocalDateTime nextAttemptAt;

    @TableField("attempt_count")
    private Integer attemptCount;

    @TableField("owner_id")
    @Size(max = 64)
    private String ownerId;

    @TableField("owner_epoch")
    private Long ownerEpoch;

    @TableField("lease_until")
    private LocalDateTime leaseUntil;

    @TableField("result_json")
    private String resultJson;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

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
