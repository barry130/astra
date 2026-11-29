package com.astral.checkin;

import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.schedule.JobScheduleService;
import com.astral.job.schedule.MisfirePolicy;
import com.astral.job.schedule.TriggerType;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Site default job template: structured view/save plus a bounded batch preview/apply pipeline that copies
 * whitelisted scheduling fields into account-owned job definitions. Template fields are limited to
 * priority/maxParallel/concurrencyPolicy/policy/trigger scheduling; parameters, ownership, handler and secret
 * material are never accepted. Apply validates every frozen version under a fixed lock order
 * (graph, calendars, definitions, triggers, site, accounts) and rolls the whole batch back with an explicit
 * conflict list instead of writing a partial batch.
 */
@Service
public class CheckinJobTemplateService {
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

    private static final TypeReference<List<Map<String, Object>>> TRIGGER_LIST = new TypeReference<>() {};

    private static final int MAX_TARGETS = 100;
    private static final String COMMAND_KIND = "CHECKIN_APPLY_JOB_TEMPLATE";
    private static final Set<String> TEMPLATE_KEYS =
            Set.of("expectedSiteVersion", "priority", "maxParallel", "concurrencyPolicy", "policy", "triggers");
    private static final Set<String> CONCURRENCY_POLICIES = Set.of("SERIAL", "PARALLEL", "REPLACE", "SKIP_IF_RUNNING");
    private static final List<String> TRIGGER_COMPARE_FIELDS = List.of(
            "name",
            "type",
            "status",
            "timezone",
            "expression",
            "intervalSeconds",
            "anchorAt",
            "fireAt",
            "windowStart",
            "windowEnd",
            "upstreamDefinitionId",
            "calendarId",
            "misfirePolicy",
            "misfireGraceSeconds",
            "catchUpLimit",
            "catchUpAgeSeconds",
            "jitterSeconds");
    private static final Set<String> TEMPLATE_TRIGGER_FIELDS = Set.of(
            "name",
            "type",
            "status",
            "timezone",
            "expression",
            "intervalSeconds",
            "anchorAt",
            "windowStart",
            "windowEnd",
            "fireAt",
            "upstreamDefinitionId",
            "onOutcome",
            "calendarId",
            "startAt",
            "endAt",
            "misfirePolicy",
            "misfireGraceSeconds",
            "catchUpLimit",
            "catchUpAgeSeconds",
            "jitterSeconds");

    private final CheckinSiteMapper sites;
    private final CheckinAccountMapper accounts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JobDefinitionService definitions;
    private final JobScheduleService schedules;
    private final JobCommandReceiptMapper receipts;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JsonMapper json;

    public CheckinJobTemplateService(
            CheckinSiteMapper sites,
            CheckinAccountMapper accounts,
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            JobDefinitionService definitions,
            JobScheduleService schedules,
            JobCommandReceiptMapper receipts,
            JobAuditService audit,
            JobSettingsService settings,
            JsonMapper json) {
        this.sites = sites;
        this.accounts = accounts;
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(manager);
        this.definitions = definitions;
        this.schedules = schedules;
        this.receipts = receipts;
        this.audit = audit;
        this.settings = settings;
        this.json = json;
    }

    /** Structured template view; null scalars mean "not set by the template" and an empty trigger list clears none. */
    public record JobTemplateView(
            long siteId,
            int siteVersion,
            Integer priority,
            Integer maxParallel,
            String concurrencyPolicy,
            Map<String, Object> policy,
            List<Map<String, Object>> triggers) {}

    /** KEEP means the stored template trigger is semantically identical to the live row; apply skips it. */
    public record TriggerChange(String action, String triggerId, Integer expectedVersion, Map<String, Object> input) {}

    public record TargetPreview(
            String accountId,
            String definitionId,
            int expectedVersion,
            Map<String, Object> before,
            Map<String, Object> after,
            List<TriggerChange> triggerChanges,
            boolean changed) {}

    public record ApplyPreview(int siteVersion, JobTemplateView template, List<TargetPreview> targets) {}

    public record TriggerVersion(String triggerId, int expectedVersion) {}

    public record ApplyTarget(
            String accountId, String definitionId, int expectedVersion, List<TriggerVersion> triggers) {}

    public record AppliedTarget(String accountId, String definitionId, int newVersion, int appliedTriggers) {}

    public record ApplyResult(String requestId, boolean duplicate, int siteVersion, List<AppliedTarget> applied) {}

    /** Batch refusal carrying the exact frozen-version conflicts that rolled the whole batch back. */
    public static final class ApplyConflictException extends RuntimeException {
        private final List<Map<String, Object>> conflicts;

        public ApplyConflictException(List<Map<String, Object>> conflicts) {
            super("Some accounts changed since the preview; refresh and retry");
            this.conflicts = List.copyOf(conflicts);
        }

        public List<Map<String, Object>> conflicts() {
            return conflicts;
        }
    }

    /** One site summary definition/trigger is the configuration source; site defaults remain account-job templates. */
    public record DailySummaryConfig(
            long siteId,
            int siteVersion,
            String definitionId,
            Integer definitionVersion,
            String definitionStatus,
            String triggerId,
            Integer triggerVersion,
            String triggerStatus,
            String timezone,
            String localTime,
            String nextFireAt) {}

    public DailySummaryConfig dailySummary(long siteId) {
        positive(siteId);
        CheckinSite site = requireSite(siteId);
        var rows = jdbc.queryForList(
                "SELECT id FROM job_definition WHERE owner_namespace=? AND job_code=?",
                CheckinDailySummaryOwnerPolicy.NAMESPACE,
                CheckinDailySummaryOwnerPolicy.code(siteId));
        if (rows.isEmpty())
            return new DailySummaryConfig(
                    siteId,
                    site.getVersion(),
                    null,
                    null,
                    "NOT_CONFIGURED",
                    null,
                    null,
                    null,
                    site.getBusinessTimezone(),
                    java.time.LocalTime.parse(site.getDayResetAt())
                            .plusMinutes(30)
                            .toString(),
                    null);
        long definition = ((Number) rows.getFirst().get("id")).longValue();
        definitions.get(definition); // Shared public owner authorization applies outside the HTTP controller too.
        return dailySummaryView(site, definition);
    }

