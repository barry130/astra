package com.astral.checkin.proxy;

import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroup;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLease;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNode;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.CheckinPlugin;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.plugin.api.PluginRegistry;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Coordinates group/node writes, route identity and health probe fencing across workers. */
@Service
public final class CheckinProxyService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String NAMESPACE = CheckinPlugin.ID;
    private static final int TTL_MINUTES = 15;
    private static final int PROBE_LIMIT = 4;
    private static final Set<String> STRATEGIES = Set.of("ROUND_ROBIN", "WEIGHTED_RANDOM", "LOWEST_LATENCY");
    private static final Set<String> SCHEMES = Set.of("HTTP", "HTTPS", "SOCKS5", "VLESS", "HYSTERIA2");

    private final JdbcTemplate jdbc;
    private final CheckinProxyGroupMapper groups;
    private final CheckinProxyNodeMapper nodes;
    private final CheckinProxyLeaseMapper leases;
    private final JobAuditEventMapper audits;
    private final JobCredentialVault vault;
    private final PluginRegistry plugins;
    private final TransactionTemplate tx;

    public CheckinProxyService(
            JdbcTemplate jdbc,
            CheckinProxyGroupMapper groups,
            CheckinProxyNodeMapper nodes,
            CheckinProxyLeaseMapper leases,
            JobAuditEventMapper audits,
            JobCredentialVault vault,
            PluginRegistry plugins,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.groups = groups;
        this.nodes = nodes;
        this.leases = leases;
        this.audits = audits;
        this.vault = vault;
        this.plugins = plugins;
        this.tx = new JobTransactionTemplate(transactions);
    }

    public GroupView groupSettings(long id) {
        requireEnabled();
        return groupView(group(id, false));
    }

    public NodeView nodeSettings(long id) {
        requireEnabled();
        return nodeView(node(id, false));
    }

    public GroupView createGroup(long actor, GroupInput input) {
        requireEnabled();
        positive(actor);
        Objects.requireNonNull(input, "Group input is required");
        if (input.expectedVersion() != null || input.enabled() == null || input.clearHealthCheckUrl() != null) {
            throw invalid("Complete group input is required");
        }
        String name = text(input.name(), 128, "name");
        String strategy = enumeration(input.strategy(), STRATEGIES, "strategy");
        String sticky = enumeration(input.stickyScope(), Set.of("EXECUTION", "SESSION"), "stickyScope");
        String url = healthUrl(input.healthCheckUrl());
        HealthPolicy policy = validatedPolicy(input.healthPolicy());
        if (input.enabled() && url == null) throw invalid("Enabled groups require a probe URL");
        try {
            return tx.execute(status -> {
                var row = new CheckinProxyGroup();
                row.setName(name);
                row.setStrategy(strategy);
                row.setStickyScope(sticky);
                row.setEnabled(input.enabled());
                row.setHealthCheckUrl(url);
                row.setHealthPolicyJson(JSON.writeValueAsString(policy));
                row.setSelectionCursor(0L);
                row.setCreateTime(now());
                row.setUpdateTime(row.getCreateTime());
                row.setCreateBy(actor);
                row.setUpdateBy(actor);
                row.setVersion(1);
                int inserted = groups.insert(row);
                requireInsert(inserted, row.getId());
                audit(actor, "PROXY_GROUP", row.getId(), "CREATE", null, 1, false);
                return groupView(group(row.getId(), false));
            });
        } catch (DuplicateKeyException ex) {
            throw invalid("PROXY_GROUP_NAME_CONFLICT");
        }
    }

    public GroupView updateGroup(long actor, long id, GroupInput input) {
        requireEnabled();
        positive(actor);
        Objects.requireNonNull(input, "Group input is required");
        try {
            return tx.execute(status -> {
                Group previous = group(id, true);
                requireVersion(previous.version(), input.expectedVersion(), previous.archived());
                if (Boolean.TRUE.equals(input.clearHealthCheckUrl()) && input.healthCheckUrl() != null) {
                    throw invalid("Conflicting health check actions");
                }
                String name = input.name() == null ? null : text(input.name(), 128, "name");
                String strategy =
                        input.strategy() == null ? null : enumeration(input.strategy(), STRATEGIES, "strategy");
                String sticky = input.stickyScope() == null
                        ? null
                        : enumeration(input.stickyScope(), Set.of("EXECUTION", "SESSION"), "stickyScope");
                if (sticky != null && !sticky.equals(previous.sticky()) && groupInUse(id)) {
                    throw invalid("PROXY_GROUP_IN_USE");
                }
                boolean clearUrl = Boolean.TRUE.equals(input.clearHealthCheckUrl());
                String url = healthUrl(input.healthCheckUrl());
                boolean enabled = input.enabled() == null ? previous.enabled() : input.enabled();
                if (enabled && (clearUrl || url == null && previous.url() == null)) {
                    throw invalid("Enabled groups require a probe URL");
                }
                String policy = input.healthPolicy() == null
                        ? null
                        : JSON.writeValueAsString(validatedPolicy(input.healthPolicy()));
                jdbc.update("""
                        UPDATE checkin_proxy_group SET name=COALESCE(?,name), strategy=COALESCE(?,strategy),
                            sticky_scope=COALESCE(?,sticky_scope), enabled=COALESCE(?,enabled),
                            health_check_url=CASE WHEN ? THEN NULL ELSE COALESCE(?,health_check_url) END,
                            health_policy_json=COALESCE(?,health_policy_json), version=version+1, update_by=?, update_time=?
                        WHERE id=?
                        """, name, strategy, sticky, input.enabled(), clearUrl, url, policy, actor, now(), id);
                if (previous.enabled() != enabled || clearUrl || url != null || policy != null) {
                    jdbc.update("""
                            UPDATE checkin_proxy_node SET health_state=CASE WHEN enabled THEN 'UNKNOWN' ELSE 'DISABLED' END,
                                last_probe_code=NULL, next_probe_at=?, consecutive_failures=0, consecutive_successes=0
                            WHERE group_id=? AND archived_at IS NULL
                            """, now(), id);
                }
                audit(actor, "PROXY_GROUP", id, "UPDATE", previous.version(), previous.version() + 1, false);
                return groupView(group(id, false));
            });
        } catch (DuplicateKeyException ex) {
            throw invalid("PROXY_GROUP_NAME_CONFLICT");
        }
    }

    public NodeView createNode(long actor, NodeInput input) {
        requireEnabled();
        positive(actor);
        Objects.requireNonNull(input, "Node input is required");
        if (input.expectedVersion() != null
                || input.groupId() == null
                || input.enabled() == null
                || input.clearCredentials() != null) throw invalid("Complete node input is required");
        long groupId = positive(Long.parseLong(input.groupId()));
        String scheme = proxyScheme(input.scheme());
        ProxyProfile profile = profile(scheme, input.proxyUri());
        String host = profile == null ? proxyHost(input.host()) : profile.host();
        int port = profile == null ? range(input.port(), 1, 65535, "port") : profile.port();
        validateProfileEndpoint(profile, input.host(), input.port());
        int weight = range(input.weight(), 1, 10000, "weight");
        String remark = optionalText(input.remark(), 512, "remark");
        validateCredentials(input.username(), input.password());
        validateProtocolCredentials(scheme, input.username(), input.password());
        return tx.execute(status -> {
            if (group(groupId, true).archived()) throw invalid("PROXY_GROUP_UNAVAILABLE");
            var row = new CheckinProxyNode();
            row.setGroupId(groupId);
            row.setScheme(scheme);
            row.setHost(host);
            row.setPort(port);
            row.setWeight(weight);
            row.setEnabled(input.enabled());
            row.setHealthState(input.enabled() ? "UNKNOWN" : "DISABLED");
            row.setNextProbeAt(input.enabled() ? now() : null);
            row.setVersion(1);
            row.setCreateBy(actor);
            row.setUpdateBy(actor);
            row.setCreateTime(now());
            row.setUpdateTime(row.getCreateTime());
            int inserted = nodes.insert(row);
            requireInsert(inserted, row.getId());
            jdbc.update(
                    "UPDATE checkin_proxy_node SET remark=?,username_cipher=?,password_cipher=?,protocol_config_cipher=? WHERE id=?",
                    remark,
                    seal(row.getId(), "username_cipher", 1, input.username()),
                    seal(row.getId(), "password_cipher", 1, input.password()),
                    seal(row.getId(), "protocol_config_cipher", 1, input.proxyUri()),
                    row.getId());
            audit(actor, "PROXY_NODE", row.getId(), "CREATE", null, 1, input.username() != null || profile != null);
            return nodeView(node(row.getId(), false));
        });
    }

    public NodeView updateNode(long actor, long id, NodeInput input) {
        requireEnabled();
        positive(actor);
        Objects.requireNonNull(input, "Node input is required");
        return tx.execute(status -> {
            Node hint = node(id, false);
            group(hint.groupId(), true);
            Node old = node(id, true);
            requireVersion(old.version(), input.expectedVersion(), old.archived());
            if (input.groupId() != null && Long.parseLong(input.groupId()) != old.groupId()) {
                throw invalid("PROXY_NODE_GROUP_IMMUTABLE");
            }
            boolean clear = Boolean.TRUE.equals(input.clearCredentials());
            if (clear && (input.username() != null || input.password() != null)) {
                throw invalid("Conflicting proxy credential actions");
            }
            validateCredentials(input.username(), input.password());
            String scheme = input.scheme() == null ? null : proxyScheme(input.scheme());
            String effectiveScheme = scheme == null ? old.scheme() : scheme;
            boolean linked = ProxyProfile.usesLink(effectiveScheme);
            boolean protocolChanged = input.proxyUri() != null || !linked && old.protocolConfigCipher() != null;
            String protocolConfig = linked && input.proxyUri() == null
                    ? open(id, "protocol_config_cipher", old.protocolConfigCipher())
                    : input.proxyUri();
            ProxyProfile profile = profile(effectiveScheme, protocolConfig);
            if (linked && clear) throw invalid(effectiveScheme + " 认证不能清空，请填写新的分享链接");
            validateProfileEndpoint(profile, input.host(), input.port());
            boolean credentials = (clear && old.usernameCipher() != null)
                    || input.username() != null
                    || linked && old.usernameCipher() != null;
            String user = input.username() != null
                    ? input.username()
                    : clear || linked ? null : open(id, "username_cipher", old.usernameCipher());
            String secret = input.password() != null
                    ? input.password()
                    : clear || linked ? null : open(id, "password_cipher", old.passwordCipher());
            validateProtocolCredentials(effectiveScheme, user, secret);
            String host = input.host() == null ? null : proxyHost(input.host());
            Integer port = input.port() == null ? null : range(input.port(), 1, 65535, "port");
            if (profile != null) {
                host = profile.host();
                port = profile.port();
            }
            Integer weight = input.weight() == null ? null : range(input.weight(), 1, 10000, "weight");
            String remark = optionalText(input.remark(), 512, "remark");
            boolean endpointChanged = credentials
                    || protocolChanged
                    || scheme != null && !scheme.equals(old.scheme())
                    || host != null && !host.equals(old.host())
                    || port != null && port != old.port();
            if (endpointChanged && liveNode(id)) throw invalid("PROXY_NODE_IN_USE");
            boolean enabled = input.enabled() == null ? old.enabled() : input.enabled();
            int version = Math.incrementExact(old.version());
            boolean resetProbe = endpointChanged || enabled != old.enabled();
            jdbc.update(
                    """
                    UPDATE checkin_proxy_node SET scheme=COALESCE(?,scheme), host=COALESCE(?,host),
                        port=COALESCE(?,port), weight=COALESCE(?,weight), remark=COALESCE(?,remark),
                        username_cipher=CASE WHEN ? THEN ? ELSE username_cipher END,
                        password_cipher=CASE WHEN ? THEN ? ELSE password_cipher END,
                        protocol_config_cipher=CASE WHEN ? THEN ? ELSE protocol_config_cipher END,
                        enabled=COALESCE(?,enabled), version=?, update_by=?, update_time=?,
                        health_state=CASE WHEN ? THEN ? ELSE health_state END,
                        next_probe_at=CASE WHEN ? THEN ? ELSE next_probe_at END,
                        last_probe_code=CASE WHEN ? THEN NULL ELSE last_probe_code END,
                        consecutive_failures=CASE WHEN ? THEN 0 ELSE consecutive_failures END,
                        consecutive_successes=CASE WHEN ? THEN 0 ELSE consecutive_successes END
                    WHERE id=?
                    """,
                    scheme,
                    host,
                    port,
                    weight,
                    remark,
                    credentials,
                    seal(id, "username_cipher", version, input.username()),
                    credentials,
                    seal(id, "password_cipher", version, input.password()),
                    protocolChanged,
                    seal(id, "protocol_config_cipher", version, linked ? protocolConfig : null),
                    input.enabled(),
                    version,
                    actor,
                    now(),
                    resetProbe,
                    enabled ? "UNKNOWN" : "DISABLED",
                    resetProbe,
                    enabled ? now() : null,
                    resetProbe,
                    resetProbe,
                    resetProbe,
                    id);
            audit(actor, "PROXY_NODE", id, "UPDATE", old.version(), version, credentials || protocolChanged);
            return nodeView(node(id, false));
        });
    }

    public void archiveGroup(long actor, long id, int expectedVersion) {
        requireEnabled();
        positive(actor);
        tx.executeWithoutResult(status -> {
            Group row = group(id, true);
            requireVersion(row.version(), expectedVersion, row.archived());
            if (row.enabled() || groupInUse(id) || exists("""
                    SELECT 1 FROM checkin_account WHERE proxy_group_id=?
                    UNION ALL SELECT 1 FROM checkin_site WHERE default_proxy_group_id=?
                    UNION ALL SELECT 1 FROM checkin_proxy_node WHERE group_id=? AND archived_at IS NULL
                    """, id, id, id)) throw invalid("PROXY_GROUP_IN_USE");
            jdbc.update(
                    "UPDATE checkin_proxy_group SET archived_at=?,version=version+1,update_by=?,update_time=?,subscription_url_cipher=NULL,subscription_preview_cipher=NULL WHERE id=?",
                    now(),
                    actor,
                    now(),
                    id);
            audit(actor, "PROXY_GROUP", id, "ARCHIVE", row.version(), row.version() + 1, false);
        });
    }

    public void archiveNode(long actor, long id, int expectedVersion) {
        requireEnabled();
        positive(actor);
        tx.executeWithoutResult(status -> {
            Node hint = node(id, false);
            group(hint.groupId(), true);
            Node row = node(id, true);
            requireVersion(row.version(), expectedVersion, row.archived());
            if (row.enabled() || liveNode(id)) throw invalid("PROXY_NODE_IN_USE");
            jdbc.update("""
                    UPDATE checkin_proxy_node SET archived_at=?,version=version+1,update_by=?,update_time=?,
                        username_cipher=NULL,password_cipher=NULL,protocol_config_cipher=NULL,next_probe_at=NULL WHERE id=?
                    """, now(), actor, now(), id);
            audit(actor, "PROXY_NODE", id, "ARCHIVE", row.version(), row.version() + 1, row.usernameCipher() != null);
        });
    }

    public GroupView restoreGroup(long actor, long id, GroupInput input) {
        requireEnabled();
        positive(actor);
        Objects.requireNonNull(input, "Group input is required");
        return tx.execute(status -> {
            Group row = group(id, true);
            requireArchived(row.version(), input.expectedVersion(), row.archived());
            if (!Boolean.TRUE.equals(input.enabled())) throw invalid("重新启用时必须启用分组");
            jdbc.update("UPDATE checkin_proxy_group SET archived_at=NULL WHERE id=?", id);
            GroupView result = updateGroup(actor, id, input);
            audit(actor, "PROXY_GROUP", id, "RESTORE", row.version(), result.version(), false);
            return result;
        });
    }

    public NodeView restoreNode(long actor, long id, NodeInput input) {
        requireEnabled();
        positive(actor);
        Objects.requireNonNull(input, "Node input is required");
        return tx.execute(status -> {
            Node hint = node(id, false);
            if (group(hint.groupId(), true).archived()) throw invalid("请先重新启用所属分组");
            Node row = node(id, true);
            requireArchived(row.version(), input.expectedVersion(), row.archived());
            if (!Boolean.TRUE.equals(input.enabled())) throw invalid("重新启用时必须启用节点");
            if (ProxyProfile.usesLink(input.scheme() == null ? row.scheme() : input.scheme())
                    && input.proxyUri() == null) throw invalid("归档已清除认证配置，请重新填写分享链接");
            jdbc.update("""
                    UPDATE checkin_proxy_node SET archived_at=NULL,last_checked_at=NULL,last_latency_ms=NULL,
                        probe_owner=NULL,probe_lease_until=NULL WHERE id=?
                    """, id);
            NodeView result = updateNode(actor, id, input);
            audit(actor, "PROXY_NODE", id, "RESTORE", row.version(), result.version(), true);
            return result;
        });
    }

    public void deleteNode(long actor, long id, int expectedVersion) {
        requireEnabled();
        positive(actor);
        tx.executeWithoutResult(status -> {
            Node hint = node(id, false);
            group(hint.groupId(), true);
            Node row = node(id, true);
            requireArchived(row.version(), expectedVersion, row.archived());
            if (row.enabled() || liveNode(id)) throw invalid("PROXY_NODE_IN_USE");
            jdbc.update(
                    "UPDATE checkin_proxy_node SET deleted_at=?,version=version+1,update_by=?,update_time=? WHERE id=?",
                    now(),
                    actor,
                    now(),
                    id);
            audit(actor, "PROXY_NODE", id, "DELETE", row.version(), row.version() + 1, false);
        });
    }

    public void deleteGroup(long actor, long id, int expectedVersion) {
        requireEnabled();
        positive(actor);
        tx.executeWithoutResult(status -> {
            Group row = group(id, true);
            requireArchived(row.version(), expectedVersion, row.archived());
            if (row.enabled() || groupInUse(id) || exists("""
                    SELECT 1 FROM checkin_account WHERE proxy_group_id=?
                    UNION ALL SELECT 1 FROM checkin_site WHERE default_proxy_group_id=?
                    UNION ALL SELECT 1 FROM checkin_proxy_node
                        WHERE group_id=? AND deleted_at IS NULL AND (archived_at IS NULL OR enabled)
                    """, id, id, id)) throw invalid("PROXY_GROUP_IN_USE");
            jdbc.update("""
                    UPDATE checkin_proxy_node SET deleted_at=?,version=version+1,update_by=?,update_time=?
                    WHERE group_id=? AND deleted_at IS NULL
                    """, now(), actor, now(), id);
            jdbc.update(
                    "UPDATE checkin_proxy_group SET deleted_at=?,version=version+1,update_by=?,update_time=? WHERE id=?",
                    now(),
                    actor,
                    now(),
                    id);
            audit(actor, "PROXY_GROUP", id, "DELETE", row.version(), row.version() + 1, false);
        });
    }

    public UnhealthyNodeDeleteResult deleteUnhealthyNodes(long actor, long groupId) {
        requireEnabled();
        positive(actor);
        return tx.execute(status -> {
            group(groupId, true);
            List<Long> candidates = jdbc.queryForList("""
                    SELECT id FROM checkin_proxy_node
                    WHERE group_id=? AND deleted_at IS NULL AND health_state='UNHEALTHY'
                    ORDER BY id FOR UPDATE
                    """, Long.class, groupId);
            LocalDateTime deletedAt = now();
            int deleted = 0;
            int inUse = 0;
            int probing = 0;
            for (long nodeId : candidates) {
                Node row = node(nodeId, false);
                if (liveNode(nodeId)) {
                    inUse++;
                } else if (row.probeUntil() != null && row.probeUntil().isAfter(deletedAt)) {
                    probing++;
                } else {
                    jdbc.update("""
                            UPDATE checkin_proxy_node SET enabled=FALSE,health_state='DISABLED',
                                archived_at=COALESCE(archived_at,?),deleted_at=?,version=version+1,
                                update_by=?,update_time=?,username_cipher=NULL,password_cipher=NULL,
                                protocol_config_cipher=NULL,next_probe_at=NULL,probe_owner=NULL,probe_lease_until=NULL
                            WHERE id=?
                            """, deletedAt, deletedAt, actor, deletedAt, nodeId);
                    audit(
                            actor,
                            "PROXY_NODE",
                            nodeId,
                            "DELETE_UNHEALTHY",
                            row.version(),
                            row.version() + 1,
                            row.usernameCipher() != null
                                    || row.passwordCipher() != null
                                    || row.protocolConfigCipher() != null);
                    deleted++;
                }
            }
            return new UnhealthyNodeDeleteResult(deleted, inUse, probing);
        });
    }

    private static void requireArchived(int actual, Integer expected, boolean archived) {
        requireVersion(actual, expected, false);
        if (!archived) throw invalid("仅已归档的记录允许此操作");
    }

    /** Null group is explicit direct mode; a configured proxy is never downgraded to direct. */
    public ProxyRoute acquire(
            long accountId, Long groupId, Long executionId, Long authAttemptId, Long sessionGeneration) {
        if (executionId != null && authAttemptId != null || sessionGeneration != null && sessionGeneration < 0) {
            throw new IllegalArgumentException("Invalid route identity");
        }
        return tx.execute(status -> {
            var account = lockAccount(accountId);
            if (account.archived()
                    || authAttemptId == null && !account.enabled()
                    || !Objects.equals(groupId, account.groupId())) throw new ProxyUnavailable();
            if (authAttemptId != null && !exists("""
                            SELECT 1 FROM checkin_auth_attempt a
                            JOIN checkin_account c ON c.id=a.account_id
                            WHERE a.id=? AND a.account_id=? AND a.generation=c.auth_generation
                              AND a.state IN ('CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING')
                            """, authAttemptId, accountId)) throw new ProxyUnavailable();
            if (groupId == null) return ProxyRoute.direct();
            String scope = authAttemptId != null ? "AUTH" : executionId != null ? "EXECUTION" : "SESSION";
            String ref = authAttemptId != null
                    ? Long.toString(authAttemptId)
                    : executionId != null ? Long.toString(executionId) : sessionRef(accountId, sessionGeneration);
            if (executionId != null
                    && !exists(
                            "SELECT 1 FROM job_execution WHERE id=? AND definition_id=?",
                            executionId,
                            account.definitionId())) throw new ProxyUnavailable();
            Group group = routingGroup(groupId);
            Lease prior = findLease(scope, ref);
            if (prior != null) {
                if (prior.accountId() != accountId || prior.groupId() != groupId) throw new ProxyUnavailable();
                if ("QUARANTINED".equals(prior.state())) return route(prior.id(), usableNode(prior.nodeId(), groupId));
                touch(prior.id());
                return route(prior.id(), usableNode(prior.nodeId(), groupId));
            }
            if (sessionGeneration != null && account.generation() != sessionGeneration) throw new ProxyUnavailable();
            Lease session = (authAttemptId == null && executionId != null && sessionGeneration != null)
                    ? findLease("SESSION", sessionRef(accountId, sessionGeneration))
                    : null;
            Node selected;
            if (session != null) {
                if (session.groupId() != groupId || !"ACTIVE".equals(session.state())) throw new ProxyUnavailable();
                selected = usableNode(session.nodeId(), groupId);
            } else {
                selected = selectNode(group, null);
            }
            ProxyRoute result = insertLease(
                    accountId,
                    group,
                    selected,
                    scope,
                    ref,
                    executionId,
                    authAttemptId,
                    "SESSION".equals(scope) ? sessionGeneration : null);
            if (session != null && "EXECUTION".equals(group.sticky())) {
                jdbc.update(
                        "UPDATE checkin_proxy_lease SET state='RELEASED', expires_at=NULL WHERE id=?", session.id());
            }
            return result;
        });
    }

    /** Promote the verified authorization route in the transaction that installs the new session. */
    public ProxyRoute promoteAuth(ProxyRoute route, long sessionGeneration) {
        if (route.isDirect()) return route;
        return tx.execute(status -> {
            Lease lease = requireRoute(route);
            Account account = lockAccount(lease.accountId());
            Group group = routingGroup(lease.groupId());
            Node node = usableNode(lease.nodeId(), group.id());
            lease = requireRoute(route);
            if (!"AUTH".equals(lease.scope())
                    || !"ACTIVE".equals(lease.state())
                    || account.archived()
                    || account.generation() != sessionGeneration
                    || !Objects.equals(account.groupId(), group.id())) {
                throw new ProxyUnavailable();
            }
            String ref = sessionRef(lease.accountId(), sessionGeneration);
            Lease prior = findLease("SESSION", ref);
            if (prior != null && prior.nodeId() != node.id()) throw new ProxyUnavailable();
            ProxyRoute session = prior == null
                    ? insertLease(lease.accountId(), group, node, "SESSION", ref, null, null, sessionGeneration)
                    : route(prior.id(), node);
            jdbc.update("UPDATE checkin_proxy_lease SET state='RELEASED',expires_at=NULL WHERE id=?", lease.id());
            return session;
        });
    }

    /** Only an execution that has not used a route or originated any effect can choose another node. */
    public ProxyRoute replaceBeforeUse(ProxyRoute route) {
        if (route.isDirect()) throw new ProxyUnavailable();
        return tx.execute(status -> {
            Lease current = requireRoute(route);
            Account account = lockAccount(current.accountId());
            Group group = routingGroup(current.groupId());
            current = requireRoute(route);
            if (!account.enabled()
                    || !"EXECUTION".equals(current.scope())
                    || !"ACTIVE".equals(current.state())
                    || !"EXECUTION".equals(group.sticky())
                    || current.firstUsed() != null
                    || unresolved(current)) throw new ProxyUnavailable();
            Node selected = selectNode(group, current.nodeId());
            jdbc.update("UPDATE checkin_proxy_lease SET state='RELEASED',expires_at=NULL WHERE id=?", current.id());
            return insertLease(
                    current.accountId(),
                    group,
                    selected,
                    current.scope(),
                    current.ref(),
                    current.executionId(),
                    null,
                    null);
        });
    }

    /** Check route readiness without allocating anything (used by owner gates). */
    public boolean available(long groupId) {
        return exists("""
                SELECT 1 FROM checkin_proxy_group g JOIN checkin_proxy_node n ON n.group_id=g.id
                WHERE g.id=? AND g.enabled AND g.archived_at IS NULL AND n.enabled AND n.archived_at IS NULL
                    AND n.health_state='HEALTHY'
                """, groupId);
    }

    public void fence(ProxyRoute route, boolean verificationOnly) {
        if (route.isDirect()) return;
        if (!exists("""
                SELECT 1 FROM checkin_proxy_lease l JOIN checkin_proxy_node n ON n.id=l.node_id AND n.group_id=l.group_id
                JOIN checkin_proxy_group g ON g.id=l.group_id JOIN checkin_account a ON a.id=l.account_id
                WHERE l.id=? AND n.id=? AND a.archived_at IS NULL AND a.use_proxy_pool AND a.proxy_group_id=g.id
                    AND (a.enabled OR l.scope='AUTH')
                    AND (l.scope<>'AUTH' OR EXISTS (SELECT 1 FROM checkin_auth_attempt t WHERE t.id=l.auth_attempt_id
                        AND t.account_id=a.id AND t.generation=a.auth_generation
                        AND (t.state IN ('CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING')
                            OR (? AND t.state='UNKNOWN'))))
                    AND g.enabled AND g.archived_at IS NULL AND n.enabled AND n.archived_at IS NULL AND n.health_state='HEALTHY'
                    AND (l.state='ACTIVE' OR (? AND l.state='QUARANTINED'))
                """, route.leaseId(), route.nodeId(), verificationOnly, verificationOnly))
            throw new ProxyUnavailable();
    }

    public void markUsed(ProxyRoute route, boolean verificationOnly) {
        if (route.isDirect()) return;
        tx.executeWithoutResult(status -> {
            Lease lease = requireRoute(route);
            lockAccount(lease.accountId());
            group(lease.groupId(), true);
            node(lease.nodeId(), true);
            fence(route, verificationOnly);
            jdbc.update("""
                    UPDATE checkin_proxy_lease SET first_used_at=COALESCE(first_used_at,?),last_used_at=? WHERE id=?
                    """, now(), now(), lease.id());
        });
    }

    public void quarantine(ProxyRoute route) {
        if (route.isDirect()) return;
        tx.executeWithoutResult(status -> {
            Lease lease = requireRoute(route);
            lockAccount(lease.accountId());
            group(lease.groupId(), true);
            node(lease.nodeId(), true);
            jdbc.update("""
                    UPDATE checkin_proxy_lease
                    SET state='QUARANTINED', expires_at=NULL
                    WHERE id=? AND state IN ('ACTIVE','QUARANTINED')
                    """, lease.id());
        });
    }

    /** Attempts release only from durable terminal/physical-stop evidence. */
    public void release(ProxyRoute route) {
        if (!route.isDirect()) maintainLease(route.leaseId());
    }

    void maintainLeases() {
        if (!plugins.isEnabled(NAMESPACE)) return;
        List<Long> ids = jdbc.queryForList("""
                SELECT l.id FROM checkin_proxy_lease l
                LEFT JOIN job_execution e ON e.id=l.execution_id
                LEFT JOIN checkin_auth_attempt a ON a.id=l.auth_attempt_id
                LEFT JOIN checkin_account c ON c.id=l.account_id
                WHERE (l.state='ACTIVE' AND l.expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    OR (l.state IN ('ACTIVE','QUARANTINED') AND (
                        e.state IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED')
                        OR (e.state='UNKNOWN' AND l.state='ACTIVE')
                        OR a.state IN ('FAILED','CANCELLED','EXPIRED','UNKNOWN')
                        OR (l.scope='SESSION' AND c.session_generation<>l.session_generation)))
                ORDER BY l.last_used_at,l.id LIMIT 100
                """, Long.class);
        ids.forEach(this::maintainLease);
    }

    private void maintainLease(long id) {
        tx.executeWithoutResult(status -> {
            Lease lease = leaseById(id);
            if (lease == null || "RELEASED".equals(lease.state())) return;
            Account account = lockAccount(lease.accountId());
            group(lease.groupId(), true);
            node(lease.nodeId(), true);
            Lease live = leaseById(id);
            if (live == null || "RELEASED".equals(live.state())) return;
            boolean unknown = unresolved(live)
                    || live.executionId() != null
                            && exists("SELECT 1 FROM job_execution WHERE id=? AND state='UNKNOWN'", live.executionId());
            if (unknown) {
                if (live.executionId() == null
                        || !"ACTIVE".equals(live.state())
                        || exists("SELECT 1 FROM job_execution WHERE id=? AND state<>'RUNNING'", live.executionId())) {
                    jdbc.update("UPDATE checkin_proxy_lease SET state='QUARANTINED',expires_at=NULL WHERE id=?", id);
                }
                return;
            }
            boolean done = switch (live.scope()) {
                case "EXECUTION" -> exists("""
                            SELECT 1 FROM job_execution
                            WHERE id=?
                              AND state IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED')
                              AND NOT has_pending_effects
                              AND (started_at IS NULL OR stopped_at IS NOT NULL)
                              AND owner_id IS NULL AND reconcile_owner IS NULL
                            """, live.executionId());
                case "AUTH" -> !"QUARANTINED".equals(live.state()) && exists("""
                                    SELECT 1 FROM checkin_auth_attempt
                                    WHERE id=?
                                      AND state NOT IN ('CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING')
                                      AND state NOT IN ('UNKNOWN','VERIFIED')
                                      AND lease_owner IS NULL
                                    """, live.authAttemptId());
                case "SESSION" ->
                    !"QUARANTINED".equals(live.state())
                            && (live.generation() != account.generation() || account.archived())
                            && !exists("""
                                    SELECT 1 FROM checkin_proxy_lease
                                    WHERE account_id=? AND node_id=? AND scope<>'SESSION'
                                      AND state IN ('ACTIVE','QUARANTINED')
                                    """, live.accountId(), live.nodeId());
                default -> false;
            };
            if (done) jdbc.update("UPDATE checkin_proxy_lease SET state='RELEASED',expires_at=NULL WHERE id=?", id);
            else if ("ACTIVE".equals(live.state())) touch(id);
        });
    }

    public void requestProbe(long actor, long id) {
        requireEnabled();
        positive(actor);
        tx.executeWithoutResult(status -> {
            Node hint = node(id, false);
            Group group = group(hint.groupId(), true);
            Node node = node(id, true);
            requireProbeGroup(group);
            if (!node.enabled() || node.archived()) {
                throw invalid("PROXY_UNAVAILABLE");
            }
            jdbc.update("""
                    UPDATE checkin_proxy_node SET next_probe_at=? WHERE id=?
                        AND (probe_lease_until IS NULL OR probe_lease_until<=?)
                    """, now(), id, now());
            audit(actor, "PROXY_NODE", id, "REQUEST_PROBE", node.version(), node.version(), false);
        });
    }

    public GroupProbeResult requestGroupProbe(long actor, long id) {
        requireEnabled();
        positive(actor);
        return tx.execute(status -> {
            Group group = group(id, true);
            requireProbeGroup(group);
            LocalDateTime requestedAt = now();
            List<Node> members = jdbc
                    .queryForList(
                            "SELECT id FROM checkin_proxy_node WHERE group_id=? AND deleted_at IS NULL ORDER BY id FOR UPDATE",
                            Long.class,
                            id)
                    .stream()
                    .map(nodeId -> node(nodeId, false))
                    .toList();
            int scheduled = 0;
            int running = 0;
            int skipped = 0;
            for (Node member : members) {
                if (!member.enabled() || member.archived()) {
                    skipped++;
                } else if (member.probeUntil() != null && member.probeUntil().isAfter(requestedAt)) {
                    running++;
                } else {
                    jdbc.update("UPDATE checkin_proxy_node SET next_probe_at=? WHERE id=?", requestedAt, member.id());
                    scheduled++;
                }
            }
            audit(actor, "PROXY_GROUP", id, "REQUEST_PROBE", group.version(), group.version(), false);
            return new GroupProbeResult(scheduled, running, skipped);
        });
    }

    private static void requireProbeGroup(Group group) {
        if (!group.enabled() || group.archived() || group.url() == null) throw invalid("PROXY_UNAVAILABLE");
    }

    List<Long> dueProbes() {
        if (!plugins.isEnabled(NAMESPACE)) return List.of();
        return jdbc.queryForList("""
                SELECT n.id FROM checkin_proxy_node n JOIN checkin_proxy_group g ON g.id=n.group_id
                WHERE n.enabled AND n.archived_at IS NULL AND g.enabled AND g.archived_at IS NULL
                    AND g.health_check_url IS NOT NULL AND n.next_probe_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    AND (n.probe_lease_until IS NULL OR n.probe_lease_until<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                ORDER BY n.next_probe_at,n.id LIMIT 20
                """, Long.class);
    }

    Probe claimProbe(long id, String worker) {
        return tx.execute(status -> {
            jdbc.queryForList(
                    "SELECT pg_advisory_xact_lock(hashtextextended('astral:checkin:proxy-probe-capacity',0))");
            Node hint = node(id, false);
            Group group = group(hint.groupId(), true);
            Node node = node(id, true);
            LocalDateTime now = now();
            if (!group.enabled()
                    || group.archived()
                    || !node.enabled()
                    || node.archived()
                    || group.url() == null
                    || node.nextProbe() == null
                    || node.nextProbe().isAfter(now)
                    || node.probeUntil() != null && node.probeUntil().isAfter(now)
                    || count("SELECT COUNT(*) FROM checkin_proxy_node WHERE probe_lease_until>?", now) >= PROBE_LIMIT) {
                return null;
            }
            long epoch = Math.incrementExact(node.epoch());
            jdbc.update(
                    "UPDATE checkin_proxy_node SET probe_owner=?,probe_epoch=?,probe_lease_until=? WHERE id=?",
                    worker,
                    epoch,
                    now.plusSeconds(30),
                    id);
            return new Probe(
                    id,
                    group.id(),
                    node.version(),
                    group.version(),
                    epoch,
                    worker,
                    group.url(),
                    group.policy(),
                    node.scheme(),
                    node.host(),
                    node.port(),
                    node.usernameCipher(),
                    node.passwordCipher(),
                    node.protocolConfigCipher());
        });
    }

    ProxyRoute probeRoute(Probe probe) {
        return new ProxyRoute(
                null,
                probe.nodeId(),
                probe.scheme(),
                probe.host(),
                probe.port(),
                open(probe.nodeId(), "username_cipher", probe.usernameCipher()),
                open(probe.nodeId(), "password_cipher", probe.passwordCipher()),
                open(probe.nodeId(), "protocol_config_cipher", probe.protocolConfigCipher()));
    }

    void fenceProbe(Probe probe) {
        if (!plugins.isEnabled(NAMESPACE)
                || !exists(
                        """
                SELECT 1 FROM checkin_proxy_node n JOIN checkin_proxy_group g ON g.id=n.group_id
                WHERE n.id=? AND n.enabled AND n.archived_at IS NULL AND g.enabled AND g.archived_at IS NULL
                    AND n.version=? AND g.version=? AND n.probe_owner=? AND n.probe_epoch=?
                    AND n.probe_lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """, probe.nodeId(), probe.nodeVersion(), probe.groupVersion(), probe.owner(), probe.epoch())) {
            throw new ProxyUnavailable();
        }
    }

    void completeProbe(Probe probe, boolean success, String code, int millis) {
        tx.executeWithoutResult(status -> {
            if (!exists(
                    "SELECT 1 FROM checkin_proxy_group WHERE id=? AND deleted_at IS NULL FOR UPDATE", probe.groupId()))
                return;
            Group group = group(probe.groupId(), false);
            if (!exists(
                    "SELECT 1 FROM checkin_proxy_node WHERE id=? AND deleted_at IS NULL FOR UPDATE", probe.nodeId()))
                return;
            Node row = node(probe.nodeId(), false);
            if (row.epoch() != probe.epoch() || !Objects.equals(row.probeOwner(), probe.owner())) return;
            LocalDateTime now = now();
            if (row.version() != probe.nodeVersion()
                    || group.version() != probe.groupVersion()
                    || !row.enabled()
                    || !group.enabled()
                    || row.archived()
                    || group.archived()
                    || row.probeUntil() == null
                    || !row.probeUntil().isAfter(now)) {
                jdbc.update(
                        "UPDATE checkin_proxy_node SET probe_owner=NULL,probe_lease_until=NULL WHERE id=?", row.id());
                return;
            }
            int failures = success ? 0 : Math.min(1000000, row.failures() + 1);
            int successes = success ? Math.min(1000000, row.successes() + 1) : 0;
            String health = row.health();
            if (success && successes >= group.policy().recoveryThreshold()) health = "HEALTHY";
            if (!success && failures >= group.policy().failureThreshold()) health = "UNHEALTHY";
            jdbc.update(
                    """
                    UPDATE checkin_proxy_node SET health_state=?,consecutive_failures=?,consecutive_successes=?,
                        last_checked_at=?,last_latency_ms=?,last_probe_code=?,next_probe_at=?,probe_owner=NULL,probe_lease_until=NULL
                    WHERE id=?
                    """,
                    health,
                    failures,
                    successes,
                    now,
                    millis,
                    code,
                    now.plusSeconds(group.policy().intervalSeconds()),
                    row.id());
        });
    }

    private Node selectNode(Group group, Long excluded) {
        List<Long> candidates = jdbc.queryForList("""
                SELECT id FROM checkin_proxy_node WHERE group_id=? AND enabled AND archived_at IS NULL
                    AND health_state='HEALTHY' ORDER BY id
                """, Long.class, group.id());
        List<Node> eligible = candidates.stream()
                .filter(id -> !Objects.equals(id, excluded))
                .map(id -> node(id, false))
                .toList();
        if (eligible.isEmpty()) throw new ProxyUnavailable();
        Node selected;
        if ("ROUND_ROBIN".equals(group.strategy())) {
            selected = eligible.get(Math.floorMod(group.cursor(), eligible.size()));
            jdbc.update(
                    "UPDATE checkin_proxy_group SET selection_cursor=? WHERE id=?",
                    group.cursor() == Long.MAX_VALUE ? 0L : group.cursor() + 1L,
                    group.id());
        } else if ("WEIGHTED_RANDOM".equals(group.strategy())) {
            long total = eligible.stream().mapToLong(Node::weight).sum();
            long draw = ThreadLocalRandom.current().nextLong(total);
            selected = eligible.getLast();
            for (Node candidate : eligible) {
                draw -= candidate.weight();
                if (draw < 0) {
                    selected = candidate;
                    break;
                }
            }
        } else if ("LOWEST_LATENCY".equals(group.strategy())) {
            selected = eligible.stream()
                    .min(Comparator.comparing(
                                    (Node candidate) -> "HTTP_OK".equals(candidate.probeCode())
                                                    && candidate.latency() != null
                                                    && candidate.latency() >= 0
                                            ? candidate.latency()
                                            : null,
                                    Comparator.nullsLast(Comparator.naturalOrder()))
                            .thenComparingLong(Node::id))
                    .orElseThrow(ProxyUnavailable::new);
        } else {
            throw new ProxyUnavailable();
        }
        return usableNode(selected.id(), group.id());
    }

    private ProxyRoute insertLease(
            long accountId,
            Group group,
            Node node,
            String scope,
            String ref,
            Long executionId,
            Long authAttemptId,
            Long sessionGeneration) {
        var row = new CheckinProxyLease();
        row.setAccountId(accountId);
        row.setGroupId(group.id());
        row.setNodeId(node.id());
        row.setState("ACTIVE");
        row.setScope(scope);
        row.setScopeRef(ref);
        row.setExecutionId(executionId);
        row.setAuthAttemptId(authAttemptId);
        row.setSessionGeneration(sessionGeneration);
        row.setLastUsedAt(now());
        row.setCreateTime(row.getLastUsedAt());
        row.setExpiresAt("SESSION".equals(scope) ? null : row.getLastUsedAt().plusMinutes(TTL_MINUTES));
        int inserted = leases.insert(row);
        requireInsert(inserted, row.getId());
        return route(row.getId(), node);
    }

    private void touch(long id) {
        LocalDateTime now = now();
        jdbc.update("""
                UPDATE checkin_proxy_lease SET last_used_at=?, expires_at=CASE WHEN scope='SESSION' THEN NULL ELSE ? END
                WHERE id=? AND state='ACTIVE'
                """, now, now.plusMinutes(TTL_MINUTES), id);
    }

    private Account lockAccount(long id) {
        Account row = first(jdbc.query(
                """
                SELECT id, job_definition_id, proxy_group_id, session_generation, enabled, archived_at IS NOT NULL archived
                FROM checkin_account WHERE id=? FOR UPDATE
                """,
                (rs, number) -> new Account(
                        rs.getObject("job_definition_id", Long.class),
                        rs.getObject("proxy_group_id", Long.class),
                        rs.getLong("session_generation"),
                        rs.getBoolean("enabled") && !rs.getBoolean("archived"),
                        rs.getBoolean("archived")),
                id));
        if (row == null) throw new ProxyUnavailable();
        return row;
    }

    private Group routingGroup(long id) {
        Group row = group(id, true);
        if (!row.enabled() || row.archived()) throw new ProxyUnavailable();
        return row;
    }

    private Group group(long id, boolean lock) {
        Group row = first(jdbc.query(
                lock
                        ? "SELECT * FROM checkin_proxy_group WHERE id=? AND deleted_at IS NULL FOR UPDATE"
                        : "SELECT * FROM checkin_proxy_group WHERE id=? AND deleted_at IS NULL",
                (rs, number) -> new Group(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("strategy"),
                        rs.getString("sticky_scope"),
                        rs.getBoolean("enabled"),
                        rs.getString("health_check_url"),
                        JSON.readValue(rs.getString("health_policy_json"), HealthPolicy.class),
                        rs.getLong("selection_cursor"),
                        rs.getInt("version"),
                        rs.getObject("archived_at") != null),
                id));
        if (row == null) throw invalid("PROXY_GROUP_NOT_FOUND");
        return row;
    }

    private Node usableNode(long id, long groupId) {
        Node row = node(id, true);
        if (row.groupId() != groupId || row.archived() || !row.enabled() || !"HEALTHY".equals(row.health())) {
            throw new ProxyUnavailable();
        }
        return row;
    }

    private Node node(long id, boolean lock) {
        Node row = first(jdbc.query(
                lock
                        ? "SELECT * FROM checkin_proxy_node WHERE id=? AND deleted_at IS NULL FOR UPDATE"
                        : "SELECT * FROM checkin_proxy_node WHERE id=? AND deleted_at IS NULL",
                (rs, number) -> new Node(
                        rs.getLong("id"),
                        rs.getLong("group_id"),
                        rs.getString("scheme"),
                        rs.getString("host"),
                        rs.getInt("port"),
                        rs.getInt("weight"),
                        rs.getBoolean("enabled"),
                        rs.getString("username_cipher"),
                        rs.getString("password_cipher"),
                        rs.getString("protocol_config_cipher"),
                        rs.getString("remark"),
                        rs.getString("health_state"),
                        rs.getObject("next_probe_at", LocalDateTime.class),
                        rs.getObject("last_checked_at", LocalDateTime.class),
                        rs.getObject("last_latency_ms", Integer.class),
                        rs.getInt("consecutive_failures"),
                        rs.getInt("consecutive_successes"),
                        rs.getString("last_probe_code"),
                        rs.getString("probe_owner"),
                        rs.getLong("probe_epoch"),
                        rs.getObject("probe_lease_until", LocalDateTime.class),
                        rs.getInt("version"),
                        rs.getObject("archived_at") != null),
                id));
        if (row == null) throw invalid("PROXY_NODE_NOT_FOUND");
        return row;
    }

    private Lease findLease(String scope, String ref) {
        return first(jdbc.query("""
                SELECT * FROM checkin_proxy_lease
                WHERE scope=? AND scope_ref=? AND state IN ('ACTIVE','QUARANTINED')
                """, CheckinProxyService::lease, scope, ref));
    }

    private Lease leaseById(long id) {
        return first(jdbc.query("SELECT * FROM checkin_proxy_lease WHERE id=?", CheckinProxyService::lease, id));
    }

    private Lease requireRoute(ProxyRoute route) {
        if (route.leaseId() == null || route.nodeId() == null) throw new ProxyUnavailable();
        Lease lease = leaseById(route.leaseId());
        if (lease == null || lease.nodeId() != route.nodeId() || "RELEASED".equals(lease.state())) {
            throw new ProxyUnavailable();
        }
        return lease;
    }

    private static Lease lease(ResultSet rs, int number) throws SQLException {
        return new Lease(
                rs.getLong("id"),
                rs.getLong("account_id"),
                rs.getLong("group_id"),
                rs.getLong("node_id"),
                rs.getString("scope"),
                rs.getString("scope_ref"),
                rs.getString("state"),
                rs.getObject("execution_id", Long.class),
                rs.getObject("auth_attempt_id", Long.class),
                rs.getObject("session_generation", Long.class),
                rs.getObject("first_used_at", LocalDateTime.class));
    }

    private ProxyRoute route(long leaseId, Node node) {
        return new ProxyRoute(
                leaseId,
                node.id(),
                node.scheme(),
                node.host(),
                node.port(),
                open(node.id(), "username_cipher", node.usernameCipher()),
                open(node.id(), "password_cipher", node.passwordCipher()),
                open(node.id(), "protocol_config_cipher", node.protocolConfigCipher()));
    }

    private boolean unresolved(Lease lease) {
        return exists("""
                        SELECT 1 FROM checkin_operation
                        WHERE (proxy_lease_id=? OR execution_id=?)
                          AND state IN ('PREPARED','SENT','UNKNOWN')
                        """, lease.id(), lease.executionId())
                || lease.authAttemptId() != null
                        && exists(
                                "SELECT 1 FROM checkin_auth_attempt WHERE id=? AND state='UNKNOWN'",
                                lease.authAttemptId());
    }

    private boolean groupInUse(long id) {
        return exists("""
                SELECT 1 FROM checkin_proxy_lease
                WHERE group_id=? AND state IN ('ACTIVE','QUARANTINED')
                """, id);
    }

    private boolean liveNode(long id) {
        return exists("""
                SELECT 1 FROM checkin_proxy_lease
                WHERE node_id=? AND state IN ('ACTIVE','QUARANTINED')
                """, id);
    }

    private boolean exists(String sql, Object... args) {
        return !jdbc.queryForList(sql, args).isEmpty();
    }

    private long count(String sql, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args));
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private void audit(long actor, String kind, long id, String action, Integer from, int to, boolean credentials) {
        var event = new JobAuditEvent();
        event.setEventId(UUID.randomUUID().toString());
        event.setActorType("ADMIN");
        event.setActorId(Long.toString(actor));
        event.setNamespace(NAMESPACE);
        event.setTargetType(kind);
        event.setTargetRef(Long.toString(id));
        event.setAction(action);
        event.setOldVersion(from == null ? null : from.longValue());
        event.setNewVersion((long) to);
        event.setChangeSummaryJson(JSON.writeValueAsString(Map.of("credentialsChanged", credentials)));
        event.setVersion(1);
        event.setCreateBy(actor);
        event.setUpdateBy(actor);
        int inserted = audits.insert(event);
        requireInsert(inserted, event.getId());
    }

    private String seal(long id, String field, int version, String value) {
        return value == null ? null : vault.seal(NAMESPACE, id, field, version, value);
    }

    private String open(long id, String field, String cipher) {
        if (cipher == null) return null;
        try {
            return vault.open(NAMESPACE, id, field, cipher);
        } catch (RuntimeException ex) {
            throw new ProxyUnavailable();
        }
    }

    private static String sessionRef(long accountId, Long generation) {
        if (generation == null || generation < 0) throw new IllegalArgumentException("Session generation is required");
        return accountId + ":" + generation;
    }

    private static HealthPolicy validatedPolicy(HealthPolicy policy) {
        HealthPolicy value = policy == null ? new HealthPolicy(300, 3, 2, 200, 399) : policy;
        range(value.intervalSeconds(), 5, 86400, "intervalSeconds");
        range(value.failureThreshold(), 1, 100, "failureThreshold");
        range(value.recoveryThreshold(), 1, 100, "recoveryThreshold");
        range(value.minStatus(), 200, 599, "minStatus");
        range(value.maxStatus(), value.minStatus(), 599, "maxStatus");
        return value;
    }

    private static String healthUrl(String input) {
        if (input == null) return null;
        URI uri = URI.create(text(input, 2048, "healthCheckUrl"));
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !ProxyTunnel.validHost(uri.getHost())
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null
                || uri.getPort() != -1 && uri.getPort() != 443
                || uri.getRawQuery() != null) {
            throw invalid("Invalid HTTPS probe URL");
        }
        return uri.toASCIIString();
    }

    private static String proxyHost(String input) {
        String host = text(input, 253, "host").toLowerCase(java.util.Locale.ROOT);
        if (!ProxyTunnel.validHost(host)) throw invalid("Invalid proxy host");
        return host;
    }

    private static void validateCredentials(String username, String password) {
        if (username == null && password == null) return;
        if (username == null
                || password == null
                || username.isBlank()
                || password.isBlank()
                || username.length() > 256
                || password.length() > 4096
                || username.chars().anyMatch(Character::isISOControl)
                || password.chars().anyMatch(Character::isISOControl)) {
            throw invalid("Invalid proxy credentials");
        }
    }

    private static String proxyScheme(String value) {
        return enumeration(value == null ? null : value.strip().toUpperCase(java.util.Locale.ROOT), SCHEMES, "scheme");
    }

    private static ProxyProfile profile(String scheme, String link) {
        if (!ProxyProfile.usesLink(scheme)) {
            if (link != null) throw invalid("分享链接只适用于 VLESS / Hysteria2 节点");
            return null;
        }
        try {
            return ProxyProfile.parse(scheme, link);
        } catch (IllegalArgumentException exception) {
            throw invalid(exception.getMessage());
        }
    }

    private static void validateProfileEndpoint(ProxyProfile profile, String host, Integer port) {
        if (profile != null
                && (host != null && !profile.host().equalsIgnoreCase(host.strip())
                        || port != null && port != profile.port())) {
            throw invalid("节点地址与分享链接不一致，请通过分享链接更换节点");
        }
    }

    private static void validateProtocolCredentials(String scheme, String user, String secret) {
        if (Set.of("HTTP", "HTTPS").contains(scheme) && user != null && user.indexOf(':') >= 0) {
            throw invalid("HTTP 代理用户名不能包含冒号");
        }
        if (ProxyProfile.usesLink(scheme) && (user != null || secret != null)) {
            throw invalid(scheme + " 使用分享链接认证，无需用户名和密码");
        }
        if ("SOCKS5".equals(scheme)
                && user != null
                && (user.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255
                        || secret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255)) {
            throw invalid("SOCKS5 用户名和密码各不能超过 255 个 UTF-8 字节");
        }
    }

    private static String optionalText(String value, int maximum, String field) {
        if (value == null) return null;
        if (value.length() > maximum || value.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid("Invalid " + field);
        }
        return value.strip();
    }

    private static String text(String input, int maximum, String field) {
        String value = optionalText(input, maximum, field);
        if (value == null || value.isEmpty()) throw invalid("Required " + field);
        return value;
    }

    private static String enumeration(String value, Set<String> allowed, String field) {
        if (value == null || !allowed.contains(value)) throw invalid("Invalid " + field);
        return value;
    }

    private static int range(Integer value, int low, int high, String field) {
        if (value == null || value < low || value > high) throw invalid("Invalid " + field);
        return value;
    }

    private static long positive(long id) {
        if (id < 1) throw invalid("Invalid identifier");
        return id;
    }

    private static void requireVersion(int actual, Integer expected, boolean archived) {
        if (archived || expected == null || actual != expected) throw invalid("PROXY_VERSION_CONFLICT");
    }

    private static void requireInsert(int affected, Long id) {
        if (affected != 1 || id == null) throw new IllegalStateException("Proxy record could not be created");
    }

    private void requireEnabled() {
        if (!plugins.isEnabled(NAMESPACE)) throw invalid("Check-in plugin unavailable");
    }

    private static BusinessException invalid(String code) {
        return BusinessException.of(code);
    }

    private static <T> T first(List<T> rows) {
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static GroupView groupView(Group row) {
        return new GroupView(
                Long.toString(row.id()),
                row.name(),
                row.strategy(),
                row.sticky(),
                row.enabled(),
                row.url(),
                row.policy(),
                row.version(),
                row.archived());
    }

    private static NodeView nodeView(Node row) {
        return new NodeView(
                Long.toString(row.id()),
                Long.toString(row.groupId()),
                row.scheme(),
                row.host(),
                row.port(),
                row.weight(),
                row.enabled(),
                row.health(),
                row.usernameCipher() != null || row.protocolConfigCipher() != null,
                row.remark(),
                row.version(),
                row.archived(),
                row.checked(),
                row.nextProbe(),
                row.latency(),
                row.probeCode());
    }

    public record HealthPolicy(
            int intervalSeconds, int failureThreshold, int recoveryThreshold, int minStatus, int maxStatus) {}

    public record GroupInput(
            Integer expectedVersion,
            String name,
            String strategy,
            String stickyScope,
            Boolean enabled,
            String healthCheckUrl,
            Boolean clearHealthCheckUrl,
            HealthPolicy healthPolicy) {}

    public record NodeInput(
            Integer expectedVersion,
            String groupId,
            String scheme,
            String host,
            Integer port,
            Integer weight,
            Boolean enabled,
            String remark,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String username,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String password,

            Boolean clearCredentials,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String proxyUri) {
        public NodeInput(
                Integer expectedVersion,
                String groupId,
                String scheme,
                String host,
                Integer port,
                Integer weight,
                Boolean enabled,
                String remark,
                String username,
                String password,
                Boolean clearCredentials) {
            this(
                    expectedVersion,
                    groupId,
                    scheme,
                    host,
                    port,
                    weight,
                    enabled,
                    remark,
                    username,
                    password,
                    clearCredentials,
                    null);
        }

        @Override
        public String toString() {
            return "NodeInput[expectedVersion=" + expectedVersion + ",groupId=" + groupId + "]";
        }
    }

    public record GroupView(
            String id,
            String name,
            String strategy,
            String stickyScope,
            boolean enabled,
            String healthCheckUrl,
            HealthPolicy healthPolicy,
            int version,
            boolean archived) {}

    public record GroupProbeResult(int scheduled, int running, int skipped) {}

    public record UnhealthyNodeDeleteResult(int deleted, int inUse, int probing) {}

    public record NodeView(
            String id,
            String groupId,
            String scheme,
            String host,
            int port,
            int weight,
            boolean enabled,
            String healthState,
            boolean hasCredentials,
            String remark,
            int version,
            boolean archived,
            LocalDateTime lastCheckedAt,
            LocalDateTime nextProbeAt,
            Integer lastLatencyMs,
            String lastProbeCode) {}

    record Probe(
            long nodeId,
            long groupId,
            int nodeVersion,
            int groupVersion,
            long epoch,
            String owner,
            String url,
            HealthPolicy policy,
            String scheme,
            String host,
            int port,
            String usernameCipher,
            String passwordCipher,
            String protocolConfigCipher) {
        @Override
        public String toString() {
            return "Probe[nodeId=" + nodeId + ",epoch=" + epoch + "]";
        }
    }

    private record Group(
            long id,
            String name,
            String strategy,
            String sticky,
            boolean enabled,
            String url,
            HealthPolicy policy,
            long cursor,
            int version,
            boolean archived) {}

    private record Node(
            long id,
            long groupId,
            String scheme,
            String host,
            int port,
            int weight,
            boolean enabled,
            String usernameCipher,
            String passwordCipher,
            String protocolConfigCipher,
            String remark,
            String health,
            LocalDateTime nextProbe,
            LocalDateTime checked,
            Integer latency,
            int failures,
            int successes,
            String probeCode,
            String probeOwner,
            long epoch,
            LocalDateTime probeUntil,
            int version,
            boolean archived) {
        @Override
        public String toString() {
            return "Node[id=" + id + ",groupId=" + groupId + "]";
        }
    }

    private record Account(Long definitionId, Long groupId, long generation, boolean enabled, boolean archived) {}

    private record Lease(
            long id,
            long accountId,
            long groupId,
            long nodeId,
            String scope,
            String ref,
            String state,
            Long executionId,
            Long authAttemptId,
            Long generation,
            LocalDateTime firstUsed) {}

    public static final class ProxyUnavailable extends RuntimeException {
        public ProxyUnavailable() {
            super("PROXY_UNAVAILABLE");
        }
    }
}
