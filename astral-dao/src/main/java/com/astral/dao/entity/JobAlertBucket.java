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
@TableName("job_alert_bucket")
public class JobAlertBucket {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("aggregate_key")
    @Size(max = 192)
    @NotNull
    private String aggregateKey;

    @Size(max = 64)
    @NotNull
    private String namespace;

    @TableField("event_type")
    @Size(max = 64)
    @NotNull
    private String eventType;

    @TableField("first_event_id")
    @Size(max = 64)
    @NotNull
    private String firstEventId;

    @TableField("opened_at")
    @NotNull
    private LocalDateTime openedAt;

    @TableField("emit_at")
    @NotNull
    private LocalDateTime emitAt;

    @TableField("suppressed_count")
    private Integer suppressedCount;

    @TableField("last_event_id")
    @Size(max = 64)
    @NotNull
    private String lastEventId;

    @Size(max = 24)
    private String state;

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
