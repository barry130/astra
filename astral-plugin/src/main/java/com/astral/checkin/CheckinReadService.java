package com.astral.checkin;

import com.astral.checkin.CheckinDtos.AccountView;
import com.astral.checkin.CheckinDtos.ProviderView;
import com.astral.checkin.CheckinDtos.SiteView;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResult;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroup;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNode;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersion;
import com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersionMapper;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/** Read models for trusted callers. SQL and response projections separately restrict each resource. */
@Service
public class CheckinReadService {

    private static final String SITE_COLUMNS = "id,site_code,name,base_url,allowed_origins_json,template_type,"
            + "executor_type,business_timezone,day_reset_at,published_workflow_id,default_use_proxy_pool,"
            + "default_proxy_group_id,enabled,version";
    // The first slice maps nullable secret fields to booleans. Select a presence sentinel in place of the ciphertext.
    private static final String ACCOUNT_COLUMNS = "id,site_id,label,expected_subject,job_definition_id,auth_type,"
            + "provider_id,site_adapter_type,use_proxy_pool,proxy_group_id,enabled,version,credential_version,"
            + "session_health,last_verified_at," + present("cookie_jar_cipher") + "," + present("access_token_cipher")
            + "," + present("refresh_token_cipher");
    private static final String PROVIDER_COLUMNS =
            "id,provider_code,name,adapter_type,enabled,version," + present("client_secret_cipher");
    private static final String WORKFLOW_COLUMNS =
            "id,site_id,version_no,state,executor_type,content_hash,published_at,published_by,revoked_at,version";
    private static final String PROXY_GROUP_COLUMNS = "id,name,strategy,sticky_scope,enabled,version,archived_at";
    private static final String PROXY_NODE_COLUMNS = "id,group_id,scheme,host,port,weight,enabled,health_state,"
            + "last_checked_at,last_latency_ms,version,archived_at,remark,last_probe_code," + present("username_cipher")
            + "," + present("password_cipher");
    private static final String DAILY_COLUMNS =
            "id,site_id,account_id,business_date,status,execution_id,execution_ref,operation_id,verified_at";

    private final PluginRegistry plugins;
    private final CheckinSiteMapper sites;
    private final CheckinAccountMapper accounts;
    private final CheckinProviderMapper providers;
    private final CheckinWorkflowVersionMapper workflows;
    private final CheckinProxyGroupMapper groups;
    private final CheckinProxyNodeMapper nodes;
    private final CheckinDailyResultMapper dailyResults;

    CheckinReadService(
            PluginRegistry plugins,
            CheckinSiteMapper sites,
            CheckinAccountMapper accounts,
            CheckinProviderMapper providers,
            CheckinWorkflowVersionMapper workflows,
            CheckinProxyGroupMapper groups,
            CheckinProxyNodeMapper nodes,
            CheckinDailyResultMapper dailyResults) {
        this.plugins = plugins;
        this.sites = sites;
        this.accounts = accounts;
        this.providers = providers;
        this.workflows = workflows;
        this.groups = groups;
        this.nodes = nodes;
        this.dailyResults = dailyResults;
    }

    public PageView<SiteView> sites(int pageNum, int pageSize, Boolean enabled) {
        requireEnabled();
        return page(
                sites,
                pageNum,
                pageSize,
                new QueryWrapper<CheckinSite>()
                        .select(SITE_COLUMNS)
                        .eq(enabled != null, "enabled", enabled)
                        .orderByAsc("id"),
                CheckinService::siteView);
    }

    public SiteView site(long siteId) {
        requireEnabled();
        return detail(sites, siteId, new QueryWrapper<CheckinSite>().select(SITE_COLUMNS), CheckinService::siteView);
    }

    public PageView<AccountView> accounts(int pageNum, int pageSize, Long siteId, Boolean enabled) {
        requireEnabled();
        return page(
                accounts,
                pageNum,
                pageSize,
                accountQuery()
                        .eq(siteId != null, "site_id", optionalId(siteId))
                        .eq(enabled != null, "enabled", enabled)
                        .orderByAsc("id"),
                CheckinService::accountView);
    }

    public AccountView account(long accountId) {
        requireEnabled();
        return detail(accounts, accountId, accountQuery(), CheckinService::accountView);
    }

