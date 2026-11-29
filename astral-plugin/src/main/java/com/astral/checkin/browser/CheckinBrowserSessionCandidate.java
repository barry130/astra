package com.astral.checkin.browser;

import com.astral.common.annotation.DatabaseUtc;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Mapper;

/** Encrypted execution-scoped session candidate; never returned from an API. */
@Getter
@Setter
@DatabaseUtc
@TableName("checkin_browser_session_candidate")
public final class CheckinBrowserSessionCandidate {
    @TableId(type = IdType.INPUT)
    private Long id;

    private Long accountId;
    private Long definitionId;
    private Long executionId;
    private Long attemptId;
    private Long ownerEpoch;
    private Long sourceVersion;
    private Long authGeneration;
    private Long sessionGeneration;

    @JsonIgnore
    private String cookieCipher;

    @JsonIgnore
    private String storageCipher;

    private LocalDateTime expiresAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @Override
    public String toString() {
        return "BrowserSessionCandidate[redacted]";
    }

    @Mapper
    public interface CandidateMapper extends BaseMapper<CheckinBrowserSessionCandidate> {}
}
