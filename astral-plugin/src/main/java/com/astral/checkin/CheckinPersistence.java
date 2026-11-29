package com.astral.checkin;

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
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Plugin-owned mappings. Public service methods return dedicated DTOs only. */
final class CheckinPersistence {

    private CheckinPersistence() {}

    @Getter
    @Setter
    @com.astral.common.annotation.DatabaseUtc
    public abstract static class InsertedRow {
        @TableId(type = IdType.INPUT)
        private Long id;

        @TableField(fill = FieldFill.INSERT)
        private LocalDateTime createTime;
    }

    @Getter
    @Setter
    public abstract static class ConfigRow extends InsertedRow {
        private Integer version;
        private Long createBy;
        private Long updateBy;

        @TableField(fill = FieldFill.INSERT_UPDATE)
        private LocalDateTime updateTime;

        void initialize(LocalDateTime now, long actorId) {
            setCreateTime(now);
            setUpdateTime(now);
            setVersion(1);
            setCreateBy(actorId);
            setUpdateBy(actorId);
        }
    }

    @Getter
    @Setter
    @TableName("checkin_site")
    public static final class CheckinSite extends ConfigRow {
        private String siteCode;
        private String name;
        private String baseUrl;
        private String allowedOriginsJson;
        private String templateType;
        private String executorType;
        private String businessTimezone;
        private String dayResetAt;
        private Long publishedWorkflowId;
        private String defaultJobTemplateJson;
        private Boolean defaultUseProxyPool;
        private Long defaultProxyGroupId;
        private Boolean enabled;
        private LocalDateTime archivedAt;
    }

    @Getter
    @Setter
    @TableName("checkin_account")
    public static final class CheckinAccount extends ConfigRow {
        private Long siteId;
        private String label;
        private String expectedSubject;
        private Long jobDefinitionId;
        private String authType;
        private Long providerId;
        private String siteAdapterType;

        @JsonIgnore
        private String cookieJarCipher;

        @JsonIgnore
        private String browserStorageCipher;

        @JsonIgnore
        private String accessTokenCipher;

        @JsonIgnore
        private String refreshTokenCipher;

        @JsonIgnore
        private String extraSecretsCipher;

        private Long credentialVersion;
        private Long sessionGeneration;
        private Long authGeneration;
        private LocalDateTime tokenExpiresAt;
        private String sessionHealth;
        private LocalDateTime lastVerifiedAt;
        private String refreshOwner;
        private Long refreshEpoch;
        private LocalDateTime refreshLeaseUntil;
        private LocalDateTime nextRefreshAt;
        private Boolean useProxyPool;
        private Long proxyGroupId;
        private String userAgent;
        private Boolean enabled;
        private LocalDateTime archivedAt;
    }

    @Getter
    @Setter
    @TableName("checkin_provider")
    public static final class CheckinProvider extends ConfigRow {
        private String providerCode;
        private String name;
        private String adapterType;
        private String issuer;
        private String deviceEndpoint;
        private String tokenEndpoint;
        private String revokeEndpoint;
        private String clientId;

        @JsonIgnore
        private String clientSecretCipher;

        private String scopesJson;
        private String capabilitiesJson;
        private Boolean enabled;
    }

    @Getter
    @Setter
    @TableName("checkin_auth_attempt")
    public static final class CheckinAuthAttempt extends InsertedRow {
        private Long accountId;
        private Long generation;
        private String kind;
        private String state;

        @JsonIgnore
        private String deviceCodeCipher;

        @JsonIgnore
        private String userCodeCipher;

        @JsonIgnore
        private String candidateCredentialsCipher;

        @JsonIgnore
        private String verificationUri;

        private LocalDateTime expiresAt;
        private LocalDateTime nextPollAt;
        private Integer pollIntervalSeconds;
        private String leaseOwner;
        private Long leaseEpoch;
        private LocalDateTime leaseUntil;
        private Long baseCredentialVersion;
        private Long requestedBy;
        private String failureCode;
    }

