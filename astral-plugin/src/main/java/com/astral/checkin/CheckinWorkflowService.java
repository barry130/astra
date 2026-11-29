package com.astral.checkin;

import com.astral.checkin.CheckinDtos.SaveWorkflow;
import com.astral.checkin.CheckinDtos.WorkflowFieldError;
import com.astral.checkin.CheckinDtos.WorkflowValidation;
import com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersion;
import com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersionMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.plugin.api.PluginRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Immutable, versioned workflow draft and publication entry points. */
@Service
public class CheckinWorkflowService {
    private final CheckinSiteMapper sites;
    private final CheckinWorkflowVersionMapper workflows;
    private final JobAuditEventMapper audits;
    private final PluginRegistry plugins;
    private final TransactionTemplate transactions;
    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public CheckinWorkflowService(
            CheckinSiteMapper sites,
            CheckinWorkflowVersionMapper workflows,
            JobAuditEventMapper audits,
            PluginRegistry plugins,
            PlatformTransactionManager transactionManager,
            JdbcTemplate jdbc) {
        this.sites = sites;
        this.workflows = workflows;
        this.audits = audits;
        this.plugins = plugins;
        this.transactions = new JobTransactionTemplate(transactionManager);
        this.jdbc = jdbc;
    }

    public CheckinReadService.WorkflowView createDraft(long actorId, long siteId, SaveWorkflow input) {
        enabled();
        positive(actorId);
        positive(siteId);
        if (input == null
                || input.expectedSiteVersion() == null
                || input.expectedSiteVersion() < 1
                || input.executorType() == null
                || input.content() == null) {
            throw new IllegalArgumentException("expectedSiteVersion, executorType and content are required");
        }
        String content = normalizedContent(input.content());
        if (content.getBytes(StandardCharsets.UTF_8).length > CheckinWorkflow.MAX_DOCUMENT_BYTES) {
            throw new IllegalArgumentException("Workflow document exceeds the size limit");
        }
        return transactions.execute(status -> {
            CheckinSite site = siteLock(siteId);
            version(site, input.expectedSiteVersion());
            if (site.getArchivedAt() != null || !input.executorType().name().equals(site.getExecutorType())) {
                throw BusinessException.of("Workflow executor must match an active site configuration");
            }
            int versionNo = Objects.requireNonNullElse(jdbcMaxVersion(siteId), 0) + 1;
            CheckinWorkflowVersion workflow = new CheckinWorkflowVersion();
            workflow.setSiteId(siteId);
            workflow.setVersionNo(versionNo);
            workflow.setState("DRAFT");
            workflow.setExecutorType(input.executorType().name());
            workflow.setStepsJson(content);
            workflow.setInputSchemaJson("{}");
            workflow.setCapabilitiesJson("[]");
            workflow.setContentHash(sha256(content));
            workflow.initialize(dbNow(), actorId);
            if (workflows.insert(workflow) != 1 || workflow.getId() == null) {
                throw new IllegalStateException("Workflow version insert failed");
            }
            bumpSite(site, input.expectedSiteVersion(), actorId);
            audit(
                    actorId,
                    workflow.getId(),
                    "WORKFLOW_DRAFT_CREATE",
                    null,
                    1,
                    Map.of(
                            "siteId",
                            Long.toString(siteId),
                            "versionNo",
                            versionNo,
                            "contentHash",
                            workflow.getContentHash()));
            return CheckinReadService.workflowView(workflow);
        });
    }

    public WorkflowValidation validate(long workflowId) {
        enabled();
        positive(workflowId);
        CheckinWorkflowVersion workflow = Objects.requireNonNull(workflows.selectById(workflowId), "workflowVersion");
        CheckinSite site = Objects.requireNonNull(sites.selectById(workflow.getSiteId()), "site");
        return validate(workflow, site);
    }

    public CheckinReadService.WorkflowView publish(long actorId, long workflowId, Integer expectedSiteVersion) {
        enabled();
        positive(actorId);
        positive(workflowId);
        if (expectedSiteVersion == null || expectedSiteVersion < 1) {
            throw new IllegalArgumentException("expectedSiteVersion is required");
        }
        CheckinWorkflowVersion hint = Objects.requireNonNull(workflows.selectById(workflowId), "workflowVersion");
        return transactions.execute(status -> {
            CheckinSite site = siteLock(hint.getSiteId());
            version(site, expectedSiteVersion);
            if (site.getArchivedAt() != null) {
                throw BusinessException.of("Archived sites cannot publish workflows");
            }
            CheckinWorkflowVersion workflow = workflows.lock(workflowId);
            if (workflow == null || !Objects.equals(workflow.getSiteId(), site.getId())) {
                throw BusinessException.of("Workflow version not found");
            }
            if (!"DRAFT".equals(workflow.getState()) || workflow.getRevokedAt() != null) {
                throw BusinessException.of("Only an unrevoked draft can be published");
            }
            WorkflowValidation validation = validate(workflow, site);
            if (!validation.valid()) {
                throw BusinessException.of("Workflow validation failed: "
                        + validation.errors().getFirst().code());
            }
            LocalDateTime now = dbNow();
            if (workflows.publish(workflowId, site.getId(), now, actorId) != 1) {
                throw BusinessException.of("Workflow publish state conflict");
            }
            if (sites.update(
                            null,
                            com.baomidou.mybatisplus.core.toolkit.Wrappers.<CheckinSite>lambdaUpdate()
                                    .eq(CheckinSite::getId, site.getId())
                                    .eq(CheckinSite::getVersion, expectedSiteVersion)
                                    .isNull(CheckinSite::getArchivedAt)
                                    .set(CheckinSite::getPublishedWorkflowId, workflowId)
                                    .set(CheckinSite::getVersion, expectedSiteVersion + 1)
                                    .set(CheckinSite::getUpdateBy, actorId)
                                    .set(CheckinSite::getUpdateTime, now))
                    != 1) {
                throw BusinessException.of("Site version conflict");
            }
            site.setPublishedWorkflowId(workflowId);
            site.setVersion(expectedSiteVersion + 1);
            site.setUpdateBy(actorId);
            site.setUpdateTime(now);
            workflow.setState("PUBLISHED");
            workflow.setPublishedAt(now);
            workflow.setPublishedBy(actorId);
            audit(
                    actorId,
                    workflowId,
                    "WORKFLOW_PUBLISH",
                    null,
                    workflow.getVersion(),
                    Map.of("siteId", Long.toString(site.getId()), "siteVersion", site.getVersion()));
            return CheckinReadService.workflowView(workflow);
        });
    }

