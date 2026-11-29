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
@TableName("job_node")
public class JobNode {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("node_id")
    @Size(max = 64)
    @NotNull
    private String nodeId;

    @TableField("host_label")
    @Size(max = 128)
    @NotNull
    private String hostLabel;

    @TableField("process_id")
    @Size(max = 32)
    @NotNull
    private String processId;

    @TableField("started_at")
    @NotNull
    private LocalDateTime startedAt;

    @TableField("heartbeat_at")
    @NotNull
    private LocalDateTime heartbeatAt;

    @Size(max = 24)
    @NotNull
    private String state;

    @TableField("capabilities_json")
    private String capabilitiesJson;

    @TableField("build_version")
    @Size(max = 64)
    @NotNull
    private String buildVersion;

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
