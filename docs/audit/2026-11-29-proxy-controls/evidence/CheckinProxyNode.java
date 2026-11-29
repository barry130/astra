package com.astral.dao.entity;

import com.astral.common.annotation.DatabaseUtc;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@DatabaseUtc
@TableName("checkin_proxy_node")
public class CheckinProxyNode {

    @TableId(type = IdType.INPUT)
    private Long id;

    @TableField("group_id")
    @NotNull
    private Long groupId;

    @Size(max = 16)
    @NotNull
    private String scheme;

    @Size(max = 256)
    @NotNull
    private String host;

    @NotNull
    private Integer port;

    @TableField("username_cipher")
    private String usernameCipher;

    @TableField("password_cipher")
    private String passwordCipher;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @TableField("protocol_config_cipher")
    private String protocolConfigCipher;

    @NotNull
    private Integer weight;

    private Boolean enabled;

    @TableField("health_state")
    @Size(max = 24)
    private String healthState;

    @TableField("last_checked_at")
    private LocalDateTime lastCheckedAt;

    @TableField("next_probe_at")
    private LocalDateTime nextProbeAt;

    @TableField("last_latency_ms")
    private Integer lastLatencyMs;

    @TableField("consecutive_failures")
    private Integer consecutiveFailures;

    @TableField("consecutive_successes")
    private Integer consecutiveSuccesses;

    @TableField("probe_owner")
    @Size(max = 64)
    private String probeOwner;

    @TableField("probe_epoch")
    private Long probeEpoch;

    @TableField("probe_lease_until")
    private LocalDateTime probeLeaseUntil;

    private Integer version;

    @TableField("create_by")
    private Long createBy;

    @TableField("update_by")
    private Long updateBy;

    @TableField("archived_at")
    private LocalDateTime archivedAt;

    @TableField("deleted_at")
    private LocalDateTime deletedAt;

    @Size(max = 512)
    private String remark;

    @TableField("last_probe_code")
    @Size(max = 64)
    private String lastProbeCode;

    @TableField(value = "create_time", fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
