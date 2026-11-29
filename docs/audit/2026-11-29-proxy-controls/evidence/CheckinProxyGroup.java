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
@TableName("checkin_proxy_group")
public class CheckinProxyGroup {

    @TableId(type = IdType.INPUT)
    private Long id;

    @Size(max = 128)
    @NotNull
    private String name;

    @Size(max = 24)
    @NotNull
    private String strategy;

    @TableField("sticky_scope")
    @Size(max = 24)
    @NotNull
    private String stickyScope;

    private Boolean enabled;

    @TableField("health_check_url")
    @Size(max = 2048)
    private String healthCheckUrl;

    @TableField("health_policy_json")
    @NotNull
    private String healthPolicyJson;

    @TableField("selection_cursor")
    private Long selectionCursor;

    @TableField("subscription_url_cipher")
    private String subscriptionUrlCipher;

    @TableField("subscription_preview_cipher")
    private String subscriptionPreviewCipher;

    @TableField("subscription_updated_at")
    private LocalDateTime subscriptionUpdatedAt;

    private Integer version;

    @TableField("create_by")
    private Long createBy;

    @TableField("update_by")
    private Long updateBy;

    @TableField("archived_at")
    private LocalDateTime archivedAt;

    @TableField("deleted_at")
    private LocalDateTime deletedAt;

    @TableField(value = "create_time", fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(value = "update_time", fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