    private WorkflowValidation validate(CheckinWorkflowVersion workflow, CheckinSite site) {
        try {
            if (!sha256(workflow.getStepsJson()).equals(workflow.getContentHash())) {
                return new WorkflowValidation(
                        false, List.of(new WorkflowFieldError("content", "CONTENT_HASH_MISMATCH")));
            }
            JsonNode content = json.readTree(workflow.getStepsJson());
            if ("BROWSER".equals(workflow.getExecutorType())) {
                CheckinBrowserWorkflow.compile(content, workflow.getExecutorType(), site.getTemplateType());
            } else {
                CheckinWorkflow.compile(content, workflow.getExecutorType(), site.getTemplateType());
            }
            return new WorkflowValidation(true, List.of());
        } catch (CheckinBrowserWorkflow.Invalid invalid) {
            return new WorkflowValidation(false, List.of(new WorkflowFieldError(invalid.path(), invalid.code())));
        } catch (CheckinWorkflow.Invalid invalid) {
            return new WorkflowValidation(false, List.of(new WorkflowFieldError(invalid.path(), invalid.code())));
        } catch (RuntimeException invalid) {
            return new WorkflowValidation(false, List.of(new WorkflowFieldError("content", "INVALID_WORKFLOW")));
        }
    }

    private String normalizedContent(JsonNode content) {
        try {
            return json.writeValueAsString(content);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid workflow content");
        }
    }

    private CheckinSite siteLock(long id) {
        CheckinSite site = sites.lock(id);
        if (site == null) throw BusinessException.of("Check-in site not found");
        return site;
    }

    private Integer jdbcMaxVersion(long siteId) {
        Integer current = workflows
                .selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.<CheckinWorkflowVersion>lambdaQuery()
                        .eq(CheckinWorkflowVersion::getSiteId, siteId)
                        .orderByDesc(CheckinWorkflowVersion::getVersionNo)
                        .last("LIMIT 1"))
                .stream()
                .map(CheckinWorkflowVersion::getVersionNo)
                .findFirst()
                .orElse(0);
        return current;
    }

    private void bumpSite(CheckinSite site, Integer expectedVersion, long actorId) {
        LocalDateTime now = dbNow();
        if (sites.update(
                        null,
                        com.baomidou.mybatisplus.core.toolkit.Wrappers.<CheckinSite>lambdaUpdate()
                                .eq(CheckinSite::getId, site.getId())
                                .eq(CheckinSite::getVersion, expectedVersion)
                                .isNull(CheckinSite::getArchivedAt)
                                .set(CheckinSite::getVersion, expectedVersion + 1)
                                .set(CheckinSite::getUpdateBy, actorId)
                                .set(CheckinSite::getUpdateTime, now))
                != 1) {
            throw BusinessException.of("Site version conflict");
        }
    }

    private void audit(
            long actorId,
            long workflowId,
            String action,
            Integer oldVersion,
            Integer newVersion,
            Map<String, Object> summary) {
        JobAuditEvent event = new JobAuditEvent();
        event.setEventId(java.util.UUID.randomUUID().toString());
        event.setActorType("ADMIN");
        event.setActorId(Long.toString(actorId));
        event.setNamespace(CheckinPlugin.ID);
        event.setTargetType("WORKFLOW");
        event.setTargetRef(Long.toString(workflowId));
        event.setAction(action);
        event.setOldVersion(oldVersion == null ? null : oldVersion.longValue());
        event.setNewVersion(newVersion == null ? null : newVersion.longValue());
        event.setChangeSummaryJson(json.writeValueAsString(summary));
        event.setCreateBy(actorId);
        event.setUpdateBy(actorId);
        if (audits.insert(event) != 1 || event.getId() == null) {
            throw new IllegalStateException("Workflow audit insert failed");
        }
    }

    private LocalDateTime dbNow() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private void version(CheckinSite site, Integer expected) {
        if (!Objects.equals(site.getVersion(), expected)) throw BusinessException.of("Site version conflict");
    }

    private void enabled() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) throw BusinessException.of("Check-in plugin is disabled");
    }

    private static void positive(long value) {
        if (value <= 0) throw new IllegalArgumentException("ID must be positive");
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Missing SHA-256 support", ex);
        }
    }
}