    public PageView<ProviderView> providers(int pageNum, int pageSize, Boolean enabled) {
        requireEnabled();
        return page(
                providers,
                pageNum,
                pageSize,
                new QueryWrapper<CheckinProvider>()
                        .select(PROVIDER_COLUMNS)
                        .eq(enabled != null, "enabled", enabled)
                        .orderByAsc("id"),
                CheckinService::providerView);
    }

    public ProviderView provider(long providerId) {
        requireEnabled();
        return detail(
                providers,
                providerId,
                new QueryWrapper<CheckinProvider>().select(PROVIDER_COLUMNS),
                CheckinService::providerView);
    }

    public PageView<WorkflowView> workflows(int pageNum, int pageSize, long siteId, WorkflowState state) {
        requireEnabled();
        return page(
                workflows,
                pageNum,
                pageSize,
                new QueryWrapper<CheckinWorkflowVersion>()
                        .select(WORKFLOW_COLUMNS)
                        .eq("site_id", validId(siteId))
                        .eq(state != null, "state", state == null ? null : state.name())
                        .orderByDesc("version_no", "id"),
                CheckinReadService::workflowView);
    }

    public WorkflowView workflow(long workflowVersionId) {
        requireEnabled();
        return detail(
                workflows,
                workflowVersionId,
                new QueryWrapper<CheckinWorkflowVersion>().select(WORKFLOW_COLUMNS),
                CheckinReadService::workflowView);
    }

    public PageView<ProxyGroupView> groups(int pageNum, int pageSize, Boolean enabled) {
        requireEnabled();
        return page(
                groups,
                pageNum,
                pageSize,
                new QueryWrapper<CheckinProxyGroup>()
                        .select(PROXY_GROUP_COLUMNS)
                        .isNull("deleted_at")
                        .eq(enabled != null, "enabled", enabled)
                        .orderByAsc("id"),
                CheckinReadService::groupView);
    }

    public ProxyGroupView group(long groupId) {
        requireEnabled();
        return detail(
                groups,
                groupId,
                new QueryWrapper<CheckinProxyGroup>()
                        .select(PROXY_GROUP_COLUMNS)
                        .isNull("deleted_at"),
                CheckinReadService::groupView);
    }

    public PageView<ProxyNodeView> nodes(int pageNum, int pageSize, Long groupId, Boolean enabled, ProxyHealth health) {
        requireEnabled();
        return page(
                nodes,
                pageNum,
                pageSize,
                new QueryWrapper<CheckinProxyNode>()
                        .select(PROXY_NODE_COLUMNS)
                        .isNull("deleted_at")
                        .eq(groupId != null, "group_id", optionalId(groupId))
                        .eq(enabled != null, "enabled", enabled)
                        .eq(health != null, "health_state", health == null ? null : health.name())
                        .orderByAsc("id"),
                CheckinReadService::nodeView);
    }

    public ProxyNodeView node(long nodeId) {
        requireEnabled();
        return detail(
                nodes,
                nodeId,
                new QueryWrapper<CheckinProxyNode>().select(PROXY_NODE_COLUMNS).isNull("deleted_at"),
                CheckinReadService::nodeView);
    }

