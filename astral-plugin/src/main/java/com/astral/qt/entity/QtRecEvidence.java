package com.astral.qt.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 当前歌曲分析证据. */
@Data
@TableName("qt_rec_evidence")
public class QtRecEvidence {
    @TableId(type = IdType.INPUT)
    private Long id;

    private Long uid;

    private Long songId;

    private String evidenceKey;

    private Long analyzedAt;

    private String payload;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
