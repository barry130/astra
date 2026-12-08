package com.astral.qt.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 每日推荐与FM请求快照. */
@Data
@TableName("qt_rec_result")
public class QtRecResult {
    @TableId(type = IdType.INPUT)
    private Long id;

    private Long uid;

    private String cacheKey;

    private String requestHash;

    private String recommendationId;

    private String mode;

    private String payload;

    private Long expiresAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