    public PageView<DailyResultView> dailyResults(
            int pageNum, int pageSize, Long siteId, Long accountId, LocalDate fromDate, LocalDate toDate) {
        requireEnabled();
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
            throw new IllegalArgumentException("fromDate must be on or before toDate");
        }
        return page(
                dailyResults,
                pageNum,
                pageSize,
                new QueryWrapper<CheckinDailyResult>()
                        .select(DAILY_COLUMNS)
                        .eq(siteId != null, "site_id", optionalId(siteId))
                        .eq(accountId != null, "account_id", optionalId(accountId))
                        .ge(fromDate != null, "business_date", fromDate)
                        .le(toDate != null, "business_date", toDate)
                        .orderByDesc("business_date", "id"),
                CheckinReadService::dailyView);
    }

    public DailyResultView dailyResult(long resultId) {
        requireEnabled();
        return detail(
                dailyResults,
                resultId,
                new QueryWrapper<CheckinDailyResult>().select(DAILY_COLUMNS),
                CheckinReadService::dailyView);
    }

    private static QueryWrapper<CheckinAccount> accountQuery() {
        return new QueryWrapper<CheckinAccount>().select(ACCOUNT_COLUMNS).gt("job_definition_id", 0L);
    }

    private static <R, V> PageView<V> page(
            BaseMapper<R> mapper, int pageNum, int pageSize, QueryWrapper<R> query, Function<R, V> toView) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("pageNum must be positive and pageSize must be between 1 and 100");
        }
        Page<R> result = mapper.selectPage(new Page<>(pageNum, pageSize), query);
        return new PageView<>(result.getRecords().stream().map(toView).toList(), result.getTotal(), pageNum, pageSize);
    }

    private static <R, V> V detail(BaseMapper<R> mapper, long id, QueryWrapper<R> query, Function<R, V> toView) {
        R row = mapper.selectOne(query.eq("id", validId(id)));
        if (row == null) {
            throw BusinessException.of("Check-in record not found");
        }
        return toView.apply(row);
    }

    private void requireEnabled() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            throw BusinessException.of("Check-in plugin unavailable");
        }
    }

    private static long validId(long id) {
        if (id <= 0) {
            throw new IllegalArgumentException("ID must be positive");
        }
        return id;
    }

    private static Long optionalId(Long id) {
        return id == null ? null : validId(id);
    }

    private static String present(String field) {
        return "CASE WHEN " + field + " IS NOT NULL THEN 'present' END AS " + field;
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    private static OffsetDateTime utc(LocalDateTime value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    static WorkflowView workflowView(CheckinWorkflowVersion row) {
        return new WorkflowView(
                id(row.getId()),
                id(row.getSiteId()),
                row.getVersionNo(),
                row.getState(),
                row.getExecutorType(),
                row.getContentHash(),
                utc(row.getPublishedAt()),
                id(row.getPublishedBy()),
                utc(row.getRevokedAt()),
                row.getVersion());
    }

    static ProxyGroupView groupView(CheckinProxyGroup row) {
        return new ProxyGroupView(
                id(row.getId()),
                row.getName(),
                row.getStrategy(),
                row.getStickyScope(),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getVersion(),
                utc(row.getArchivedAt()));
    }

    static ProxyNodeView nodeView(CheckinProxyNode row) {
        return new ProxyNodeView(
                id(row.getId()),
                id(row.getGroupId()),
                row.getScheme(),
                row.getHost(),
                row.getPort(),
                row.getWeight(),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getHealthState(),
                utc(row.getLastCheckedAt()),
                row.getLastLatencyMs(),
                row.getUsernameCipher() != null,
                row.getPasswordCipher() != null,
                row.getVersion(),
                utc(row.getArchivedAt()),
                row.getRemark(),
                row.getLastProbeCode());
    }

    static DailyResultView dailyView(CheckinDailyResult row) {
        return new DailyResultView(
                id(row.getId()),
                id(row.getSiteId()),
                id(row.getAccountId()),
                row.getBusinessDate(),
                row.getStatus(),
                id(row.getExecutionId()),
                row.getExecutionRef(),
                row.getOperationId(),
                utc(row.getVerifiedAt()));
    }

    public enum WorkflowState {
        DRAFT,
        PUBLISHED,
        REVOKED
    }

    public enum ProxyHealth {
        UNKNOWN,
        HEALTHY,
        UNHEALTHY,
        DISABLED
    }

    public record PageView<T>(List<T> records, long total, int pageNum, int pageSize) {}

    public record WorkflowView(
            String id,
            String siteId,
            Integer versionNo,
            String state,
            String executorType,
            String contentHash,
            OffsetDateTime publishedAt,
            String publishedBy,
            OffsetDateTime revokedAt,
            Integer version) {}

    public record ProxyGroupView(
            String id,
            String name,
            String strategy,
            String stickyScope,
            boolean enabled,
            Integer version,
            OffsetDateTime archivedAt) {}

    public record ProxyNodeView(
            String id,
            String groupId,
            String scheme,
            String host,
            Integer port,
            Integer weight,
            boolean enabled,
            String healthState,
            OffsetDateTime lastCheckedAt,
            Integer lastLatencyMs,
            boolean hasUsername,
            boolean hasPassword,
            Integer version,
            OffsetDateTime archivedAt,
            String remark,
            String lastProbeCode) {}

    public record DailyResultView(
            String id,
            String siteId,
            String accountId,
            LocalDate businessDate,
            String status,
            String executionId,
            String executionRef,
            String operationId,
            OffsetDateTime verifiedAt) {}
}
