package com.astral.qt.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 用户歌曲累计兴趣. */
@Data
@TableName("qt_rec_user_song")
public class QtRecUserSong {
    @TableId(type = IdType.INPUT)
    private Long id;

    private Long uid;

    private Long songId;

    private Long playCount;

    private Long listenedMs;

    private Long completedCount;

    private Long firstPlayedAt;

    private Long lastPlayedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
