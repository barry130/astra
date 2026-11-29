package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResult;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperation;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroup;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLease;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNode;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersion;
import com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersionMapper;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.exception.BusinessException;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CheckinReadBoundaryTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FIXTURE = "synthetic-fixture-do-not-serialize";

    @Test
    void controllerRoutesDeclareResourcePermissionsAndOnlyReads() {
        assertThat(CheckinAdminController.class
                        .getAnnotation(RequestMapping.class)
                        .value())
                .containsExactly("/api/v1/admin/plugin/checkin");
        Map<String, String> resourcePermissions = Map.of(
                "/sites",
                "site",
                "/sites/{id}",
                "site",
                "/accounts",
                "account",
                "/accounts/{id}",
                "account",
                "/providers",
                "provider",
                "/providers/{id}",
                "provider",
                "/sites/{id}/workflow-versions",
                "workflow",
                "/workflow-versions/{id}",
                "workflow",
                "/daily-results",
                "run",
                "/daily-results/{id}",
                "run");
        Map<String, String> expected = new HashMap<>(resourcePermissions);
        for (String resource : List.of("/proxy-groups", "/proxy-nodes")) {
            expected.put(resource, "proxy");
            expected.put(resource + "/{id}", "proxy");
        }
        for (Method method : CheckinAdminController.class.getDeclaredMethods()) {
            GetMapping mapping = method.getAnnotation(GetMapping.class);
            assertThat(mapping).isNotNull();
            assertThat(mapping.value()).hasSize(1);
            String resource = expected.remove(mapping.value()[0]);
            assertThat(resource).isNotNull();
            assertThat(method.getAnnotation(RequiresPermission.class).value())
                    .containsExactly("admin:checkin:" + resource + ":view");
        }
        assertThat(expected).isEmpty();
    }

    @Test
    void proxyNodePageContainsSafeMetadataOnly() {
        Fixture fixture = new Fixture();
        CheckinProxyNode node = new CheckinProxyNode();
        node.setId(9007199254740993L);
        node.setGroupId(8L);
        node.setUsernameCipher(FIXTURE);
        node.setPasswordCipher(FIXTURE);
        node.setProbeOwner(FIXTURE);
        node.setProbeEpoch(88L);
        node.setProbeLeaseUntil(LocalDateTime.of(2026, 11, 19, 14, 0));
        when(fixture.nodes.<Page<CheckinProxyNode>>selectPage(any(), any())).thenAnswer(invocation -> {
            Page<CheckinProxyNode> page = invocation.getArgument(0);
            QueryWrapper<CheckinProxyNode> query = invocation.getArgument(1);
            assertThat(page.getCurrent()).isEqualTo(2);
            assertThat(page.getSize()).isEqualTo(10);
            assertThat(query.getSqlSelect())
                    .contains("CASE WHEN username_cipher", "CASE WHEN password_cipher")
                    .doesNotContain("probe_owner", "probe_epoch", "probe_lease_until");
            assertThat(query.getSqlSegment()).contains("group_id", "enabled", "health_state", "ORDER BY id ASC");
            assertThat(query.getParamNameValuePairs().values()).contains(8L, true, "HEALTHY");
            return page.setRecords(List.of(node)).setTotal(11);
        });
        var result = fixture.service.nodes(2, 10, 8L, true, CheckinReadService.ProxyHealth.HEALTHY);
        assertThat(result.total()).isEqualTo(11);
        assertThat(result.records().getFirst().id()).isEqualTo("9007199254740993");
        assertThat(result.records().getFirst().hasPassword()).isTrue();
        assertThat(JSON.writeValueAsString(result)).doesNotContain(FIXTURE, "Cipher", "probeLease", "probeEpoch");
    }

    @Test
    void workflowProxyGroupAndDailyResultsDoNotExposeRawConfigurationOrEvidence() {
        CheckinWorkflowVersion workflow = new CheckinWorkflowVersion();
        workflow.setStepsJson(FIXTURE);
        workflow.setCapabilitiesJson(FIXTURE);
        workflow.setInputSchemaJson(FIXTURE);
        CheckinProxyGroup group = new CheckinProxyGroup();
        group.setHealthCheckUrl(FIXTURE);
        group.setHealthPolicyJson(FIXTURE);
        group.setSelectionCursor(63L);
        CheckinDailyResult daily = new CheckinDailyResult();
        daily.setEvidenceJson(FIXTURE);
        daily.setRewardSummaryJson(FIXTURE);
        daily.setRemoteSubject(FIXTURE);
        LocalDateTime verified = LocalDateTime.of(2026, 11, 19, 14, 0);
        daily.setVerifiedAt(verified);
        var dailyView = CheckinReadService.dailyView(daily);
        assertThat(dailyView.verifiedAt()).isEqualTo(verified.atOffset(ZoneOffset.UTC));
        assertThat(JSON.writeValueAsString(List.of(
                        CheckinReadService.workflowView(workflow), CheckinReadService.groupView(group), dailyView)))
                .doesNotContain(FIXTURE, "selectionCursor", "evidenceJson", "rewardSummaryJson", "remoteSubject");
    }

    @Test
    void invalidFiltersAndDisabledPluginFailBeforePersistence() {
        Fixture fixture = new Fixture();
        assertThatThrownBy(() -> fixture.service.sites(0, 20, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.service.providers(1, 101, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.service.accounts(1, 20, -1L, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.service.dailyResults(
                        1, 20, null, null, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 19)))
                .isInstanceOf(IllegalArgumentException.class);
        when(fixture.plugins.isEnabled(CheckinPlugin.ID)).thenReturn(false);
        assertThatThrownBy(() -> fixture.service.node(1)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(fixture.sites, fixture.providers, fixture.accounts, fixture.daily, fixture.nodes);
    }

    @Test
    void schemaMatchesEntitiesAndProxyLeasePredicateUsesTypedLiterals() throws Exception {
        for (Class<?> row : List.of(
                CheckinWorkflowVersion.class,
                CheckinOperation.class,
                CheckinDailyResult.class,
                CheckinProxyGroup.class,
                CheckinProxyNode.class,
                CheckinProxyLease.class)) {
            String table = row.getAnnotation(TableName.class).value();
            try (InputStream input = getClass().getResourceAsStream("/schema/" + table + ".json")) {
                assertThat(input).isNotNull();
                JsonNode schema = JSON.readTree(input);
                assertThat(schema.path("tableName").asString()).isEqualTo(table);
                Map<String, Field> fields = new HashMap<>();
                for (Class<?> type = row; type != Object.class; type = type.getSuperclass()) {
                    for (Field field : type.getDeclaredFields()) {
                        fields.put(field.getName(), field);
                    }
                }
                for (JsonNode mapped : schema.path("fields")) {
                    Field field = fields.remove(mapped.path("fieldName").asString());
                    assertThat(field).isNotNull();
                    assertThat(field.getType().getSimpleName())
                            .isEqualTo(mapped.path("fieldType").asString());
                    if ("id".equals(field.getName())) {
                        assertThat(mapped.path("mybatisPlusIdType").asString()).isEqualTo("INPUT");
                        assertThat(field.getAnnotation(TableId.class).type()).isEqualTo(IdType.INPUT);
                    } else if ("createTime".equals(field.getName())) {
                        assertThat(mapped.path("isAutoFill").asString()).isEqualTo("INSERT");
                        assertThat(field.getAnnotation(TableField.class).fill()).isEqualTo(FieldFill.INSERT);
                    }
                }
                assertThat(fields).isEmpty();
                if (row == CheckinProxyLease.class) {
                    JsonNode predicate = java.util.stream.StreamSupport.stream(
                                    schema.path("indexes").spliterator(), false)
                            .filter(index -> "uk_checkin_proxy_lease_live_scope"
                                    .equals(index.path("indexName").asString()))
                            .findFirst()
                            .orElseThrow()
                            .path("predicate");
                    assertThat(predicate.path("op").asString()).isEqualTo("IN");
                    assertThat(predicate.path("column").asString()).isEqualTo("state");
                    assertThat(predicate.path("literals").path(0).path("type").asString())
                            .isEqualTo("STRING");
                    assertThat(predicate.path("literals").path(0).path("value").asString())
                            .isEqualTo("ACTIVE");
                    assertThat(predicate.path("literals").path(1).path("type").asString())
                            .isEqualTo("STRING");
                    assertThat(predicate.path("literals").path(1).path("value").asString())
                            .isEqualTo("QUARANTINED");
                }
            }
        }
    }

    private static final class Fixture {
        private final PluginRegistry plugins = mock(PluginRegistry.class);
        private final CheckinSiteMapper sites = mock(CheckinSiteMapper.class);
        private final CheckinAccountMapper accounts = mock(CheckinAccountMapper.class);
        private final CheckinProviderMapper providers = mock(CheckinProviderMapper.class);
        private final CheckinDailyResultMapper daily = mock(CheckinDailyResultMapper.class);
        private final CheckinProxyNodeMapper nodes = mock(CheckinProxyNodeMapper.class);
        private final CheckinReadService service = new CheckinReadService(
                plugins,
                sites,
                accounts,
                providers,
                mock(CheckinWorkflowVersionMapper.class),
                mock(CheckinProxyGroupMapper.class),
                nodes,
                daily);

        private Fixture() {
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
        }
    }
}