    @Mapper
    public interface CheckinSiteMapper extends BaseMapper<CheckinSite> {
        @Select("SELECT * FROM checkin_site WHERE id = #{id} FOR UPDATE")
        CheckinSite lock(@Param("id") long id);
    }

    @Mapper
    public interface CheckinAccountMapper extends BaseMapper<CheckinAccount> {
        @Select("SELECT * FROM checkin_account WHERE id = #{id} FOR UPDATE")
        CheckinAccount lock(@Param("id") long id);

        @Update("""
                UPDATE checkin_account SET auth_generation = #{generation}, update_time = #{now}
                WHERE id = #{id}
                """)
        int advanceAuthorization(
                @Param("id") long id, @Param("generation") long generation, @Param("now") LocalDateTime now);

        @Update("""
                UPDATE checkin_account
                SET cookie_jar_cipher = #{cipher}, credential_version = credential_version + 1,
                    session_generation = session_generation + 1, session_health = 'VALID',
                    last_verified_at = #{now}, update_time = #{now}, update_by = #{actorId}
                WHERE id = #{id} AND archived_at IS NULL AND auth_type = 'COOKIE_IMPORT'
                  AND auth_generation = #{generation} AND credential_version = #{baseVersion}
                """)
        int activateCookie(
                @Param("id") long id,
                @Param("generation") long generation,
                @Param("baseVersion") long baseVersion,
                @Param("cipher") String cipher,
                @Param("now") LocalDateTime now,
                @Param("actorId") long actorId);
    }

    @Mapper
    public interface CheckinProviderMapper extends BaseMapper<CheckinProvider> {}

    @Mapper
    public interface CheckinAuthAttemptMapper extends BaseMapper<CheckinAuthAttempt> {
        @Select("SELECT * FROM checkin_auth_attempt WHERE id = #{id} FOR UPDATE")
        CheckinAuthAttempt lock(@Param("id") long id);

        @Update("""
                UPDATE checkin_auth_attempt
                SET state = 'CANCELLED', failure_code = 'SUPERSEDED', device_code_cipher = NULL,
                    user_code_cipher = NULL, candidate_credentials_cipher = NULL, verification_uri = NULL,
                    next_poll_at = NULL, lease_owner = NULL, lease_until = NULL
                WHERE account_id = #{accountId}
                  AND state IN ('CREATED', 'PENDING', 'PROVIDER_AUTHORIZED', 'EXCHANGING')
                """)
        int cancelSuperseded(@Param("accountId") long accountId);

        @Update(
                "UPDATE checkin_auth_attempt SET state = 'CANCELLED', failure_code = 'SITE_ARCHIVED', device_code_cipher = NULL, user_code_cipher = NULL, candidate_credentials_cipher = NULL, verification_uri = NULL, next_poll_at = NULL, lease_owner = NULL, lease_until = NULL WHERE account_id IN (SELECT id FROM checkin_account WHERE site_id = #{siteId}) AND state IN ('CREATED', 'PENDING', 'PROVIDER_AUTHORIZED', 'EXCHANGING')")
        int cancelSite(@Param("siteId") long siteId);

        @Update("""
                UPDATE checkin_auth_attempt SET candidate_credentials_cipher = #{cipher}, state = 'PENDING'
                WHERE id = #{id} AND state = 'CREATED' AND kind = 'COOKIE_IMPORT'
                """)
        int stageCookie(@Param("id") long id, @Param("cipher") String cipher);

        @Update("""
                UPDATE checkin_auth_attempt
                SET state = #{state}, failure_code = #{failureCode}, device_code_cipher = NULL,
                    user_code_cipher = NULL, candidate_credentials_cipher = NULL, verification_uri = NULL,
                    next_poll_at = NULL, lease_owner = NULL, lease_until = NULL
                WHERE id = #{id} AND state = 'PENDING' AND kind = 'COOKIE_IMPORT'
                """)
        int finishCookie(@Param("id") long id, @Param("state") String state, @Param("failureCode") String failureCode);
    }
}
