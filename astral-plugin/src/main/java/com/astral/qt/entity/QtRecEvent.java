package com.astral.qt.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 推荐上报幂等账本. */
@Data
@TableName("qt_rec_event")
public class QtRecEvent {
    @TableId(type = IdType.INPUT)
    private Long id;

    private Long uid;

    private String kind;

    private String eventId;

    private String payloadHash;

    private Long songId;

    private String details;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
