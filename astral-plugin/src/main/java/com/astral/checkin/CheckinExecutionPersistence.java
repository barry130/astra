package com.astral.checkin;

import com.astral.checkin.CheckinPersistence.ConfigRow;
import com.astral.checkin.CheckinPersistence.InsertedRow;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Plugin-owned mappings discovered by the explicit package scan in CheckinPlugin. */
public final class CheckinExecutionPersistence {

    private CheckinExecutionPersistence() {}

    @Getter
    @Setter
    @TableName("checkin_workflow_version")
    public static final class CheckinWorkflowVersion extends ConfigRow {
        private Long siteId;
        private Integer versionNo;
        private String state;
        private String executorType;

        @JsonIgnore
        private String stepsJson;

        @JsonIgnore
        private String inputSchemaJson;

        @JsonIgnore
        private String capabilitiesJson;

        private String contentHash;
        private LocalDateTime publishedAt;
        private Long publishedBy;
        private LocalDateTime revokedAt;
    }

    @Getter
    @Setter
    @TableName("checkin_operation")
    public static final class CheckinOperation extends InsertedRow {
        private String operationId;
        private Long executionId;
        private String executionRef;
        private Integer attemptNo;
        private Long siteId;
        private Long accountId;
        private Long credentialVersion;
        private Long proxyLeaseId;
        private LocalDate businessDate;
        private String stepId;
        private String effectType;
        private String state;
        private String requestHash;

        @JsonIgnore
        private String remoteReference;

        @JsonIgnore
        private String evidenceJson;

        private LocalDateTime sentAt;
        private LocalDateTime confirmedAt;
        private LocalDateTime expiresAt;
    }

    @Getter
    @Setter
    @TableName("checkin_daily_result")
    public static final class CheckinDailyResult extends InsertedRow {
        private Long siteId;
        private Long accountId;
        private LocalDate businessDate;
        private String status;
        private Long executionId;
        private String executionRef;
        private String operationId;
        private String remoteSubject;
        private LocalDateTime verifiedAt;
        private LocalDateTime expiresAt;
        private String retentionSource;
        private Integer retentionVersion;

        @JsonIgnore
        private String evidenceJson;

        @JsonIgnore
        private String rewardSummaryJson;
    }

    @Getter
    @Setter
    @TableName("checkin_proxy_group")
    public static final class CheckinProxyGroup extends ConfigRow {
        private LocalDateTime deletedAt;
        private String name;
        private String strategy;
        private String stickyScope;
        private Boolean enabled;

        @JsonIgnore
        private String healthCheckUrl;

        @JsonIgnore
        private String healthPolicyJson;

        private Long selectionCursor;

        @JsonIgnore
        private String subscriptionUrlCipher;

        @JsonIgnore
        private String subscriptionPreviewCipher;

        private LocalDateTime subscriptionUpdatedAt;
        private LocalDateTime archivedAt;
    }

    @Getter
    @Setter
    @TableName("checkin_proxy_node")
    public static final class CheckinProxyNode extends ConfigRow {
        private LocalDateTime deletedAt;
        private Long groupId;
        private String scheme;
        private String host;
        private Integer port;

        @JsonIgnore
        private String usernameCipher;

        @JsonIgnore
        private String passwordCipher;

        @JsonIgnore
        private String protocolConfigCipher;

        private Integer weight;
        private Boolean enabled;
        private String healthState;
        private LocalDateTime lastCheckedAt;
        private LocalDateTime nextProbeAt;
        private Integer lastLatencyMs;
        private Integer consecutiveFailures;
        private Integer consecutiveSuccesses;
        private String probeOwner;
        private Long probeEpoch;
        private LocalDateTime probeLeaseUntil;
        private LocalDateTime archivedAt;
        private String remark;
        private String lastProbeCode;
    }

    @Getter
    @Setter
    @TableName("checkin_proxy_lease")
    public static final class CheckinProxyLease extends InsertedRow {
        private Long accountId;
        private Long executionId;
        private Long authAttemptId;
        private Long sessionGeneration;
        private Long groupId;
        private Long nodeId;
        private String scope;
        private String scopeRef;
        private String state;
        private LocalDateTime expiresAt;
        private LocalDateTime lastUsedAt;
        private LocalDateTime firstUsedAt;
    }

    @Mapper
    public interface CheckinWorkflowVersionMapper extends BaseMapper<CheckinWorkflowVersion> {
        @Select("SELECT * FROM checkin_workflow_version WHERE id = #{id} FOR UPDATE")
        CheckinWorkflowVersion lock(@Param("id") long id);

        @Update("""
                UPDATE checkin_workflow_version SET state = 'PUBLISHED', published_at = #{now},
                    published_by = #{actorId}, update_by = #{actorId}, update_time = #{now}
                WHERE id = #{id} AND site_id = #{siteId} AND state = 'DRAFT' AND revoked_at IS NULL
                """)
        int publish(
                @Param("id") long id,
                @Param("siteId") long siteId,
                @Param("now") LocalDateTime now,
                @Param("actorId") long actorId);
    }

    @Mapper
    public interface CheckinOperationMapper extends BaseMapper<CheckinOperation> {}

    @Mapper
    public interface CheckinDailyResultMapper extends BaseMapper<CheckinDailyResult> {}

    @Mapper
    public interface CheckinProxyGroupMapper extends BaseMapper<CheckinProxyGroup> {}

    @Mapper
    public interface CheckinProxyNodeMapper extends BaseMapper<CheckinProxyNode> {}

    @Mapper
    public interface CheckinProxyLeaseMapper extends BaseMapper<CheckinProxyLease> {}
}