    /** Complete versioned configuration, reusing the registered host definition and schedule services. */
    public DailySummaryConfig saveDailySummary(long actorId, long siteId, Map<String, Object> input) {
        positive(actorId);
        positive(siteId);
        if (input == null
                || !Set.of(
                                "expectedSiteVersion",
                                "expectedDefinitionVersion",
                                "expectedTriggerVersion",
                                "enabled",
                                "localTime")
                        .containsAll(input.keySet())
                || !input.containsKey("expectedSiteVersion")
                || !(input.get("enabled") instanceof Boolean))
            throw new IllegalArgumentException("Version and enabled are required for daily summary");
        int expectedSite = requireVersion(input.get("expectedSiteVersion"));
        java.time.LocalTime at = input.get("localTime") == null
                ? null
                : java.time.LocalTime.parse(input.get("localTime").toString());
        if (at != null && at.getNano() != 0) throw new IllegalArgumentException("Summary time precision is one second");
        return transactions.execute(status -> {
            definitions.lockOwnedConfigurationGraph(CheckinDailySummaryOwnerPolicy.NAMESPACE, 0);
            var previous = jdbc.queryForList(
                    "SELECT id FROM job_definition WHERE owner_namespace=? AND job_code=?",
                    CheckinDailySummaryOwnerPolicy.NAMESPACE,
                    CheckinDailySummaryOwnerPolicy.code(siteId));
            com.astral.dao.entity.JobDefinition definition;
            if (previous.isEmpty()) {
                if (input.get("expectedDefinitionVersion") != null || input.get("expectedTriggerVersion") != null)
                    throw BusinessException.of("Summary version conflict");
                definition = definitions.createOwnedDraft(
                        CheckinDailySummaryOwnerPolicy.NAMESPACE,
                        CheckinDailySummaryOwnerPolicy.code(siteId),
                        "Daily summary: " + siteId,
                        CheckinDailySummaryHandler.TYPE,
                        Map.of("siteId", Long.toString(siteId)),
                        actorId);
            } else {
                long id = ((Number) previous.getFirst().get("id")).longValue();
                definition = definitions.lockOwnedLifecycle(id, "EDIT");
                if (input.get("expectedDefinitionVersion") == null
                        || definition.getVersion() != requireVersion(input.get("expectedDefinitionVersion")))
                    throw BusinessException.of("Summary version conflict");
                if ("ARCHIVED".equals(definition.getStatus()))
                    throw BusinessException.of("Archived summaries cannot be edited");
            }
            CheckinSite site = lockedSite(siteId);
            requireSiteVersion(site.getVersion(), expectedSite);
            if (site.getArchivedAt() != null) throw BusinessException.of("Archived sites cannot configure summaries");
            List<Map<String, Object>> existing = schedules.listTriggers(definition.getId());
            if (existing.size() > 1
                    || !existing.isEmpty() && existing.getFirst().get("calendarId") != null)
                throw BusinessException.of("Summary trigger configuration requires repair");
            boolean enabled = (Boolean) input.get("enabled");
            java.time.LocalTime effective =
                    at == null ? java.time.LocalTime.parse(site.getDayResetAt()).plusMinutes(30) : at;
            Map<String, Object> trigger = new LinkedHashMap<>();
            trigger.put("name", "Daily summary");
            trigger.put("type", "CRON");
            trigger.put("status", enabled ? "ACTIVE" : "PAUSED");
            trigger.put("timezone", site.getBusinessTimezone());
            trigger.put(
                    "expression",
                    effective.getSecond() + " " + effective.getMinute() + " " + effective.getHour() + " * * *");
            trigger.put("misfirePolicy", "FIRE_ONCE");
            trigger.put("misfireGraceSeconds", 86400);
            Long triggerId = null;
            if (existing.isEmpty()) {
                if (input.get("expectedTriggerVersion") != null)
                    throw BusinessException.of("Summary trigger version conflict");
                trigger.put("expectedDefinitionVersion", definition.getVersion());
            } else {
                var row = existing.getFirst();
                triggerId = Long.parseLong(row.get("id").toString());
                if (input.get("expectedTriggerVersion") == null
                        || ((Number) row.get("version")).intValue()
                                != requireVersion(input.get("expectedTriggerVersion")))
                    throw BusinessException.of("Summary trigger version conflict");
                trigger.put("expectedVersion", row.get("version"));
            }
            schedules.saveTrigger(definition.getId(), triggerId, trigger, actorId);
            if (enabled && !"ACTIVE".equals(definition.getStatus()))
                definitions.transitionOwned(definition.getId(), definition.getVersion(), "ENABLE", actorId);
            else if (!enabled && "ACTIVE".equals(definition.getStatus()))
                definitions.transitionOwned(definition.getId(), definition.getVersion(), "PAUSE", actorId);
            return dailySummaryView(site, definition.getId());
        });
    }

    private DailySummaryConfig dailySummaryView(CheckinSite site, long id) {
        var definition = jdbc.queryForMap("SELECT id,version,status FROM job_definition WHERE id=?", id);
        var triggers = jdbc.queryForList(
                "SELECT id,version,status,timezone,expression,next_fire_at FROM job_trigger WHERE definition_id=? ORDER BY id",
                id);
        if (triggers.isEmpty())
            return new DailySummaryConfig(
                    site.getId(),
                    site.getVersion(),
                    Long.toString(id),
                    ((Number) definition.get("version")).intValue(),
                    definition.get("status").toString(),
                    null,
                    null,
                    null,
                    site.getBusinessTimezone(),
                    null,
                    null);
        var trigger = triggers.getFirst();
        String[] cron = trigger.get("expression").toString().split(" ");
        String time = java.time.LocalTime.of(
                        Integer.parseInt(cron[2]), Integer.parseInt(cron[1]), Integer.parseInt(cron[0]))
                .toString();
        return new DailySummaryConfig(
                site.getId(),
                site.getVersion(),
                Long.toString(id),
                ((Number) definition.get("version")).intValue(),
                definition.get("status").toString(),
                trigger.get("id").toString(),
                ((Number) trigger.get("version")).intValue(),
                trigger.get("status").toString(),
                trigger.get("timezone").toString(),
                time,
                summaryUtc(trigger.get("next_fire_at")));
    }

