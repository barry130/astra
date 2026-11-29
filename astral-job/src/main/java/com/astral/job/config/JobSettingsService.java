package com.astral.job.config;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.SysConfig;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.audit.JobAuditService;
import com.astral.job.database.JobTransactionTemplate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Versioned global settings; all ordinary sys_config writers reject the job.* key space. */
@Service
public final class JobSettingsService {
    public static final String KEY = "job.settings.v1";
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final SysConfigMapper configs;
    private final JsonMapper json;
    private final JobAuditService audit;
    private final TransactionTemplate transactions;

    public JobSettingsService(
            JdbcTemplate jdbc,
            SysConfigMapper configs,
            JsonMapper json,
            JobAuditService audit,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.configs = configs;
        this.json = json;
        this.audit = audit;
        this.transactions = new JobTransactionTemplate(transactionManager);
    }

    public record Settings(int version, Map<String, Object> values) {
        public Settings {
            values = Map.copyOf(values);
        }

        public Map<String, Object> document() {
            Map<String, Object> result = new LinkedHashMap<>(values);
            result.put("version", version);
            return result;
        }

        public Map<String, Object> group(String name) {
            return JobPolicyRules.object(values.get(name));
        }
    }

    public Settings current() {
        List<String> rows =
                jdbc.queryForList("SELECT config_value FROM sys_config WHERE config_key=?", String.class, KEY);
        if (rows.isEmpty()) return new Settings(1, JobPolicyRules.defaults());
        if (rows.size() != 1) throw new IllegalStateException("Duplicate persisted job settings");
        try {
            Map<String, Object> document = new LinkedHashMap<>(json.readValue(rows.getFirst(), OBJECT));
            int version = JobPolicyRules.integer(document, "version", 1, Integer.MAX_VALUE);
            document.remove("version");
            return new Settings(
                    version, JobPolicyRules.global(JobPolicyRules.merge(JobPolicyRules.defaults(), document)));
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("Persisted job settings are invalid", invalid);
        }
    }

    public Settings save(int expectedVersion, Map<String, Object> requested, long actorId) {
        if (expectedVersion < 1) throw new IllegalArgumentException("expectedVersion is required");
        Map<String, Object> normalized = JobPolicyRules.global(requested);
        return transactions.execute(status -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "astral:job:settings");
            Settings prior = current();
            if (prior.version() != expectedVersion) throw new BusinessException("JOB_VERSION_CONFLICT");
            Settings changed = new Settings(Math.addExact(prior.version(), 1), normalized);
            String encoded = json.writeValueAsString(changed.document());
            if (encoded.length() > 32_768) throw new IllegalArgumentException("Job settings exceed their size budget");
            Integer rows =
                    jdbc.queryForObject("SELECT COUNT(*) FROM sys_config WHERE config_key=?", Integer.class, KEY);
            if (rows != null && rows == 0) {
                LocalDateTime now =
                        jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                SysConfig config = new SysConfig();
                config.setConfigKey(KEY);
                config.setConfigName("Job settings v1");
                config.setConfigType(0);
                config.setDescription("Versioned settings managed by the job API");
                config.setConfigValue(encoded);
                config.setCreateTime(now);
                config.setUpdateTime(now);
                configs.insert(config);
            } else {
                jdbc.update(
                        "UPDATE sys_config SET config_value=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE config_key=?",
                        encoded,
                        KEY);
            }
            audit.append(
                    actorId,
                    "system",
                    "SETTINGS",
                    KEY,
                    "SETTINGS_SAVED",
                    (long) prior.version(),
                    (long) changed.version(),
                    null,
                    Map.of(
                            "changedFields",
                            normalized.keySet().stream().sorted().toList()),
                    JobPolicyRules.integer(changed.group("retention"), "auditDays", 0, 3650));
            return changed;
        });
    }

    public Map<String, Object> effectivePolicy(Map<String, Object> overrides) {
        Settings settings = current();
        Map<String, Object> result = new LinkedHashMap<>(JobPolicyRules.effective(settings.values(), overrides));
        result.put("settingsVersion", settings.version());
        return Map.copyOf(result);
    }
}
