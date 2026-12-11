package com.astral.qt.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 推荐共享歌曲. */
@Data
@TableName("qt_rec_song")
public class QtRecSong {
    @TableId(type = IdType.INPUT)
    private Long id;

    private String platform;

    private String trackId;

    private String title;

    private String artistsJson;

    private String album;

    private String picUrl;

    private Boolean catalogActive;

    private Long durationMs;

    private String recordingVersion;

    private String isrc;

    private String analysisJson;

    private String tagsJson;

    private String energy;

    private String tempoBand;

    private Integer ruleVersion;

    private Long playCount;

    private Long lastPlayedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