    private static String summaryUtc(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp timestamp)
            return timestamp
                    .toLocalDateTime()
                    .toInstant(java.time.ZoneOffset.UTC)
                    .toString();
        if (value instanceof java.time.LocalDateTime local)
            return local.toInstant(java.time.ZoneOffset.UTC).toString();
        if (value instanceof java.time.Instant instant) return instant.toString();
        throw new IllegalStateException("Unexpected database UTC timestamp type");
    }

    public JobTemplateView view(long siteId) {
        positive(siteId);
        CheckinSite site = requireSite(siteId);
        return view(site, template(site));
    }

    /** Complete PUT: every whitelisted key must be present; null scalars clear the override, an empty list clears triggers. */
    public JobTemplateView save(long actorId, long siteId, Map<String, Object> input) {
        positive(actorId);
        positive(siteId);
        if (input == null || !TEMPLATE_KEYS.equals(input.keySet()))
            throw new IllegalArgumentException("Template fields are required: " + TEMPLATE_KEYS);
        int expectedSiteVersion = requireVersion(input.get("expectedSiteVersion"));
        Integer priority = optionalRange(input.get("priority"), "priority", 0, 9);
        Integer maxParallel = optionalRange(input.get("maxParallel"), "maxParallel", 1, 1024);
        String concurrencyPolicy = optionalConcurrency(input.get("concurrencyPolicy"));
        final Map<String, Object> policy = templatePolicy(input.get("policy"));
        return transactions.execute(tx -> {
            CheckinSite site = lockedSite(siteId);
            if (site.getArchivedAt() != null) throw BusinessException.of("Archived check-in sites cannot be edited");
            requireSiteVersion(site.getVersion(), expectedSiteVersion);
            List<Map<String, Object>> triggers =
                    normalizeTemplateTriggers(input.get("triggers"), site.getBusinessTimezone());
            requireTriggerParents(triggers);
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("priority", priority);
            stored.put("maxParallel", maxParallel);
            stored.put("concurrencyPolicy", concurrencyPolicy);
            stored.put("policy", policy);
            stored.put("triggers", triggers);
            String payload = json.writeValueAsString(stored);
            int changed = jdbc.update(
                    "UPDATE checkin_site SET default_job_template_json=?, version=version+1, update_by=?,"
                            + " update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=? AND version=?"
                            + " AND archived_at IS NULL",
                    payload,
                    actorId,
                    siteId,
                    expectedSiteVersion);
            if (changed != 1) throw BusinessException.of("Check-in version conflict");
            site.setDefaultJobTemplateJson(payload);
            site.setVersion(site.getVersion() + 1);
            audit.append(
                    actorId,
                    CheckinPlugin.ID,
                    "SITE",
                    Long.toString(siteId),
                    "SITE_JOB_TEMPLATE_SAVED",
                    (long) expectedSiteVersion,
                    (long) site.getVersion(),
                    null,
                    Map.of("changedFields", List.of("defaultJobTemplate")),
                    auditDays());
            return view(site, stored);
        });
    }

    /** Read-only diff of what apply would change; every version the apply command must freeze is included. */
    public ApplyPreview preview(long actorId, long siteId, Map<String, Object> input) {
        positive(actorId);
        positive(siteId);
        if (input == null || !Set.of("accountIds").equals(input.keySet()))
            throw new IllegalArgumentException("accountIds is required");
        List<Long> accountIds = parseAccountIds(input.get("accountIds"));
        CheckinSite site = requireSite(siteId);
        if (site.getDefaultJobTemplateJson() == null
                || site.getDefaultJobTemplateJson().isBlank())
            throw new IllegalArgumentException("Configure the site job template first");
        Map<String, Object> template = template(site);
        List<Map<String, Object>> templateTriggers = triggerList(template.get("triggers"));
        List<TargetPreview> targets = new ArrayList<>();
        for (Long accountId : accountIds) {
            CheckinAccount account = accounts.selectById(accountId);
            if (account == null || account.getArchivedAt() != null || !Objects.equals(account.getSiteId(), siteId))
                throw new IllegalArgumentException("Account does not belong to the site: " + accountId);
            if (account.getJobDefinitionId() == null)
                throw new IllegalArgumentException("Account has no job definition: " + accountId);
            long definitionId = account.getJobDefinitionId();
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT owner_namespace,priority,max_parallel,concurrency_policy,policy_json,version"
                            + " FROM job_definition WHERE id=?",
                    definitionId);
            if (rows.isEmpty() || !CheckinPlugin.ID.equals(rows.getFirst().get("owner_namespace")))
                throw new IllegalArgumentException("Account task is not owned by check-in: " + accountId);
            Map<String, Object> row = rows.getFirst();
            List<Map<String, Object>> allTriggers = schedules.listTriggers(definitionId);
            List<Map<String, Object>> current = activeTriggers(allTriggers);
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("priority", row.get("priority"));
            before.put("maxParallel", row.get("max_parallel"));
            before.put("concurrencyPolicy", row.get("concurrency_policy"));
            before.put(
                    "policy",
                    row.get("policy_json") == null ? null : json.readValue((String) row.get("policy_json"), OBJECT));
            before.put("triggers", allTriggers);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("priority", template.get("priority") == null ? before.get("priority") : template.get("priority"));
            after.put(
                    "maxParallel",
                    template.get("maxParallel") == null ? before.get("maxParallel") : template.get("maxParallel"));
            after.put(
                    "concurrencyPolicy",
                    template.get("concurrencyPolicy") == null
                            ? before.get("concurrencyPolicy")
                            : template.get("concurrencyPolicy"));
            after.put("policy", template.get("policy") == null ? before.get("policy") : template.get("policy"));
            after.put("triggers", templateTriggers);
            List<TriggerChange> changes = triggerChanges(current, templateTriggers);
            boolean changed = changes.stream().anyMatch(change -> !"KEEP".equals(change.action()));
            for (String field : List.of("priority", "maxParallel", "concurrencyPolicy", "policy"))
                changed = changed || !Objects.equals(before.get(field), after.get(field));
            targets.add(new TargetPreview(
                    Long.toString(accountId),
                    Long.toString(definitionId),
                    ((Number) row.get("version")).intValue(),
                    before,
                    after,
                    changes,
                    changed));
        }
        return new ApplyPreview(site.getVersion(), view(site, template), List.copyOf(targets));
    }

    /**
     * Applies the template to every frozen target inside one transaction. Lock order is fixed:
     * graph, template-hint parents (calendars, definitions), triggers, site, accounts; the hint is re-checked
     * against the locked site row. Any frozen-version drift accumulates into
     * {@link ApplyConflictException} and rolls the whole batch back before any write. A repeated requestId
     * replays the stored result (dedup semantics mirror the circuit-reset command pattern).
     */
    public ApplyResult apply(long actorId, long siteId, Map<String, Object> input) {
        positive(actorId);
        positive(siteId);
        if (input == null
                || !Set.of("expectedSiteVersion", "targets", "reason", "requestId")
                        .equals(input.keySet()))
            throw new IllegalArgumentException("Apply requires expectedSiteVersion, targets, reason and requestId");
        int expectedSiteVersion = requireVersion(input.get("expectedSiteVersion"));
        String requestId = requireText(input.get("requestId"), 128, "requestId");
        String reason = requireText(input.get("reason"), 1000, "reason");
        List<ApplyTarget> targets = parseTargets(input.get("targets"));
        String hash = applyHash(siteId, expectedSiteVersion, targets, actorId);
        return transactions.execute(tx -> {
            schedules.graphLock(CheckinPlugin.ID, true);
            CheckinSite hintSite = requireSite(siteId);
            String templatePayload = hintSite.getDefaultJobTemplateJson();
            lockParents(targets, template(hintSite));
            for (long definitionId : targetDefinitionIds(targets))
                jdbc.queryForList(
                        "SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id FOR UPDATE",
                        Long.class,
                        definitionId);
            CheckinSite site = lockedSite(siteId);
            for (long accountId : targetAccountIds(targets))
                jdbc.queryForList("SELECT id FROM checkin_account WHERE id=? FOR UPDATE", Long.class, accountId);
            List<JobCommandReceipt> prior = jdbc.query(
                    "SELECT * FROM job_command_receipt WHERE namespace=? AND command_kind=? AND target_ref=?"
                            + " AND request_id=? FOR UPDATE",
                    BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                    CheckinPlugin.ID,
                    COMMAND_KIND,
                    Long.toString(siteId),
                    requestId);
            if (!prior.isEmpty()) {
                JobCommandReceipt receipt = prior.getFirst();
                if (!Objects.equals(receipt.getActorId(), actorId) || !hash.equals(receipt.getRequestHash()))
                    throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
                Map<String, Object> stored = json.readValue(receipt.getResultJson(), OBJECT);
                LocalDateTime now = now();
                if ("TOMBSTONE".equals(receipt.getState())
                        || stored.isEmpty()
                        || receipt.getExpiresAt() != null && !now.isBefore(receipt.getExpiresAt()))
                    throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
                return result(stored, true);
            }
            requireSiteVersion(site.getVersion(), expectedSiteVersion);
            if (site.getArchivedAt() != null) throw BusinessException.of("Archived check-in sites cannot be edited");
            if (templatePayload == null || templatePayload.isBlank())
                throw new IllegalArgumentException("Configure the site job template first");
            if (!Objects.equals(templatePayload, site.getDefaultJobTemplateJson()))
                throw new ApplyConflictException(List.of(
                        Map.of("accountId", "site", "field", "template", "expected", "stable", "actual", "changed")));
            Map<String, Object> template = template(site);
            List<Map<String, Object>> templateTriggers = triggerList(template.get("triggers"));
            List<Map<String, Object>> conflicts = new ArrayList<>();
            Map<Long, Map<String, Object>> definitionRows = new LinkedHashMap<>();
            Map<Long, Map<String, Object>> currentPolicies = new LinkedHashMap<>();
            Map<Long, List<Map<String, Object>>> activeTriggersByDefinition = new LinkedHashMap<>();
            for (ApplyTarget target : targets) {
                long definitionId = Long.parseLong(target.definitionId());
                CheckinAccount account = currentAccount(Long.parseLong(target.accountId()));
                if (account == null
                        || account.getArchivedAt() != null
                        || !Objects.equals(account.getSiteId(), siteId)) {
                    conflicts.add(Map.of(
                            "accountId",
                            target.accountId(),
                            "field",
                            "account",
                            "expected",
                            "site:" + siteId,
                            "actual",
                            "missing-or-foreign"));
                    continue;
                }
                if (!Objects.equals(account.getJobDefinitionId(), definitionId)) {
                    conflicts.add(Map.of(
                            "accountId",
                            target.accountId(),
                            "field",
                            "definitionId",
                            "expected",
                            target.definitionId(),
                            "actual",
                            account.getJobDefinitionId() == null
                                    ? "none"
                                    : Long.toString(account.getJobDefinitionId())));
                    continue;
                }
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT owner_namespace,priority,max_parallel,concurrency_policy,policy_json,version,status"
                                + " FROM job_definition WHERE id=?",
                        definitionId);
                if (rows.isEmpty() || !CheckinPlugin.ID.equals(rows.getFirst().get("owner_namespace"))) {
                    conflicts.add(Map.of(
                            "accountId",
                            target.accountId(),
                            "field",
                            "definition",
                            "expected",
                            target.definitionId(),
                            "actual",
                            "missing-or-foreign"));
                    continue;
                }
                Map<String, Object> row = rows.getFirst();
                if ("ARCHIVED".equals(row.get("status"))) {
                    conflicts.add(Map.of(
                            "accountId", target.accountId(),
                            "field", "definitionStatus",
                            "expected", "ACTIVE",
                            "actual", "ARCHIVED"));
                    continue;
                }
                int version = ((Number) row.get("version")).intValue();
                if (version != target.expectedVersion()) {
                    conflicts.add(Map.of(
                            "accountId",
                            target.accountId(),
                            "field",
                            "definitionVersion",
                            "expected",
                            target.expectedVersion(),
                            "actual",
                            version));
                    continue;
                }
                List<Map<String, Object>> current = schedules.listTriggers(definitionId);
                List<Map<String, Object>> active = activeTriggers(current);
                if (!triggerSetMatches(current, target.triggers()))
                    conflicts.add(Map.of(
                            "accountId", target.accountId(),
                            "field", "triggerSet",
                            "expected", target.triggers().size(),
                            "actual", current.size()));
                definitionRows.put(definitionId, row);
                currentPolicies.put(
                        definitionId,
                        row.get("policy_json") == null
                                ? null
                                : json.readValue((String) row.get("policy_json"), OBJECT));
                activeTriggersByDefinition.put(definitionId, active);
            }
            if (!conflicts.isEmpty()) throw new ApplyConflictException(conflicts);
            for (long definitionId : new TreeSet<>(targetDefinitionIds(targets)))
                definitions.lockOwned(definitionId, "EDIT");
            List<AppliedTarget> applied = new ArrayList<>();
            for (ApplyTarget target : targets) {
                long definitionId = Long.parseLong(target.definitionId());
                Map<String, Object> row = definitionRows.get(definitionId);
                List<Map<String, Object>> current = activeTriggersByDefinition.get(definitionId);
                List<TriggerChange> changes = triggerChanges(current, templateTriggers);
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put("expectedVersion", target.expectedVersion());
                if (template.get("priority") != null && !Objects.equals(template.get("priority"), row.get("priority")))
                    patch.put("priority", template.get("priority"));
                if (template.get("maxParallel") != null
                        && !Objects.equals(template.get("maxParallel"), row.get("max_parallel")))
                    patch.put("maxParallel", template.get("maxParallel"));
                if (template.get("concurrencyPolicy") != null
                        && !Objects.equals(template.get("concurrencyPolicy"), row.get("concurrency_policy")))
                    patch.put("concurrencyPolicy", template.get("concurrencyPolicy"));
                if (template.get("policy") != null
                        && !Objects.equals(template.get("policy"), currentPolicies.get(definitionId)))
                    patch.put("policy", template.get("policy"));
                boolean scalarsChanged = patch.size() > 1;
                boolean triggersChanged = changes.stream().anyMatch(change -> !"KEEP".equals(change.action()));
                if (!scalarsChanged && !triggersChanged) {
                    applied.add(
                            new AppliedTarget(target.accountId(), target.definitionId(), target.expectedVersion(), 0));
                    continue;
                }
                int newVersion = target.expectedVersion();
                if (scalarsChanged) {
                    definitions.save(definitionId, patch, false, actorId);
                    newVersion = jdbc.queryForObject(
                            "SELECT version FROM job_definition WHERE id=?", Integer.class, definitionId);
                }
                Set<String> names = new LinkedHashSet<>();
                int appliedTriggers = 0;
                for (Map<String, Object> triggerInput : templateTriggers) {
                    names.add((String) triggerInput.get("name"));
                    Map<String, Object> existing = byName(current, triggerInput);
                    if (existing != null && triggerEquals(existing, triggerInput)) continue;
                    Map<String, Object> save = new LinkedHashMap<>(triggerInput);
                    if (existing != null && usesExistingAnchor(existing, triggerInput)) {
                        save.put("anchorAt", existing.get("anchorAt"));
                    }
                    if (existing == null) {
                        save.put("expectedDefinitionVersion", newVersion);
                        schedules.saveTrigger(definitionId, null, save, actorId);
                    } else {
                        save.put("expectedVersion", ((Number) existing.get("version")).intValue());
                        schedules.saveTrigger(definitionId, Long.parseLong((String) existing.get("id")), save, actorId);
                    }
                    appliedTriggers++;
                }
                for (Map<String, Object> trigger : current) {
                    if (!names.contains(trigger.get("name"))) {
                        schedules.transitionTrigger(
                                Long.parseLong((String) trigger.get("id")),
                                ((Number) trigger.get("version")).intValue(),
                                "ARCHIVE",
                                actorId);
                        appliedTriggers++;
                    }
                }
                applied.add(new AppliedTarget(target.accountId(), target.definitionId(), newVersion, appliedTriggers));
            }
            audit.append(
                    actorId,
                    CheckinPlugin.ID,
                    "SITE",
                    Long.toString(siteId),
                    "SITE_JOB_TEMPLATE_APPLIED",
                    (long) expectedSiteVersion,
                    (long) expectedSiteVersion,
                    requestId,
                    Map.of("reason", reason),
                    auditDays());
            Map<String, Object> response = Map.of(
                    "requestId", requestId, "duplicate", false, "siteVersion", site.getVersion(), "applied", applied);
            JobCommandReceipt receipt = new JobCommandReceipt();
            receipt.setNamespace(CheckinPlugin.ID);
            receipt.setCommandKind(COMMAND_KIND);
            receipt.setTargetRef(Long.toString(siteId));
            receipt.setRequestId(requestId);
            receipt.setRequestHash(hash);
            receipt.setActorId(actorId);
            receipt.setState("DONE");
            receipt.setResultJson(json.writeValueAsString(response));
            int days = dedupDays();
            receipt.setExpiresAt(days == 0 ? null : now().plusDays(days));
            receipt.setCreateBy(actorId);
            receipt.setUpdateBy(actorId);
            receipts.insert(receipt);
            return new ApplyResult(requestId, false, site.getVersion(), List.copyOf(applied));
        });
    }

    private List<TriggerChange> triggerChanges(
            List<Map<String, Object>> current, List<Map<String, Object>> templateTriggers) {
        Set<String> names = new LinkedHashSet<>();
        for (Map<String, Object> trigger : templateTriggers) names.add((String) trigger.get("name"));
        List<TriggerChange> changes = new ArrayList<>();
        for (Map<String, Object> input : templateTriggers) {
            Map<String, Object> existing = byName(current, input);
            if (existing == null) changes.add(new TriggerChange("CREATE", null, null, input));
            else if (triggerEquals(existing, input))
                changes.add(new TriggerChange(
                        "KEEP", (String) existing.get("id"), ((Number) existing.get("version")).intValue(), null));
            else
                changes.add(new TriggerChange(
                        "REPLACE", (String) existing.get("id"), ((Number) existing.get("version")).intValue(), input));
        }
        for (Map<String, Object> trigger : current) {
            if (!names.contains(trigger.get("name")))
                changes.add(new TriggerChange(
                        "REMOVE", (String) trigger.get("id"), ((Number) trigger.get("version")).intValue(), null));
        }
        return changes;
    }

    /** The stored template is fully normalized at save time, so equality against the live view is direct. */
    private static boolean triggerEquals(Map<String, Object> view, Map<String, Object> input) {
        for (String field : TRIGGER_COMPARE_FIELDS) {
            if ("anchorAt".equals(field) && usesExistingAnchor(view, input)) continue;
            if (Objects.equals(view.get(field), input.get(field))) continue;
            if (("anchorAt".equals(field) || "fireAt".equals(field)) && timeEquals(view.get(field), input.get(field)))
                continue;
            return false;
        }
        return timeEquals(view.get("startAt"), input.get("startAt"))
                && timeEquals(view.get("endAt"), input.get("endAt"));
    }

    private static boolean usesExistingAnchor(Map<String, Object> view, Map<String, Object> input) {
        return "FIXED_RATE".equals(input.get("type"))
                && "FIXED_RATE".equals(view.get("type"))
                && input.get("anchorAt") == null
                && view.get("anchorAt") != null;
    }

    /**
     * Archived rows are frozen history, never update targets: KEEP/REPLACE/REMOVE semantics operate on the
     * active set, while the frozen version CAS still covers every row including archived ones.
     */
    private static List<Map<String, Object>> activeTriggers(List<Map<String, Object>> current) {
        List<Map<String, Object>> active = new ArrayList<>();
        for (Map<String, Object> trigger : current) if (!"ARCHIVED".equals(trigger.get("status"))) active.add(trigger);
        return active;
    }

    private static boolean timeEquals(Object left, Object right) {
        if (left == null && right == null) return true;
        if (left == null || right == null) return false;
        try {
            return canonicalTime(left).equals(canonicalTime(right));
        } catch (RuntimeException mismatch) {
            return false;
        }
    }

    /** Times cross formats (template JSON strings, view strings, sql timestamps); compare on a canonical value. */
    private static LocalDateTime canonicalTime(Object value) {
        if (value instanceof LocalDateTime local) return local;
        if (value instanceof OffsetDateTime offset) return LocalDateTime.ofInstant(offset.toInstant(), ZoneOffset.UTC);
        if (value instanceof java.sql.Timestamp stamp) return stamp.toLocalDateTime();
        String text = value.toString();
        try {
            return LocalDateTime.ofInstant(OffsetDateTime.parse(text).toInstant(), ZoneOffset.UTC);
        } catch (DateTimeException ignored) {
            // fall through to the next accepted shape
        }
        try {
            return LocalDateTime.parse(text);
        } catch (DateTimeException ignored) {
            // fall through to the next accepted shape
        }
        try {
            return LocalDateTime.ofInstant(Instant.parse(text), ZoneId.of("UTC"));
        } catch (DateTimeException ignored) {
            // fall through to the next accepted shape
        }
        try {
            return LocalDateTime.parse(text.replace(' ', 'T'));
        } catch (DateTimeException ignored) {
            // unrecognized shapes compare as different
        }
        throw new IllegalArgumentException("Unrecognized time value: " + value);
    }

    private static Map<String, Object> byName(List<Map<String, Object>> current, Map<String, Object> template) {
        for (Map<String, Object> trigger : current)
            if (Objects.equals(trigger.get("name"), template.get("name"))) return trigger;
        return null;
    }

    private static boolean triggerSetMatches(List<Map<String, Object>> current, List<TriggerVersion> frozen) {
        if (current.size() != frozen.size()) return false;
        Map<String, Integer> expected = new LinkedHashMap<>();
        for (TriggerVersion version : frozen)
            if (expected.put(version.triggerId(), version.expectedVersion()) != null) return false;
        for (Map<String, Object> trigger : current) {
            Integer version = expected.remove(trigger.get("id"));
            if (version == null || version != ((Number) trigger.get("version")).intValue()) return false;
        }
        return expected.isEmpty();
    }

    /**
     * Pre-locks every parent the batch can touch: template-hint and current-trigger calendars first, then the
     * union of target and upstream definitions, all in ascending id order.
     */
    private void lockParents(List<ApplyTarget> targets, Map<String, Object> templateHint) {
        Set<Long> calendars = new TreeSet<>();
        Set<Long> upstreams = new TreeSet<>();
        for (Map<String, Object> trigger : triggerList(templateHint.get("triggers")))
            collectParent(trigger, calendars, upstreams);
        for (ApplyTarget target : targets)
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT calendar_id,upstream_definition_id FROM job_trigger WHERE definition_id=?",
                    Long.parseLong(target.definitionId()))) collectParentRow(row, calendars, upstreams);
        for (long calendarId : calendars) schedules.calendarLock(calendarId, false);
        Set<Long> definitionIds = new TreeSet<>(upstreams);
        definitionIds.addAll(targetDefinitionIds(targets));
        for (long definitionId : definitionIds)
            jdbc.queryForList("SELECT id FROM job_definition WHERE id=? FOR UPDATE", Long.class, definitionId);
    }

    private static void collectParent(Map<String, Object> trigger, Set<Long> calendars, Set<Long> upstreams) {
        if (trigger.get("calendarId") instanceof String calendar && !calendar.isBlank())
            calendars.add(Long.parseLong(calendar));
        if (trigger.get("upstreamDefinitionId") instanceof String upstream && !upstream.isBlank())
            upstreams.add(Long.parseLong(upstream));
    }

    /** Raw column names from the trigger table; no owner-authorized view may precede conflict collection. */
    private static void collectParentRow(Map<String, Object> row, Set<Long> calendars, Set<Long> upstreams) {
        if (row.get("calendar_id") instanceof Number calendar && calendar.longValue() > 0)
            calendars.add(calendar.longValue());
        if (row.get("upstream_definition_id") instanceof Number upstream && upstream.longValue() > 0)
            upstreams.add(upstream.longValue());
    }

    private static List<Long> parseAccountIds(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > MAX_TARGETS)
            throw new IllegalArgumentException("accountIds is required");
        Set<Long> ids = new LinkedHashSet<>();
        for (Object item : list) ids.add(requireId(text(item, "accountId"), "accountId"));
        if (ids.size() != list.size()) throw new IllegalArgumentException("accountIds must be unique");
        return new ArrayList<>(ids);
    }

    private static List<ApplyTarget> parseTargets(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > MAX_TARGETS)
            throw new IllegalArgumentException("targets must contain 1.." + MAX_TARGETS + " accounts");
        List<ApplyTarget> targets = new ArrayList<>();
        Set<String> accountIds = new LinkedHashSet<>();
        Set<String> definitionIds = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof Map)) throw new IllegalArgumentException("Target object required");
            Map<String, Object> target = JobPolicyRules.object(item);
            if (!Set.of("accountId", "definitionId", "expectedVersion", "triggers")
                    .equals(target.keySet())) throw new IllegalArgumentException("Target fields are required");
            String accountId = Long.toString(requireId(text(target.get("accountId"), "accountId"), "accountId"));
            String definitionId =
                    Long.toString(requireId(text(target.get("definitionId"), "definitionId"), "definitionId"));
            if (!(target.get("expectedVersion") instanceof Number number) || exact(number) < 1)
                throw new IllegalArgumentException("expectedVersion is required");
            int expectedVersion = exact(number);
            if (!(target.get("triggers") instanceof List<?> rows))
                throw new IllegalArgumentException("triggers is required");
            List<TriggerVersion> triggers = new ArrayList<>();
            Set<String> triggerIds = new LinkedHashSet<>();
            for (Object row : rows) {
                if (!(row instanceof Map)) throw new IllegalArgumentException("Trigger version required");
                Map<String, Object> version = JobPolicyRules.object(row);
                if (!Set.of("triggerId", "expectedVersion").equals(version.keySet()))
                    throw new IllegalArgumentException("Trigger version fields are required");
                String triggerId = Long.toString(requireId(text(version.get("triggerId"), "triggerId"), "triggerId"));
                if (!(version.get("expectedVersion") instanceof Number triggerNumber) || exact(triggerNumber) < 1)
                    throw new IllegalArgumentException("Trigger version is required");
                if (!triggerIds.add(triggerId))
                    throw new IllegalArgumentException("Duplicate trigger version: " + triggerId);
                triggers.add(new TriggerVersion(triggerId, exact(triggerNumber)));
            }
            if (!accountIds.add(accountId)) throw new IllegalArgumentException("targets must be unique");
            if (!definitionIds.add(definitionId))
                throw new IllegalArgumentException("Duplicate task in targets: " + definitionId);
            targets.add(new ApplyTarget(accountId, definitionId, expectedVersion, List.copyOf(triggers)));
        }
        return targets.stream()
                .sorted((left, right) ->
                        Long.compare(Long.parseLong(left.accountId()), Long.parseLong(right.accountId())))
                .toList();
    }

    private List<Map<String, Object>> normalizeTemplateTriggers(Object value, String defaultTimezone) {
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("triggers is required");
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof Map)) throw new IllegalArgumentException("Trigger object required");
            Map<String, Object> trigger = JobPolicyRules.object(item);
            if (!TEMPLATE_TRIGGER_FIELDS.containsAll(trigger.keySet()))
                throw new IllegalArgumentException("Unsupported trigger fields");
            String name = text(trigger.get("name"), "name");
            String type = text(trigger.get("type"), "type");
            TriggerType triggerType;
            try {
                triggerType = TriggerType.valueOf(type);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Unsupported trigger type: " + type);
            }
            String status = trigger.get("status") == null ? "PAUSED" : text(trigger.get("status"), "status");
            if (!Set.of("ACTIVE", "PAUSED").contains(status))
                throw new IllegalArgumentException("Invalid trigger status");
            String timezone =
                    trigger.get("timezone") == null ? defaultTimezone : text(trigger.get("timezone"), "timezone");
            try {
                ZoneId.of(timezone);
            } catch (DateTimeException invalid) {
                throw new IllegalArgumentException("Unsupported trigger timezone");
            }
            String expression = trigger.get("expression") == null
                    ? null
                    : JobScheduleService.normalizeCron(trigger.get("expression").toString());
            Integer intervalSeconds = optionalRange(trigger.get("intervalSeconds"), "intervalSeconds", 1, 31536000);
            String windowStart = localTime(trigger.get("windowStart"), "windowStart");
            String windowEnd = localTime(trigger.get("windowEnd"), "windowEnd");
            String upstream = trigger.get("upstreamDefinitionId") == null
                    ? null
                    : Long.toString(requireId(
                            text(trigger.get("upstreamDefinitionId"), "upstreamDefinitionId"), "upstreamDefinitionId"));
            String misfirePolicy =
                    trigger.get("misfirePolicy") == null ? "SKIP" : text(trigger.get("misfirePolicy"), "misfirePolicy");
            try {
                MisfirePolicy.valueOf(misfirePolicy);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Unsupported misfirePolicy");
            }
            Integer misfireGraceSeconds = trigger.get("misfireGraceSeconds") == null
                    ? 60
                    : optionalRange(trigger.get("misfireGraceSeconds"), "misfireGraceSeconds", 0, 86400);
            Integer catchUpLimit = trigger.get("catchUpLimit") == null
                    ? 20
                    : optionalRange(trigger.get("catchUpLimit"), "catchUpLimit", 1, 1000);
            Integer catchUpAgeSeconds = trigger.get("catchUpAgeSeconds") == null
                    ? 86400
                    : optionalRange(trigger.get("catchUpAgeSeconds"), "catchUpAgeSeconds", 1, 2592000);
            Integer jitterSeconds = trigger.get("jitterSeconds") == null
                    ? 0
                    : optionalRange(trigger.get("jitterSeconds"), "jitterSeconds", 0, 300);
            for (String field : List.of("anchorAt", "fireAt", "startAt", "endAt")) {
                Object timeValue = trigger.get(field);
                requireInstant(timeValue, field);
                if (timeValue != null) {
                    // Schedule timestamps are UTC instants; legacy local strings are database UTC.
                    trigger.put(
                            field,
                            requireInstantText(timeValue)
                                    .toInstant(ZoneOffset.UTC)
                                    .toString());
                }
            }
            switch (triggerType) {
                case CRON -> {
                    if (expression == null) throw new IllegalArgumentException("expression is required");
                }
                case FIXED_RATE, FIXED_DELAY -> {
                    if (intervalSeconds == null) throw new IllegalArgumentException("intervalSeconds is required");
                }
                case DAILY_WINDOW -> {
                    if (windowStart == null || windowEnd == null)
                        throw new IllegalArgumentException("DAILY_WINDOW requires a window");
                    if (!LocalTime.parse(windowStart).isBefore(LocalTime.parse(windowEnd)))
                        throw new IllegalArgumentException("DAILY_WINDOW must not cross midnight");
                }
                case ONCE -> {
                    if (trigger.get("fireAt") == null) throw new IllegalArgumentException("fireAt is required");
                }
                case DEPENDENCY -> {
                    if (upstream == null) throw new IllegalArgumentException("upstreamDefinitionId is required");
                }
            }
            if (triggerType != TriggerType.DEPENDENCY && upstream != null)
                throw new IllegalArgumentException("upstreamDefinitionId only applies to dependencies");
            if (trigger.get("onOutcome") != null
                    && !List.of("SUCCESS", "SUCCEEDED")
                            .contains(trigger.get("onOutcome").toString()))
                throw new IllegalArgumentException("Dependencies require successful outcomes");
            if (trigger.get("startAt") != null
                    && trigger.get("endAt") != null
                    && !requireInstantText(trigger.get("startAt")).isBefore(requireInstantText(trigger.get("endAt"))))
                throw new IllegalArgumentException("Invalid trigger validity interval");
            if (!names.add(name)) throw new IllegalArgumentException("Duplicate trigger name: " + name);
            trigger.put("status", status);
            trigger.put("timezone", timezone);
            trigger.put("expression", expression);
            trigger.put("intervalSeconds", intervalSeconds);
            trigger.put("windowStart", windowStart);
            trigger.put("windowEnd", windowEnd);
            trigger.put("upstreamDefinitionId", upstream);
            trigger.put("misfirePolicy", misfirePolicy);
            trigger.put("misfireGraceSeconds", misfireGraceSeconds);
            trigger.put("catchUpLimit", catchUpLimit);
            trigger.put("catchUpAgeSeconds", catchUpAgeSeconds);
            trigger.put("jitterSeconds", jitterSeconds);
            result.add(trigger);
        }
        return result;
    }

    /** Calendar and upstream references must exist at save time; upstream must stay inside the check-in namespace. */
    private void requireTriggerParents(List<Map<String, Object>> triggers) {
        for (Map<String, Object> trigger : triggers) {
            if (trigger.get("calendarId") != null) {
                long calendarId = requireId(text(trigger.get("calendarId"), "calendarId"), "calendarId");
                if (jdbc.queryForList("SELECT id FROM job_calendar WHERE id=?", Long.class, calendarId)
                        .isEmpty()) throw new IllegalArgumentException("Unknown calendar: " + calendarId);
                trigger.put("calendarId", Long.toString(calendarId));
            }
            if (trigger.get("upstreamDefinitionId") != null) {
                long upstream = requireId(
                        text(trigger.get("upstreamDefinitionId"), "upstreamDefinitionId"), "upstreamDefinitionId");
                List<Map<String, Object>> rows =
                        jdbc.queryForList("SELECT owner_namespace FROM job_definition WHERE id=?", upstream);
                if (rows.isEmpty() || !CheckinPlugin.ID.equals(rows.getFirst().get("owner_namespace")))
                    throw new IllegalArgumentException("upstreamDefinitionId must be a check-in task");
            }
        }
    }

    private static LocalDateTime requireInstantText(Object value) {
        if (value instanceof OffsetDateTime offset) return LocalDateTime.ofInstant(offset.toInstant(), ZoneOffset.UTC);
        if (value instanceof LocalDateTime local) return local;
        String text = value.toString();
        try {
            return LocalDateTime.ofInstant(OffsetDateTime.parse(text).toInstant(), ZoneOffset.UTC);
        } catch (DateTimeException ignored) {
            // fall through to the local shape
        }
        return LocalDateTime.parse(text);
    }

    private static void requireInstant(Object value, String field) {
        if (value == null) return;
        if (!(value instanceof String text) || text.isBlank())
            throw new IllegalArgumentException("Time required: " + field);
        try {
            OffsetDateTime.parse(text);
            return;
        } catch (DateTimeException ignored) {
            // fall through to the next accepted shape
        }
        try {
            LocalDateTime.parse(text);
            return;
        } catch (DateTimeException ignored) {
            // fall through to the next accepted shape
        }
        try {
            Instant.parse(text);
            return;
        } catch (DateTimeException ignored) {
            // fall through to the final rejection
        }
        throw new IllegalArgumentException("Time required: " + field);
    }

    private static String localTime(Object value, String field) {
        if (value == null) return null;
        try {
            return LocalTime.parse(value.toString()).toString();
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("Time required: " + field);
        }
    }

    private static long requireId(String value, String field) {
        long id;
        try {
            id = Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(field + " is required: " + value);
        }
        if (id < 1) throw new IllegalArgumentException(field + " is required: " + value);
        return id;
    }

    private static List<Long> targetAccountIds(List<ApplyTarget> targets) {
        return targets.stream()
                .map(target -> Long.parseLong(target.accountId()))
                .toList();
    }

    private static List<Long> targetDefinitionIds(List<ApplyTarget> targets) {
        return targets.stream()
                .map(target -> Long.parseLong(target.definitionId()))
                .toList();
    }

    private String applyHash(long siteId, int expectedSiteVersion, List<ApplyTarget> targets, long actorId) {
        StringBuilder builder = new StringBuilder();
        builder.append(siteId)
                .append('|')
                .append(expectedSiteVersion)
                .append('|')
                .append(actorId);
        for (ApplyTarget target : targets) {
            builder.append('|')
                    .append(target.accountId())
                    .append(':')
                    .append(target.definitionId())
                    .append(':')
                    .append(target.expectedVersion());
            for (TriggerVersion version : target.triggers())
                builder.append(',').append(version.triggerId()).append('=').append(version.expectedVersion());
        }
        return sha256(builder.toString());
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte part : digest.digest(value.getBytes(StandardCharsets.UTF_8)))
                hex.append(String.format("%02x", part));
            return hex.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required", unavailable);
        }
    }

    @SuppressWarnings("unchecked")
    private ApplyResult result(Map<String, Object> stored, boolean duplicate) {
        List<Map<String, Object>> rows = (List<Map<String, Object>>) stored.get("applied");
        List<AppliedTarget> applied = new ArrayList<>();
        for (Map<String, Object> row : rows)
            applied.add(new AppliedTarget(
                    (String) row.get("accountId"),
                    (String) row.get("definitionId"),
                    ((Number) row.get("newVersion")).intValue(),
                    ((Number) row.get("appliedTriggers")).intValue()));
        return new ApplyResult(
                (String) stored.get("requestId"),
                duplicate,
                ((Number) stored.get("siteVersion")).intValue(),
                List.copyOf(applied));
    }

    private Map<String, Object> template(CheckinSite site) {
        String stored = site.getDefaultJobTemplateJson();
        if (stored == null || stored.isBlank()) return Map.of();
        Map<String, Object> parsed = json.readValue(stored, OBJECT);
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : List.of("priority", "maxParallel", "concurrencyPolicy", "policy"))
            result.put(key, parsed.get(key));
        result.put("triggers", parsed.get("triggers") instanceof List<?> list ? list : List.of());
        return result;
    }

    private JobTemplateView view(CheckinSite site, Map<String, Object> template) {
        Object raw = template.get("triggers");
        return new JobTemplateView(
                site.getId(),
                site.getVersion(),
                nullableInteger(template.get("priority")),
                nullableInteger(template.get("maxParallel")),
                (String) template.get("concurrencyPolicy"),
                template.get("policy") == null ? null : JobPolicyRules.object(template.get("policy")),
                raw == null ? List.of() : json.convertValue(raw, TRIGGER_LIST));
    }

    private static Map<String, Object> templatePolicy(Object value) {
        if (value == null) return null;
        Map<String, Object> policy = JobPolicyRules.object(value);
        JobPolicyRules.validatePatch(policy, false);
        return policy;
    }

    private List<Map<String, Object>> triggerList(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return json.convertValue(list, TRIGGER_LIST);
    }

    /**
     * Authoritative row reads bypass the MyBatis first-level cache: within one transaction a mapper select could
     * shadow the locked row and let CAS or template comparison judge stale values.
     */
    private CheckinSite requireSite(long siteId) {
        return siteRow(siteId);
    }

    private CheckinSite lockedSite(long siteId) {
        jdbc.queryForList("SELECT id FROM checkin_site WHERE id=? FOR UPDATE", Long.class, siteId);
        return siteRow(siteId);
    }

    private CheckinSite siteRow(long siteId) {
        List<CheckinSite> rows = jdbc.query(
                "SELECT * FROM checkin_site WHERE id=?", BeanPropertyRowMapper.newInstance(CheckinSite.class), siteId);
        if (rows.isEmpty()) throw BusinessException.of("Check-in record not found");
        return rows.getFirst();
    }

    private CheckinAccount currentAccount(long accountId) {
        List<CheckinAccount> rows = jdbc.query(
                "SELECT * FROM checkin_account WHERE id=?",
                BeanPropertyRowMapper.newInstance(CheckinAccount.class),
                accountId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static void requireSiteVersion(Integer current, int expected) {
        if (current == null || current != expected) throw BusinessException.of("Check-in version conflict");
    }

    private static void positive(long value) {
        if (value < 1) throw new IllegalArgumentException("A positive identifier is required");
    }

    private static int requireVersion(Object value) {
        if (!(value instanceof Number number)) throw new IllegalArgumentException("expectedSiteVersion is required");
        int result = exact(number);
        if (result < 1) throw new IllegalArgumentException("expectedSiteVersion is required");
        return result;
    }

    private static String requireText(Object value, int max, String field) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > max)
            throw new IllegalArgumentException(field + " is required");
        return text;
    }

    private static String text(Object value, String field) {
        if (!(value instanceof String text) || text.isBlank())
            throw new IllegalArgumentException(field + " is required");
        return text;
    }

    private static Integer optionalRange(Object value, String field, int min, int max) {
        if (value == null) return null;
        if (!(value instanceof Number number)) throw new IllegalArgumentException("Integer required: " + field);
        int result = exact(number);
        if (result < min || result > max) throw new IllegalArgumentException("Value outside range: " + field);
        return result;
    }

    private static Integer nullableInteger(Object value) {
        if (!(value instanceof Number number)) return null;
        return exact(number);
    }

    private static int exact(Number number) {
        try {
            return new BigDecimal(number.toString()).intValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Integer required");
        }
    }

    private static String optionalConcurrency(Object value) {
        if (value == null) return null;
        if (!(value instanceof String policy) || !CONCURRENCY_POLICIES.contains(policy))
            throw new IllegalArgumentException("Unsupported concurrencyPolicy");
        return policy;
    }

    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
    }

    private int auditDays() {
        return JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650);
    }

    private int dedupDays() {
        return JobPolicyRules.integer(settings.current().group("retention"), "dedupDays", 0, 3650);
    }
}
