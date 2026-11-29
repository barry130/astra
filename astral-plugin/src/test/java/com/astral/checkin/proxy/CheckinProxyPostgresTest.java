package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.CheckinPlugin;
import com.astral.checkin.CheckinSubscriptionDownloader;
import com.astral.checkin.proxy.CheckinProxyService.GroupInput;
import com.astral.checkin.proxy.CheckinProxyService.HealthPolicy;
import com.astral.checkin.proxy.CheckinProxyService.NodeInput;
import com.astral.checkin.proxy.CheckinProxyService.ProxyUnavailable;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class CheckinProxyPostgresTest {
    private static final long ACTOR = 41L;
    private static final long ACCOUNT = 2L;
    private static final long EXECUTION = 4L;

    @Test
    void lowestLatencyPrefersSuccessfulHealthyNodesAndKeepsExistingLeases() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            fixture.one.updateGroup(
                    ACTOR, group, new GroupInput(1, null, "LOWEST_LATENCY", null, null, null, null, null));
            long slow = fixture.healthyNode(group, "127.0.0.1");
            long fast = fixture.healthyNode(group, "127.0.0.2");
            long failed = fixture.healthyNode(group, "127.0.0.3");
            long unknown = fixture.newNode(group, "127.0.0.4", null, null);
            fixture.jdbc.update("UPDATE checkin_proxy_node SET last_latency_ms=90 WHERE id=?", slow);
            fixture.jdbc.update("UPDATE checkin_proxy_node SET last_latency_ms=10 WHERE id=?", fast);
            fixture.jdbc.update(
                    "UPDATE checkin_proxy_node SET last_latency_ms=1,last_probe_code='PROBE_FAILED' WHERE id=?",
                    failed);
            fixture.jdbc.update("UPDATE checkin_proxy_node SET last_latency_ms=0 WHERE id=?", unknown);
            fixture.account(group);
            var route = fixture.one.acquire(ACCOUNT, group, EXECUTION, null, 1L);
            assertThat(route.nodeId()).isEqualTo(fast);
            fixture.jdbc.update("UPDATE checkin_proxy_node SET last_latency_ms=2 WHERE id=?", slow);
            assertThat(fixture.two.acquire(ACCOUNT, group, EXECUTION, null, 1L).leaseId())
                    .isEqualTo(route.leaseId());
            var replacement = fixture.two.replaceBeforeUse(route);
            assertThat(replacement.nodeId()).isEqualTo(slow);
            fixture.jdbc.update("UPDATE job_execution SET state='SUCCEEDED' WHERE id=?", EXECUTION);
            fixture.one.release(replacement);
            fixture.jdbc.update("UPDATE checkin_proxy_node SET last_latency_ms=NULL WHERE id=?", slow);
            fixture.nextExecution(5L);
            var next = fixture.one.acquire(ACCOUNT, group, 5L, null, 1L);
            assertThat(next.nodeId()).isEqualTo(fast);
            fixture.jdbc.update("UPDATE job_execution SET state='SUCCEEDED' WHERE id=5");
            fixture.one.release(next);
            fixture.jdbc.update("UPDATE checkin_proxy_node SET last_latency_ms=10 WHERE id=?", slow);
            fixture.nextExecution(6L);
            assertThat(fixture.one.acquire(ACCOUNT, group, 6L, null, 1L).nodeId())
                    .isEqualTo(slow);
            assertThatThrownBy(() -> fixture.one.updateGroup(
                            ACTOR, group, new GroupInput(2, null, "INVALID", null, null, null, null, null)))
                    .isInstanceOf(BusinessException.class);
            assertThat(fixture.one.groupSettings(group).strategy()).isEqualTo("LOWEST_LATENCY");
        }
    }

    @Test
    void groupProbeIncludesAllPagesSkipsDisabledAndPreservesRunningProbe() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            long running = fixture.newNode(group, "127.0.0.1", null, null);
            var claim = fixture.one.claimProbe(running, "in-flight");
            for (int number = 2; number <= 25; number++) fixture.healthyNode(group, "127.0.0." + number);
            long disabled = fixture.newNode(group, "127.0.0.26", null, null);
            fixture.one.updateNode(
                    ACTOR, disabled, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
            long archived = fixture.newNode(group, "127.0.0.27", null, null);
            fixture.one.updateNode(
                    ACTOR, archived, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
            fixture.one.archiveNode(ACTOR, archived, 2);
            var result = fixture.two.requestGroupProbe(ACTOR, group);
            assertThat(result.scheduled()).isEqualTo(24);
            assertThat(result.running()).isEqualTo(1);
            assertThat(result.skipped()).isEqualTo(2);
            fixture.one.fenceProbe(claim);
            assertThat(fixture.one.nodeSettings(disabled).nextProbeAt()).isNull();
            assertThat(fixture.one.nodeSettings(archived).nextProbeAt()).isNull();
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM checkin_proxy_node WHERE group_id=? AND enabled AND next_probe_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'",
                            Integer.class,
                            group))
                    .isEqualTo(25);
            fixture.one.updateGroup(ACTOR, group, new GroupInput(1, null, null, null, false, null, null, null));
            assertThatThrownBy(() -> fixture.one.requestGroupProbe(ACTOR, group))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void unhealthyDeletionCoversAllPagesAndPreservesHealthyUnknownBusyAndOtherGroups() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            long occupied = fixture.healthyNode(group, "127.0.0.1");
            fixture.account(group);
            var route = fixture.one.acquire(ACCOUNT, group, EXECUTION, null, 1L);
            fixture.jdbc.update("UPDATE checkin_proxy_lease SET state='QUARANTINED' WHERE id=?", route.leaseId());
            fixture.makeUnhealthy(occupied);
            long healthy = fixture.healthyNode(group, "127.0.0.2");
            long unknown = fixture.newNode(group, "127.0.0.3", null, null);
            long disabled = fixture.newNode(group, "127.0.0.4", null, null);
            fixture.one.updateNode(
                    ACTOR, disabled, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
            long probing = fixture.newNode(group, "127.0.0.5", null, null);
            fixture.makeUnhealthy(probing);
            fixture.one.requestProbe(ACTOR, probing);
            var probe = fixture.one.claimProbe(probing, "in-flight");
            for (int number = 6; number <= 30; number++) {
                long candidate = fixture.newNode(group, "127.0.0." + number, "fixture-user", "fixture-secret");
                fixture.makeUnhealthy(candidate);
            }
            long linked = Long.parseLong(fixture.one
                    .createNode(
                            ACTOR,
                            new NodeInput(
                                    null,
                                    Long.toString(group),
                                    "VLESS",
                                    null,
                                    null,
                                    1,
                                    true,
                                    null,
                                    null,
                                    null,
                                    null,
                                    "vless://11111111-1111-4111-8111-111111111111@proxy.example:443?security=tls"))
                    .id());
            fixture.makeUnhealthy(linked);
            long otherGroup = Long.parseLong(fixture.one
                    .createGroup(
                            ACTOR,
                            new GroupInput(
                                    null,
                                    "other",
                                    "ROUND_ROBIN",
                                    "EXECUTION",
                                    true,
                                    "https://example.test/health",
                                    null,
                                    null))
                    .id());
            long otherNode = fixture.newNode(otherGroup, "127.0.0.31", null, null);
            fixture.makeUnhealthy(otherNode);

            var result = fixture.two.deleteUnhealthyNodes(ACTOR, group);
            assertThat(result.deleted()).isEqualTo(26);
            assertThat(result.inUse()).isEqualTo(1);
            assertThat(result.probing()).isEqualTo(1);
            assertThat(fixture.one.nodeSettings(healthy).healthState()).isEqualTo("HEALTHY");
            assertThat(fixture.one.nodeSettings(unknown).healthState()).isEqualTo("UNKNOWN");
            assertThat(fixture.one.nodeSettings(disabled).healthState()).isEqualTo("DISABLED");
            assertThat(fixture.one.nodeSettings(occupied).healthState()).isEqualTo("UNHEALTHY");
            assertThat(fixture.one.nodeSettings(otherNode).healthState()).isEqualTo("UNHEALTHY");
            fixture.one.fenceProbe(probe);
            assertThat(fixture.jdbc.queryForObject("""
                            SELECT count(*) FROM checkin_proxy_node
                            WHERE group_id=? AND deleted_at IS NOT NULL AND archived_at IS NOT NULL AND NOT enabled
                                AND username_cipher IS NULL AND password_cipher IS NULL
                                AND protocol_config_cipher IS NULL AND next_probe_at IS NULL
                                AND probe_owner IS NULL AND probe_lease_until IS NULL
                            """, Integer.class, group)).isEqualTo(26);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM job_audit_event WHERE action='DELETE_UNHEALTHY'", Integer.class))
                    .isEqualTo(26);
            assertThatThrownBy(() -> fixture.one.nodeSettings(linked)).isInstanceOf(BusinessException.class);
            assertThat(fixture.two.deleteUnhealthyNodes(ACTOR, group).deleted()).isZero();
            assertThatThrownBy(() -> fixture.one.deleteUnhealthyNodes(ACTOR, Long.MAX_VALUE))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void expiredProbeCannotRestoreDeletedNodesAndCleanupRollsBackWithItsTransaction() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            long node = fixture.newNode(group, "127.0.0.1", "fixture-user", "fixture-secret");
            fixture.makeUnhealthy(node);
            fixture.tx.executeWithoutResult(status -> {
                assertThat(fixture.one.deleteUnhealthyNodes(ACTOR, group).deleted())
                        .isEqualTo(1);
                status.setRollbackOnly();
            });
            assertThat(fixture.one.nodeSettings(node).hasCredentials()).isTrue();
            assertThat(fixture.one.nodeSettings(node).healthState()).isEqualTo("UNHEALTHY");
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM job_audit_event WHERE action='DELETE_UNHEALTHY'", Integer.class))
                    .isZero();
            fixture.one.requestProbe(ACTOR, node);
            var expired = fixture.one.claimProbe(node, "expired");
            fixture.jdbc.update("""
                    UPDATE checkin_proxy_node SET probe_lease_until=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'-INTERVAL '1 second'
                    WHERE id=?
                    """, node);
            assertThat(fixture.one.deleteUnhealthyNodes(ACTOR, group).deleted()).isEqualTo(1);
            fixture.two.completeProbe(expired, true, "HTTP_OK", 10);
            assertThatThrownBy(() -> fixture.two.fenceProbe(expired)).isInstanceOf(ProxyUnavailable.class);
            assertThatThrownBy(() -> fixture.one.nodeSettings(node)).isInstanceOf(BusinessException.class);
            fixture.one.updateGroup(ACTOR, group, new GroupInput(1, null, null, null, false, null, null, null));
            fixture.one.archiveGroup(ACTOR, group, 2);
            fixture.one.deleteGroup(ACTOR, group, 3);
            fixture.two.completeProbe(expired, true, "HTTP_OK", 10);
        }
    }

    @Test
    void unhealthyDeletionRechecksStateUnderTheParentLockInBothCommitOrders() throws Exception {
        for (boolean deleteFirst : new boolean[] {true, false}) {
            try (var fixture = new Fixture();
                    var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                long group = fixture.group("EXECUTION");
                long node = fixture.newNode(group, "127.0.0.1", null, null);
                fixture.makeUnhealthy(node);
                Runnable disable = () -> fixture.two.updateNode(
                        ACTOR, node, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
                Runnable delete = () -> assertThat(
                                fixture.one.deleteUnhealthyNodes(ACTOR, group).deleted())
                        .isEqualTo(deleteFirst ? 1 : 0);
                var competingPid = new AtomicInteger();
                var competing = new AtomicReference<Future<Boolean>>();
                fixture.tx.executeWithoutResult(status -> {
                    int owningPid = fixture.jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    (deleteFirst ? delete : disable).run();
                    competing.set(executor.submit(() -> {
                        try {
                            fixture.tx.executeWithoutResult(other -> {
                                competingPid.set(fixture.jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                                (deleteFirst ? disable : delete).run();
                            });
                            return true;
                        } catch (BusinessException expected) {
                            return false;
                        }
                    }));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    boolean blocked = false;
                    while (System.nanoTime() < deadline) {
                        blocked = competingPid.get() != 0
                                && Boolean.TRUE.equals(fixture.admin.queryForObject(
                                        "SELECT ?=ANY(pg_blocking_pids(?))",
                                        Boolean.class,
                                        owningPid,
                                        competingPid.get()));
                        if (blocked || competing.get().isDone()) break;
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                    }
                    assertThat(blocked)
                            .as("cleanup and edits serialize on their shared parent")
                            .isTrue();
                });
                assertThat(competing.get().get(5, TimeUnit.SECONDS)).isEqualTo(!deleteFirst);
                if (deleteFirst) {
                    assertThatThrownBy(() -> fixture.one.nodeSettings(node)).isInstanceOf(BusinessException.class);
                } else {
                    assertThat(fixture.one.nodeSettings(node).healthState()).isEqualTo("DISABLED");
                }
            }
        }
    }

    @Test
    void archivedNodesRequireNewCredentialsAndDeleteRetainsHistoryWithoutRestoring() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            String link = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443?security=tls";
            var created = fixture.one.createNode(
                    ACTOR,
                    new NodeInput(
                            null, Long.toString(group), "VLESS", null, null, 1, false, null, null, null, null, link));
            long node = Long.parseLong(created.id());
            assertThatThrownBy(() -> fixture.one.deleteNode(ACTOR, node, 1)).isInstanceOf(BusinessException.class);
            fixture.one.archiveNode(ACTOR, node, 1);
            assertThatThrownBy(() -> fixture.one.restoreNode(
                            ACTOR, node, new NodeInput(2, null, null, null, null, null, true, null, null, null, null)))
                    .isInstanceOf(BusinessException.class);
            assertThat(fixture.one.nodeSettings(node).archived()).isTrue();
            var restored = fixture.one.restoreNode(
                    ACTOR, node, new NodeInput(2, null, null, null, null, null, true, null, null, null, null, link));
            assertThat(restored.archived()).isFalse();
            assertThat(restored.healthState()).isEqualTo("UNKNOWN");
            assertThat(restored.hasCredentials()).isTrue();
            fixture.one.updateNode(
                    ACTOR, node, new NodeInput(3, null, null, null, null, null, false, null, null, null, null));
            fixture.one.archiveNode(ACTOR, node, 4);
            assertThatThrownBy(() -> fixture.one.deleteNode(ACTOR, node, 4)).isInstanceOf(BusinessException.class);
            fixture.one.deleteNode(ACTOR, node, 5);
            assertThatThrownBy(() -> fixture.one.nodeSettings(node)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> fixture.one.restoreNode(
                            ACTOR,
                            node,
                            new NodeInput(6, null, null, null, null, null, true, null, null, null, null, link)))
                    .isInstanceOf(BusinessException.class);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM checkin_proxy_node WHERE id=? AND deleted_at IS NOT NULL AND protocol_config_cipher IS NULL",
                            Integer.class,
                            node))
                    .isEqualTo(1);
        }
    }

    @Test
    void archivedGroupsCanBeEnabledAgainOrRemovedWithTheirArchivedNodes() throws Exception {
        try (var fixture = new Fixture()) {
            var created = fixture.one.createGroup(
                    ACTOR, new GroupInput(null, "removable", "LOWEST_LATENCY", "SESSION", false, null, null, null));
            long group = Long.parseLong(created.id());
            long node = fixture.newNode(group, "127.0.0.1", null, null);
            fixture.one.updateNode(
                    ACTOR, node, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
            fixture.one.archiveNode(ACTOR, node, 2);
            fixture.one.archiveGroup(ACTOR, group, 1);
            assertThatThrownBy(() -> fixture.one.restoreGroup(
                            ACTOR, group, new GroupInput(2, null, null, null, true, null, null, null)))
                    .isInstanceOf(BusinessException.class);
            assertThat(fixture.one.groupSettings(group).archived()).isTrue();
            var restored = fixture.one.restoreGroup(
                    ACTOR, group, new GroupInput(2, null, null, null, true, "https://example.test/health", null, null));
            assertThat(restored.enabled()).isTrue();
            assertThat(restored.archived()).isFalse();
            assertThat(fixture.one.nodeSettings(node).archived()).isTrue();
            fixture.one.updateGroup(ACTOR, group, new GroupInput(3, null, null, null, false, null, null, null));
            fixture.one.archiveGroup(ACTOR, group, 4);
            fixture.one.deleteGroup(ACTOR, group, 5);
            assertThatThrownBy(() -> fixture.one.groupSettings(group)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> fixture.one.nodeSettings(node)).isInstanceOf(BusinessException.class);
            assertThat(fixture.one
                            .createGroup(
                                    ACTOR,
                                    new GroupInput(
                                            null, "removable", "LOWEST_LATENCY", "SESSION", false, null, null, null))
                            .id())
                    .isNotEqualTo(created.id());
        }
    }

    @Test
    void restoreAndDeleteSerializeOnTheParentLockInBothCommitOrders() throws Exception {
        for (boolean groupTarget : new boolean[] {true, false}) {
            for (boolean deleteFirst : new boolean[] {true, false}) {
                try (var fixture = new Fixture();
                        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    long group = fixture.group("SESSION");
                    long node = fixture.newNode(group, "127.0.0.1", null, null);
                    fixture.one.updateNode(
                            ACTOR, node, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
                    fixture.one.archiveNode(ACTOR, node, 2);
                    if (groupTarget) {
                        fixture.one.updateGroup(
                                ACTOR, group, new GroupInput(1, null, null, null, false, null, null, null));
                        fixture.one.archiveGroup(ACTOR, group, 2);
                    }
                    Runnable restore = () -> {
                        if (groupTarget)
                            fixture.two.restoreGroup(
                                    ACTOR, group, new GroupInput(3, null, null, null, true, null, null, null));
                        else
                            fixture.two.restoreNode(
                                    ACTOR,
                                    node,
                                    new NodeInput(3, null, null, null, null, null, true, null, null, null, null));
                    };
                    Runnable delete = () -> {
                        if (groupTarget) fixture.one.deleteGroup(ACTOR, group, 3);
                        else fixture.one.deleteNode(ACTOR, node, 3);
                    };
                    var competingPid = new AtomicInteger();
                    var competing = new AtomicReference<Future<Boolean>>();
                    fixture.tx.executeWithoutResult(status -> {
                        int owningPid = fixture.jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                        (deleteFirst ? delete : restore).run();
                        competing.set(executor.submit(() -> {
                            try {
                                fixture.tx.executeWithoutResult(other -> {
                                    competingPid.set(
                                            fixture.jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                                    (deleteFirst ? restore : delete).run();
                                });
                                return true;
                            } catch (BusinessException expected) {
                                return false;
                            }
                        }));
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        boolean blocked = false;
                        while (System.nanoTime() < deadline) {
                            blocked = competingPid.get() != 0
                                    && Boolean.TRUE.equals(fixture.admin.queryForObject(
                                            "SELECT ?=ANY(pg_blocking_pids(?))",
                                            Boolean.class,
                                            owningPid,
                                            competingPid.get()));
                            if (blocked || competing.get().isDone()) break;
                            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                        }
                        assertThat(blocked)
                                .as("competing mutation waits for the parent transaction")
                                .isTrue();
                    });
                    assertThat(competing.get().get(5, TimeUnit.SECONDS)).isFalse();
                    if (deleteFirst) {
                        if (groupTarget)
                            assertThatThrownBy(() -> fixture.one.groupSettings(group))
                                    .isInstanceOf(BusinessException.class);
                        else
                            assertThatThrownBy(() -> fixture.one.nodeSettings(node))
                                    .isInstanceOf(BusinessException.class);
                    } else {
                        assertThat(
                                        groupTarget
                                                ? fixture.one
                                                        .groupSettings(group)
                                                        .enabled()
                                                : fixture.one.nodeSettings(node).enabled())
                                .isTrue();
                    }
                }
            }
        }
    }

    @Test
    void independentServicesAcquireOneStickyRouteAndEndpointEditIsRejected() throws Exception {
        try (var f = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long group = f.group("EXECUTION");
            long node = f.healthyNode(group, "127.0.0.1");
            f.healthyNode(group, "127.0.0.2");
            f.account(group);
            var start = new CyclicBarrier(2);
            var first = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return f.one.acquire(ACCOUNT, group, EXECUTION, null, 1L);
            });
            var second = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return f.two.acquire(ACCOUNT, group, EXECUTION, null, 1L);
            });
            var left = first.get(5, TimeUnit.SECONDS);
            var right = second.get(5, TimeUnit.SECONDS);
            assertThat(left.leaseId()).isEqualTo(right.leaseId());
            assertThat(left.nodeId()).isEqualTo(node);
            assertThatThrownBy(() -> f.two.updateNode(
                            ACTOR,
                            node,
                            new NodeInput(1, null, null, "127.0.0.3", null, null, null, null, null, null, null)))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("PROXY_NODE_IN_USE");
            assertThat(f.one.nodeSettings(node).host()).isEqualTo("127.0.0.1");
            var weighted = f.two.updateNode(
                    ACTOR, node, new NodeInput(1, null, null, null, null, 7, null, "maintenance", null, null, null));
            assertThat(weighted.weight()).isEqualTo(7);
            assertThat(weighted.remark()).isEqualTo("maintenance");
            assertThat(f.one.acquire(ACCOUNT, group, EXECUTION, null, 1L).leaseId())
                    .isEqualTo(left.leaseId());
        }
    }

    @Test
    void expiryAndUnknownNeverRollOverToAnotherNodeOrDirect() throws Exception {
        try (var f = new Fixture()) {
            long group = f.group("EXECUTION");
            long node = f.healthyNode(group, "127.0.0.1");
            f.healthyNode(group, "127.0.0.2");
            f.account(group);
            var route = f.one.acquire(ACCOUNT, group, EXECUTION, null, 1L);
            f.jdbc.update("UPDATE job_execution SET state='WAITING_AUTH' WHERE id=?", EXECUTION);
            f.jdbc.update(
                    "UPDATE checkin_proxy_lease SET expires_at=TIMESTAMP '2020-01-01' WHERE id=?", route.leaseId());
            f.two.maintainLeases();
            assertThat(f.two.acquire(ACCOUNT, group, EXECUTION, null, 1L).nodeId())
                    .isEqualTo(node);
            f.jdbc.update("UPDATE job_execution SET state='UNKNOWN',has_pending_effects=TRUE WHERE id=?", EXECUTION);
            f.two.maintainLeases();
            assertThatThrownBy(() -> f.one.fence(route, false)).isInstanceOf(ProxyUnavailable.class);
            f.one.fence(route, true);
            f.one.release(route);
            assertThat(f.one.acquire(ACCOUNT, group, EXECUTION, null, 1L).leaseId())
                    .isEqualTo(route.leaseId());
            f.one.updateNode(
                    ACTOR, node, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
            assertThatThrownBy(() -> f.two.acquire(ACCOUNT, group, EXECUTION, null, 1L))
                    .isInstanceOf(ProxyUnavailable.class);
            assertThatThrownBy(() -> f.two.acquire(ACCOUNT, null, EXECUTION, null, 1L))
                    .isInstanceOf(ProxyUnavailable.class);
        }
    }

    @Test
    void automaticAndManualProbeShareOneLeaseAndOldResponseDoesNotReviveDisabledNode() throws Exception {
        try (var f = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long group = f.group("EXECUTION");
            long node = f.newNode(group, "127.0.0.1", null, null);
            var start = new CyclicBarrier(2);
            var first = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return f.one.claimProbe(node, "node-one");
            });
            var second = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                f.two.requestProbe(ACTOR, node);
                return f.two.claimProbe(node, "node-two");
            });
            var a = first.get(5, TimeUnit.SECONDS);
            var b = second.get(5, TimeUnit.SECONDS);
            assertThat((a == null) != (b == null)).isTrue();
            var original = a == null ? b : a;
            f.jdbc.update("UPDATE checkin_proxy_node SET probe_lease_until=TIMESTAMP '2020-01-01' WHERE id=?", node);
            var replacement = f.two.claimProbe(node, "replacement");
            assertThat(replacement.epoch()).isGreaterThan(original.epoch());
            f.one.completeProbe(original, true, "HTTP_OK", 1);
            assertThatThrownBy(() -> f.one.fenceProbe(original)).isInstanceOf(ProxyUnavailable.class);
            f.two.fenceProbe(replacement);
            f.one.updateNode(
                    ACTOR, node, new NodeInput(1, null, null, null, null, null, false, null, null, null, null));
            f.two.completeProbe(replacement, true, "HTTP_OK", 1);
            var disabled = f.one.nodeSettings(node);
            assertThat(disabled.enabled()).isFalse();
            assertThat(disabled.healthState()).isEqualTo("DISABLED");
            assertThat(disabled.lastLatencyMs()).isNull();
        }
    }

    @Test
    void sessionPromotionKeepsOneNodeAcrossCredentialRefreshAndNewExecution() throws Exception {
        try (var f = new Fixture()) {
            long group = f.group("SESSION");
            long node = f.healthyNode(group, "127.0.0.1");
            f.healthyNode(group, "127.0.0.2");
            f.account(group);
            f.jdbc.update("UPDATE checkin_account SET enabled=FALSE,auth_generation=1 WHERE id=?", ACCOUNT);
            f.jdbc.update("""
                    INSERT INTO checkin_auth_attempt(id,account_id,generation,kind,state,base_credential_version,requested_by,create_time)
                    VALUES (5,?,1,'COOKIE_IMPORT','EXCHANGING',0,41,CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    """, ACCOUNT);
            var auth = f.one.acquire(ACCOUNT, group, null, 5L, 1L);
            f.one.fence(auth, false);
            var session = f.tx.execute(status -> {
                f.jdbc.update("UPDATE checkin_account SET session_generation=2 WHERE id=?", ACCOUNT);
                return f.two.promoteAuth(auth, 2L);
            });
            assertThat(session.nodeId()).isEqualTo(node);
            f.jdbc.update("UPDATE checkin_account SET credential_version=3,enabled=TRUE WHERE id=?", ACCOUNT);
            assertThat(f.two.acquire(ACCOUNT, group, EXECUTION, null, 2L).nodeId())
                    .isEqualTo(node);
            assertThatThrownBy(() -> f.one.fence(auth, false)).isInstanceOf(ProxyUnavailable.class);
        }
    }

    @Test
    void credentialsAreEncryptedAndCanBeClearedWithoutLeakingThroughSettings() throws Exception {
        try (var f = new Fixture()) {
            long group = f.group("EXECUTION");
            long node = f.newNode(group, "127.0.0.1", "fixture-user", "fixture-secret");
            var settings = f.one.nodeSettings(node);
            String json = JsonMapper.builder().build().writeValueAsString(settings);
            assertThat(settings.hasCredentials()).isTrue();
            assertThat(json).doesNotContain("fixture-user", "fixture-secret", "password", "username");
            assertThat(f.jdbc.queryForObject(
                            "SELECT password_cipher FROM checkin_proxy_node WHERE id=?", String.class, node))
                    .isNotBlank()
                    .doesNotContain("fixture-secret");
            var cleared = f.two.updateNode(
                    ACTOR, node, new NodeInput(1, null, null, null, null, null, null, null, null, null, true));
            assertThat(cleared.hasCredentials()).isFalse();
            assertThat(f.one.nodeSettings(node).version()).isEqualTo(2);
        }
    }

    @Test
    void hysteria2ImportsDeduplicatesAndPreservesEncryptedConfigurationAcrossEdits() throws Exception {
        try (var fixture = new Fixture()) {
            long groupId = fixture.group("EXECUTION");
            String link = "hy2://fixture-auth@proxy.example:443?sni=tls.example";
            var service = fixture.subscriptions(fixture.one, mock(CheckinSubscriptionDownloader.class));
            var preview = service.preview(
                    ACTOR,
                    groupId,
                    new CheckinProxySubscriptionService.PreviewInput(
                            1, null, link + "\n" + link.replace("hy2://", "hysteria2://"), false));
            assertThat(preview.nodes()).allMatch(CheckinProxySubscriptionService.PreviewNode::supported);
            assertThat(JsonMapper.builder().build().writeValueAsString(preview)).doesNotContain("fixture-auth");
            var result = service.apply(ACTOR, groupId, new CheckinProxySubscriptionService.ApplyInput(preview.token()));
            assertThat(result.added()).isEqualTo(1);
            long nodeId = fixture.jdbc.queryForObject(
                    "SELECT id FROM checkin_proxy_node WHERE group_id=?", Long.class, groupId);
            var node = fixture.one.nodeSettings(nodeId);
            assertThat(node.scheme()).isEqualTo("HYSTERIA2");
            String cipher = fixture.jdbc.queryForObject(
                    "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId);
            assertThat(cipher).doesNotContain("fixture-auth", "hy2://");
            var updated = fixture.two.updateNode(
                    ACTOR, nodeId, new NodeInput(1, null, null, null, null, 5, false, null, null, null, null));
            assertThat(updated.hasCredentials()).isTrue();
            assertThat(updated.weight()).isEqualTo(5);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId))
                    .isEqualTo(cipher);
            assertThatThrownBy(() -> fixture.one.updateNode(
                            ACTOR,
                            nodeId,
                            new NodeInput(2, null, null, null, null, null, null, null, null, null, true)))
                    .hasMessageContaining("认证不能清空");
            assertThatThrownBy(() -> fixture.one.updateNode(
                            ACTOR,
                            nodeId,
                            new NodeInput(2, null, "VLESS", null, null, null, null, null, null, null, null)))
                    .hasMessageContaining("VLESS");
            assertThat(fixture.one.nodeSettings(nodeId).version()).isEqualTo(2);
            var changed = fixture.one.updateNode(
                    ACTOR,
                    nodeId,
                    new NodeInput(2, null, "SOCKS5", "proxy.example", 1080, null, false, null, null, null, null));
            assertThat(changed.hasCredentials()).isFalse();
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId))
                    .isNull();
        }
    }

    @Test
    void vlessConfigurationIsEncryptedPreservedFencedAndRemovedOnProtocolSwitch() throws Exception {
        try (var fixture = new Fixture()) {
            long groupId = fixture.group("EXECUTION");
            String link =
                    "vless://11111111-1111-4111-8111-111111111111@proxy.example:443?type=ws&security=tls&path=%2Ftest"
                            + "&ech=ech.example%2Bhttps%3A%2F%2Fdns.example%2Fdns-query";
            var created = fixture.one.createNode(
                    ACTOR,
                    new NodeInput(
                            null, Long.toString(groupId), "vless", null, null, 1, true, null, null, null, null, link));
            long nodeId = Long.parseLong(created.id());
            assertThat(created.scheme()).isEqualTo("VLESS");
            assertThat(created.host()).isEqualTo("proxy.example");
            assertThat(created.hasCredentials()).isTrue();
            String cipher = fixture.jdbc.queryForObject(
                    "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId);
            assertThat(cipher).isNotBlank().doesNotContain("11111111", "vless://");
            assertThat(JsonMapper.builder().build().writeValueAsString(created)).doesNotContain("11111111", "proxyUri");
            var updated = fixture.two.updateNode(
                    ACTOR, nodeId, new NodeInput(1, null, null, null, null, 2, null, null, null, null, null));
            assertThat(updated.version()).isEqualTo(2);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId))
                    .isEqualTo(cipher);
            var probe = fixture.one.claimProbe(nodeId, "setup");
            assertThat(fixture.one.probeRoute(probe).protocolConfig()).isEqualTo(link);
            fixture.one.completeProbe(probe, true, "HTTP_OK", 20);
            fixture.account(groupId);
            var route = fixture.one.acquire(ACCOUNT, groupId, EXECUTION, null, 1L);
            assertThat(route.protocolConfig()).isEqualTo(link);
            assertThatThrownBy(() -> fixture.two.updateNode(
                            ACTOR,
                            nodeId,
                            new NodeInput(
                                    2,
                                    null,
                                    "VLESS",
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    link + "&host=other.example")))
                    .hasMessageContaining("PROXY_NODE_IN_USE");
            fixture.jdbc.update("UPDATE checkin_proxy_lease SET state='RELEASED' WHERE id=?", route.leaseId());
            var changed = fixture.one.updateNode(
                    ACTOR,
                    nodeId,
                    new NodeInput(2, null, "socks5", "127.0.0.1", 1080, null, false, null, "user", "secret", null));
            assertThat(changed.scheme()).isEqualTo("SOCKS5");
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId))
                    .isNull();
        }
    }

    @Test
    void rejectedProtocolUpdatesKeepPriorSettingsAndSocksEnforcesByteLimits() throws Exception {
        try (var fixture = new Fixture()) {
            long groupId = fixture.group("EXECUTION");
            long nodeId = fixture.newNode(groupId, "127.0.0.1", "user", "secret".repeat(50));
            assertThatThrownBy(() -> fixture.one.updateNode(
                            ACTOR,
                            nodeId,
                            new NodeInput(1, null, "SOCKS5", null, null, null, null, null, null, null, null)))
                    .hasMessageContaining("255");
            assertThat(fixture.one.nodeSettings(nodeId).scheme()).isEqualTo("HTTP");
            assertThat(fixture.one.nodeSettings(nodeId).version()).isEqualTo(1);
            assertThatThrownBy(() -> fixture.one.updateNode(
                            ACTOR,
                            nodeId,
                            new NodeInput(1, null, "VLESS", null, null, null, null, null, null, null, null)))
                    .hasMessageContaining("VLESS");
            var changed = fixture.one.updateNode(
                    ACTOR, nodeId, new NodeInput(1, null, "SOCKS5", null, null, null, null, null, null, null, true));
            assertThat(changed.hasCredentials()).isFalse();
            assertThat(changed.scheme()).isEqualTo("SOCKS5");
        }
    }

    @Test
    void subscriptionImportIsAtomicEncryptedAndIdempotentAcrossConnections() throws Exception {
        try (var fixture = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long group = fixture.group("EXECUTION");
            var download = mock(CheckinSubscriptionDownloader.class);
            String url = "https://subscription.example/list?token=private-token";
            when(download.download(url))
                    .thenReturn(
                            "socks5://alice:private-secret@proxy.example:1080#Primary\nsocks5://alice:private-secret@proxy.example:1080#Duplicate\ntrojan://secret@proxy.example:443");
            var first = fixture.subscriptions(fixture.one, download);
            var second = fixture.subscriptions(fixture.two, download);
            var preview =
                    first.preview(ACTOR, group, new CheckinProxySubscriptionService.PreviewInput(1, url, null, false));
            assertThat(preview.nodes()).hasSize(3);
            assertThat(JsonMapper.builder().build().writeValueAsString(preview))
                    .doesNotContain("private-secret", "private-token");
            var barrier = new CyclicBarrier(2);
            var input = new CheckinProxySubscriptionService.ApplyInput(preview.token());
            var left = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return first.apply(ACTOR, group, input);
            });
            var right = executor.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return second.apply(ACTOR, group, input);
            });
            var result = left.get(10, TimeUnit.SECONDS);
            assertThat(right.get(10, TimeUnit.SECONDS)).isEqualTo(result);
            assertThat(result.added()).isEqualTo(1);
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.unsupported()).isEqualTo(1);
            assertThat(first.settings(group).configured()).isTrue();
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT subscription_url_cipher FROM checkin_proxy_group WHERE id=?", String.class, group))
                    .doesNotContain("private-token", "subscription.example");
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM checkin_proxy_node WHERE group_id=?", Integer.class, group))
                    .isEqualTo(1);
            when(download.download(url))
                    .thenReturn("socks5://alice:private-secret@proxy.example:1080#Renamed\nhttp://new.example:8080");
            var refresh =
                    second.preview(ACTOR, group, new CheckinProxySubscriptionService.PreviewInput(2, null, null, true));
            var refreshed = second.apply(ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(refresh.token()));
            assertThat(refreshed.added()).isEqualTo(1);
            assertThat(refreshed.skipped()).isEqualTo(1);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT remark FROM checkin_proxy_node WHERE host='proxy.example'", String.class))
                    .isEqualTo("Primary");
            second.clear(ACTOR, group, refreshed.version());
            assertThat(first.settings(group).configured()).isFalse();
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM checkin_proxy_node WHERE group_id=?", Integer.class, group))
                    .isEqualTo(2);
        }
    }

    @Test
    void previewIsBoundToActorGroupVersionAndLatestSnapshot() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            var service = fixture.subscriptions(fixture.one, mock(CheckinSubscriptionDownloader.class));
            var input = new CheckinProxySubscriptionService.PreviewInput(1, null, "http://proxy.example:8080", false);
            var old = service.preview(ACTOR, group, input);
            var latest = service.preview(ACTOR, group, input);
            assertThatThrownBy(() ->
                            service.apply(ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(old.token())))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.apply(
                            ACTOR + 1, group, new CheckinProxySubscriptionService.ApplyInput(latest.token())))
                    .isInstanceOf(BusinessException.class);
            fixture.two.updateGroup(ACTOR, group, new GroupInput(1, "changed", null, null, null, null, null, null));
            assertThatThrownBy(() ->
                            service.apply(ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(latest.token())))
                    .isInstanceOf(BusinessException.class);
            assertThat(fixture.jdbc.queryForObject("SELECT count(*) FROM checkin_proxy_node", Integer.class))
                    .isZero();
        }
    }

    @Test
    void failedImportRollsBackNodesSubscriptionAndVersionAndCanRetry() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            var service = fixture.subscriptions(fixture.one, mock(CheckinSubscriptionDownloader.class));
            var preview = service.preview(
                    ACTOR,
                    group,
                    new CheckinProxySubscriptionService.PreviewInput(
                            1, null, "http://ok.example:8080\nhttp://reject.example:8080", false));
            fixture.jdbc.execute(
                    "ALTER TABLE checkin_proxy_node ADD CONSTRAINT subscription_fixture_denied CHECK(host <> 'reject.example')");
            var input = new CheckinProxySubscriptionService.ApplyInput(preview.token());
            assertThatThrownBy(() -> service.apply(ACTOR, group, input))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(fixture.jdbc.queryForObject("SELECT count(*) FROM checkin_proxy_node", Integer.class))
                    .isZero();
            assertThat(service.settings(group).version()).isEqualTo(1);
            fixture.jdbc.execute("ALTER TABLE checkin_proxy_node DROP CONSTRAINT subscription_fixture_denied");
            assertThat(service.apply(ACTOR, group, input).added()).isEqualTo(2);
        }
    }

    @Test
    void echSubscriptionImportPreservesEncryptedConfigurationAndRejectsInvalidUpdates() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            String link = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443"
                    + "?type=ws&security=tls&sni=tls.example&host=cdn.example&path=%2Fsocket&alpn="
                    + "&ech=ech.example%2Bhttps%3A%2F%2Fdns.example%2Fdns-query";
            var service = fixture.subscriptions(fixture.one, mock(CheckinSubscriptionDownloader.class));
            var preview = service.preview(
                    ACTOR, group, new CheckinProxySubscriptionService.PreviewInput(1, null, link + "#ECH", false));
            assertThat(preview.nodes()).hasSize(1).allMatch(CheckinProxySubscriptionService.PreviewNode::supported);
            assertThat(JsonMapper.builder().build().writeValueAsString(preview))
                    .doesNotContain("11111111", "ech.example", "dns.example");
            var applied = service.apply(ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(preview.token()));
            assertThat(applied.added()).isEqualTo(1);
            long nodeId = fixture.jdbc.queryForObject(
                    "SELECT id FROM checkin_proxy_node WHERE group_id=?", Long.class, group);
            String cipher = fixture.jdbc.queryForObject(
                    "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId);
            assertThat(cipher).doesNotContain("11111111", "ech.example", "dns.example");
            var probe = fixture.one.claimProbe(nodeId, "ech-fixture");
            assertThat(fixture.one.probeRoute(probe).protocolConfig()).isEqualTo(link + "#ECH");
            fixture.one.completeProbe(probe, true, "HTTP_OK", 20);
            int version = fixture.one.nodeSettings(nodeId).version();
            assertThatThrownBy(() -> fixture.two.updateNode(
                            ACTOR,
                            nodeId,
                            new NodeInput(
                                    version,
                                    null,
                                    "VLESS",
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    link.replace("security=tls", "security=none"))))
                    .hasMessageContaining("ECH");
            assertThat(fixture.one.nodeSettings(nodeId).version()).isEqualTo(version);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?", String.class, nodeId))
                    .isEqualTo(cipher);
            var updated = fixture.two.updateNode(
                    ACTOR,
                    nodeId,
                    new NodeInput(
                            version,
                            null,
                            "VLESS",
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            link.replace("ech.example", "updated.example")));
            var nextProbe = fixture.one.claimProbe(nodeId, "ech-updated");
            assertThat(fixture.one.probeRoute(nextProbe).protocolConfig()).contains("updated.example");
            fixture.one.completeProbe(nextProbe, true, "HTTP_OK", 20);
            assertThat(updated.version()).isEqualTo(version + 1);
            var duplicate = service.preview(
                    ACTOR,
                    group,
                    new CheckinProxySubscriptionService.PreviewInput(
                            2,
                            null,
                            link.replace("ech.example", "updated.example").replace("%2B", "+"),
                            false));
            var result = service.apply(ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(duplicate.token()));
            assertThat(result.added()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
        }
    }

    @Test
    void subscriptionDeduplicatesManualNodesAndClearsArchivedVlessSecrets() throws Exception {
        try (var fixture = new Fixture()) {
            long group = fixture.group("EXECUTION");
            String link = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443?security=tls"
                    + "&host=&path=&serviceName=&headerType=none&quicSecurity=none&insecure=0&pcs=";
            var node = fixture.one.createNode(
                    ACTOR,
                    new NodeInput(
                            null,
                            Long.toString(group),
                            "VLESS",
                            null,
                            null,
                            1,
                            false,
                            "manual",
                            null,
                            null,
                            null,
                            link));
            var service = fixture.subscriptions(fixture.one, mock(CheckinSubscriptionDownloader.class));
            var preview = service.preview(
                    ACTOR,
                    group,
                    new CheckinProxySubscriptionService.PreviewInput(
                            1, null, link.substring(0, link.indexOf("&host=")) + "#Renamed", false));
            var result = service.apply(ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(preview.token()));
            assertThat(result.added()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            fixture.one.archiveNode(ACTOR, Long.parseLong(node.id()), 1);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT protocol_config_cipher FROM checkin_proxy_node WHERE id=?",
                            String.class,
                            Long.parseLong(node.id())))
                    .isNull();
            fixture.one.updateGroup(ACTOR, group, new GroupInput(2, null, null, null, false, null, null, null));
            fixture.one.archiveGroup(ACTOR, group, 3);
            assertThat(fixture.jdbc.queryForObject(
                            "SELECT subscription_preview_cipher FROM checkin_proxy_group WHERE id=?",
                            String.class,
                            group))
                    .isNull();
            assertThatThrownBy(() -> service.apply(
                            ACTOR, group, new CheckinProxySubscriptionService.ApplyInput(preview.token())))
                    .isInstanceOf(BusinessException.class);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "proxy_audit_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final TransactionTemplate tx;
        private final CheckinProxyService one;
        private final CheckinProxyService two;
        private final JobCredentialVault vault;
        private final DataSourceTransactionManager manager;

        Fixture() throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            Path migrations = Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration");
            try (var connection = source.getConnection();
                    var statement = connection.createStatement()) {
                connection.setAutoCommit(false);
                statement.execute(Files.readString(migrations.resolve("V20260914001__init.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261120007__checkin_proxy_lifecycle.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261129001__checkin_proxy_protocols.sql")));
                statement.execute(
                        Files.readString(migrations.resolve("V20261129002__checkin_proxy_subscriptions.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261129005__checkin_proxy_deletion.sql")));
                connection.commit();
            }
            var config = new MybatisConfiguration();
            config.setEnvironment(new Environment("proxy", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            var global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            var ids = new AtomicLong(1_000_000);
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject meta) {
                    if (meta.getValue("id") == null) meta.setValue("id", ids.incrementAndGet());
                    if (meta.hasSetter("createTime") && meta.getValue("createTime") == null)
                        meta.setValue("createTime", now());
                    if (meta.hasSetter("updateTime") && meta.getValue("updateTime") == null)
                        meta.setValue("updateTime", now());
                }

                @Override
                public void updateFill(MetaObject meta) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            config.addMapper(CheckinProxyGroupMapper.class);
            config.addMapper(CheckinProxyNodeMapper.class);
            config.addMapper(CheckinProxyLeaseMapper.class);
            config.addMapper(JobAuditEventMapper.class);
            var sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            vault = new JobCredentialVault(
                    "fixture", Map.of("fixture", Base64.getEncoder().encodeToString(new byte[32])));
            var plugins = mock(PluginRegistry.class);
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
            manager = new DataSourceTransactionManager(source);
            tx = new TransactionTemplate(manager);
            one = new CheckinProxyService(
                    jdbc,
                    sessions.getMapper(CheckinProxyGroupMapper.class),
                    sessions.getMapper(CheckinProxyNodeMapper.class),
                    sessions.getMapper(CheckinProxyLeaseMapper.class),
                    sessions.getMapper(JobAuditEventMapper.class),
                    vault,
                    plugins,
                    manager);
            two = new CheckinProxyService(
                    jdbc,
                    sessions.getMapper(CheckinProxyGroupMapper.class),
                    sessions.getMapper(CheckinProxyNodeMapper.class),
                    sessions.getMapper(CheckinProxyLeaseMapper.class),
                    sessions.getMapper(JobAuditEventMapper.class),
                    vault,
                    plugins,
                    manager);
        }

        CheckinProxySubscriptionService subscriptions(
                CheckinProxyService service, CheckinSubscriptionDownloader downloader) {
            return new CheckinProxySubscriptionService(jdbc, service, vault, downloader, manager);
        }

        long group(String scope) {
            return Long.parseLong(one.createGroup(
                            ACTOR,
                            new GroupInput(
                                    null,
                                    "fixture",
                                    "ROUND_ROBIN",
                                    scope,
                                    true,
                                    "https://example.test/health",
                                    null,
                                    new HealthPolicy(300, 3, 1, 200, 299)))
                    .id());
        }

        long newNode(long group, String host, String user, String password) {
            return Long.parseLong(one.createNode(
                            ACTOR,
                            new NodeInput(
                                    null,
                                    Long.toString(group),
                                    "HTTP",
                                    host,
                                    8080,
                                    1,
                                    true,
                                    null,
                                    user,
                                    password,
                                    null))
                    .id());
        }

        long healthyNode(long group, String host) {
            long node = newNode(group, host, null, null);
            one.completeProbe(one.claimProbe(node, "setup"), true, "HTTP_OK", 20);
            return node;
        }

        void makeUnhealthy(long node) {
            for (int attempt = 0; attempt < 3; attempt++) {
                one.requestProbe(ACTOR, node);
                one.completeProbe(one.claimProbe(node, "setup-failure"), false, "PROBE_FAILED", 20);
            }
            assertThat(one.nodeSettings(node).healthState()).isEqualTo("UNHEALTHY");
        }

        void account(long group) {
            tx.executeWithoutResult(status -> {
                var now = now();
                jdbc.update("""
                        INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,
                            business_timezone,day_reset_at,enabled,version,create_time,update_time)
                        VALUES (1,'fixture','Site','https://example.test','["https://example.test"]','BUTTON_REWARD','HTTP',
                            'UTC','00:00',TRUE,1,?,?)
                        """, now, now);
                jdbc.update("""
                        INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,
                            version,create_time,update_time) VALUES (3,'account:2','Account','checkin','CHECKIN','ACTIVE',
                            '{"accountId":"2"}','{}',1,?,?)
                        """, now, now);
                jdbc.update("""
                        INSERT INTO checkin_account(id,site_id,label,job_definition_id,auth_type,site_adapter_type,credential_version,
                            session_generation,auth_generation,session_health,use_proxy_pool,proxy_group_id,enabled,
                            version,create_time,update_time)
                        VALUES (2,1,'fixture',3,'COOKIE_IMPORT','HTTP_COOKIE',1,1,0,'VALID',TRUE,?,TRUE,1,?,?)
                        """, group, now, now);
                jdbc.update("""
                        INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,
                            deadline_at,state,definition_version,create_time,update_time)
                        VALUES (4,3,'exec-4','MANUAL','MANUAL',?,?,?,'READY',1,?,?)
                        """, now, now, now.plusHours(1), now, now);
            });
        }

        void nextExecution(long id) {
            jdbc.update("""
                    INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,
                        available_at,deadline_at,state,definition_version,create_time,update_time)
                    SELECT ?,definition_id,?,'MANUAL','MANUAL',scheduled_for,available_at,deadline_at,
                        'READY',definition_version,create_time,update_time FROM job_execution WHERE id=?
                    """, id, "exec-" + id, EXECUTION);
        }

        private LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
