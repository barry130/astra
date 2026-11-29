package com.astral.server.acceptance;

import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.config.JobPolicyRules;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Creates valid check-in-owned scheduled work using only isolated-schema records and fixture credentials. */
final class CapacitySeed {
    static final int DEFINITIONS = 10_000;
    static final int BURST_TASKS = 1_000;
    static final long HTTP_SITE_ID = 1;
    static final long BROWSER_SITE_ID = 2;
    static final long HTTP_WORKFLOW_ID = 1;
    static final long BROWSER_WORKFLOW_ID = 2;
    static final long PROXY_GROUP_ID = 1;
    static final long PROXY_NODE_ID = 1;
    private static final long DEFINITION_ID_BASE = 10_000;
    private static final long ACCOUNT_ID_BASE = 100_000;
    private static final long TRIGGER_ID_BASE = 200_000;
    private static final long PLACEHOLDER_ID_BASE = 500_000;
    private static final int CHUNK = 500;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String HTTP_WORKFLOW =
            "{\"schemaVersion\":1,\"identity\":{\"path\":\"/profile/me\",\"subjectPointer\":\"/subject\"},\"today\":{\"path\":\"/today\",\"subjectPointer\":\"/subject\",\"datePointer\":\"/date\",\"donePointer\":\"/done\"},\"steps\":[{\"id\":\"submit\",\"name\":\"Submit\",\"type\":\"REQUEST\",\"timeoutMs\":40000,\"effect\":\"NON_IDEMPOTENT_WRITE\",\"onFailure\":\"ABORT\",\"method\":\"POST\",\"url\":\"/checkin\",\"role\":\"ACTION\",\"resultPointer\":\"/ok\",\"resultValue\":true}]}";
    private static final String BROWSER_WORKFLOW =
            "{\"schemaVersion\":1,\"identity\":{\"path\":\"/identity\",\"subject\":{\"selector\":\"#subject\"}},\"today\":{\"path\":\"/today\",\"subject\":{\"selector\":\"#subject\"},\"date\":{\"selector\":\"#date\"},\"done\":{\"selector\":\"#done\"},\"doneValue\":\"true\"},\"steps\":[{\"id\":\"form\",\"name\":\"Open form\",\"type\":\"NAVIGATE\",\"timeoutMs\":5000,\"effect\":\"READ_ONLY\",\"onFailure\":\"ABORT\",\"path\":\"/form\"},{\"id\":\"click\",\"name\":\"Submit\",\"type\":\"CLICK\",\"timeoutMs\":40000,\"effect\":\"NON_IDEMPOTENT_WRITE\",\"onFailure\":\"ABORT\",\"role\":\"ACTION\",\"selector\":\"#checkin\",\"waitForSelector\":\"#completed\"},{\"id\":\"verify\",\"name\":\"Verify\",\"type\":\"VERIFY\",\"timeoutMs\":5000,\"effect\":\"READ_ONLY\",\"onFailure\":\"ABORT\"}]}";

    private final JdbcTemplate jdbc;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    private final JobCredentialVault vault;
    private final CapacityTargetFixture target;
    private final List<Task> baseline = new ArrayList<>();
    private final List<Task> burst = new ArrayList<>();

    CapacitySeed(
            JdbcTemplate jdbc,
            org.springframework.transaction.PlatformTransactionManager manager,
            JobCredentialVault vault,
            CapacityTargetFixture target) {
        this.jdbc = jdbc;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(manager);
        this.vault = vault;
        this.target = target;
    }

    Seed seed(int durationSeconds) {
        if (durationSeconds < 60 || durationSeconds > 1800 || durationSeconds % 60 != 0) {
            throw new IllegalArgumentException("T48 duration must be a whole minute from 60 to 1800 seconds");
        }
        Instant now = Instant.now();
        Instant first = now.plusSeconds(30);
        LocalDateTime current = utc(now);
        String httpOrigin = target.httpOrigin();
        String browserOrigin = target.browserOrigin();
        int total = Math.toIntExact((long) durationSeconds * 200 / 60);
        int active = total + BURST_TASKS;
        if (active > DEFINITIONS) throw new IllegalArgumentException("Workload exceeds definition fixture capacity");
        addTasks(first, durationSeconds, total, false);
        addTasks(first.plusSeconds(durationSeconds + 90L), 1, BURST_TASKS, true);
        transactions.executeWithoutResult(status -> {
            insertProxy(current);
            insertSitesAndWorkflows(current, httpOrigin, browserOrigin);
            insertResources(current, httpOrigin, browserOrigin);
            insertWorkloadDefinitionsAndAccounts(current, httpOrigin, browserOrigin);
            insertDormantDefinitions(current, DEFINITIONS - active);
            insertEngineSettings(current);
        });
        long burstFirst = DEFINITION_ID_BASE + total;
        return new Seed(
                DEFINITIONS,
                DEFINITION_ID_BASE,
                DEFINITION_ID_BASE + total - 1L,
                burstFirst,
                burstFirst + BURST_TASKS - 1L,
                total,
                BURST_TASKS,
                first,
                durationSeconds);
    }

    private void insertProxy(LocalDateTime now) {
        jdbc.update(
                """
                INSERT INTO checkin_proxy_group(id,name,strategy,sticky_scope,enabled,health_check_url,health_policy_json,
                    selection_cursor,version,create_by,update_by,create_time,update_time,archived_at)
                VALUES (?,?,?,?,TRUE,?, ?,0,1,1,1,?,?,NULL)
                """,
                PROXY_GROUP_ID,
                "capacity-fixture",
                "ROUND_ROBIN",
                "EXECUTION",
                "https://" + CapacityTargetFixture.TEST_HOST + "/health",
                JSON.writeValueAsString(Map.of(
                        "intervalSeconds",
                        300,
                        "failureThreshold",
                        3,
                        "recoveryThreshold",
                        2,
                        "minStatus",
                        200,
                        "maxStatus",
                        399)),
                now,
                now);
        jdbc.update("""
                INSERT INTO checkin_proxy_node(id,group_id,scheme,host,port,weight,enabled,health_state,
                    last_checked_at,next_probe_at,last_latency_ms,consecutive_failures,consecutive_successes,
                    probe_owner,probe_epoch,probe_lease_until,version,create_by,update_by,create_time,update_time,
                    archived_at,remark,last_probe_code,username_cipher,password_cipher)
                VALUES (?,?,?,?,?,1,TRUE,'HEALTHY',?,NULL,1,0,2,NULL,0,NULL,1,1,1,?,?,NULL,'T48 fixture','TEST_HTTP_OK',NULL,NULL)
                """, PROXY_NODE_ID, PROXY_GROUP_ID, "HTTP", "127.0.0.1", target.proxyPort(), now, now, now);
    }

    private void insertSitesAndWorkflows(LocalDateTime now, String httpOrigin, String browserOrigin) {
        insertSite(
                HTTP_SITE_ID,
                "capacity-http",
                "Capacity HTTP",
                "HTTP",
                httpOrigin,
                HTTP_WORKFLOW_ID,
                HTTP_WORKFLOW,
                now);
        insertSite(
                BROWSER_SITE_ID,
                "capacity-browser",
                "Capacity Browser",
                "BROWSER",
                browserOrigin,
                BROWSER_WORKFLOW_ID,
                BROWSER_WORKFLOW,
                now);
    }

    private void insertSite(
            long siteId,
            String code,
            String name,
            String executor,
            String origin,
            long workflowId,
            String workflow,
            LocalDateTime now) {
        jdbc.update(
                """
                INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,
                    business_timezone,day_reset_at,published_workflow_id,default_use_proxy_pool,default_proxy_group_id,
                    enabled,version,create_by,update_by,create_time,update_time,archived_at,default_job_template_json)
                VALUES (?,?,?,?,?,'BUTTON_REWARD',?,'UTC','00:00:00',NULL,TRUE,?,TRUE,1,1,1,?,?,NULL,NULL)
                """,
                siteId,
                code,
                name,
                origin + "/",
                JSON.writeValueAsString(List.of(origin)),
                executor,
                PROXY_GROUP_ID,
                now,
                now);
        jdbc.update("""
                INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,input_schema_json,
                    capabilities_json,content_hash,published_at,published_by,revoked_at,version,create_by,update_by,create_time,update_time)
                VALUES (?,?,1,'PUBLISHED',?,?,'{}','{}',?, ?,1,NULL,1,1,1,?,?)
                """, workflowId, siteId, executor, workflow, digest(workflow), now, now, now);
        jdbc.update("UPDATE checkin_site SET published_workflow_id=? WHERE id=?", workflowId, siteId);
    }

    private void insertResources(LocalDateTime now, String httpOrigin, String browserOrigin) {
        jdbc.update("UPDATE job_resource SET max_concurrent=48 WHERE resource_key='global:http'");
        jdbc.update("UPDATE job_resource SET max_concurrent=16 WHERE resource_key='global:browser'");
        var rows = new ArrayList<Object[]>();
        rows.add(new Object[] {1L, "checkin:site:" + HTTP_SITE_ID, "SITE", 10000, now, now});
        rows.add(new Object[] {2L, "checkin:site:" + BROWSER_SITE_ID, "SITE", 10000, now, now});
        rows.add(new Object[] {3L, "origin:" + digest(httpOrigin), "ORIGIN", null, now, now});
        rows.add(new Object[] {4L, "origin:" + digest(browserOrigin), "ORIGIN", null, now, now});
        int workload = baseline.size() + burst.size();
        for (int i = 0; i < workload; i++) {
            Task task = taskAt(i);
            rows.add(new Object[] {
                10_000L + i, "checkin:account:" + (ACCOUNT_ID_BASE + task.index()), "ACCOUNT", 1, now, now
            });
        }
        jdbc.batchUpdate("""
                INSERT INTO job_resource(id,resource_key,kind,max_concurrent,rate_capacity,rate_per_minute,tokens,
                    refilled_at,enabled,version,create_by,update_by,create_time,update_time)
                VALUES (?,?,?, ?,NULL,NULL,NULL,NULL,TRUE,1,1,1,?,?)
                """, rows);
    }

    private Task taskAt(int index) {
        if (index < baseline.size() + burst.size())
            return index < baseline.size() ? baseline.get(index) : burst.get(index - baseline.size());
        throw new IllegalArgumentException("Task resources must be enumerated after planning");
    }

    private void addTasks(Instant start, int durationSeconds, int total, boolean burstPhase) {
        int baseIndex = baseline.size() + burst.size();
        long span = durationSeconds * 1000L;
        for (int i = 0; i < total; i++) {
            String kind = (i + 1) % 10 == 0 ? "BROWSER" : "HTTP";
            long offset = burstPhase ? 0 : span * i / total;
            (burstPhase ? burst : baseline).add(new Task(baseIndex + i, kind, start.plusMillis(offset)));
        }
    }

    private void insertWorkloadDefinitionsAndAccounts(LocalDateTime now, String httpOrigin, String browserOrigin) {
        List<Task> tasks = new ArrayList<>(baseline);
        tasks.addAll(burst);
        for (int start = 0; start < tasks.size(); start += CHUNK) {
            List<Task> chunk = tasks.subList(start, Math.min(start + CHUNK, tasks.size()));
            var definitions = new ArrayList<Object[]>();
            var accounts = new ArrayList<Object[]>();
            var triggers = new ArrayList<Object[]>();
            for (Task task : chunk) {
                long definitionId = DEFINITION_ID_BASE + task.index();
                long accountId = ACCOUNT_ID_BASE + task.index();
                long triggerId = TRIGGER_ID_BASE + task.index();
                boolean isBurst = task.index() >= baseline.size();
                long siteId = "HTTP".equals(task.kind()) ? HTTP_SITE_ID : BROWSER_SITE_ID;
                long workflowId = "HTTP".equals(task.kind()) ? HTTP_WORKFLOW_ID : BROWSER_WORKFLOW_ID;
                String origin = "HTTP".equals(task.kind()) ? httpOrigin : browserOrigin;
                String cookie = cookieEnvelope(origin, accountId, task.kind());
                String content = "HTTP".equals(task.kind()) ? HTTP_WORKFLOW : BROWSER_WORKFLOW;
                definitions.add(new Object[] {
                    definitionId,
                    "account:" + accountId,
                    "Capacity " + task.kind(),
                    "HTTP".equals(task.kind()) ? "CHECKIN" : "CHECKIN_BROWSER",
                    "{\"accountId\":\"" + accountId + "\",\"workflowSelection\":\"FOLLOW_PUBLISHED\"}",
                    now,
                    now
                });
                accounts.add(new Object[] {
                    accountId,
                    siteId,
                    "capacity-" + accountId,
                    "subject-" + accountId,
                    definitionId,
                    "HTTP".equals(task.kind()) ? "HTTP_COOKIE" : "BROWSER_COOKIE",
                    cookie,
                    PROXY_GROUP_ID,
                    now,
                    now
                });
                triggers.add(new Object[] {
                    triggerId,
                    definitionId,
                    "capacity-once-" + accountId,
                    isBurst ? "PAUSED" : "ACTIVE",
                    utc(task.when()),
                    utc(task.when()),
                    utc(task.when()),
                    now,
                    now
                });
                // Use the encrypted envelope once to verify key material is bound to owner+field+revision.
                if (!vault.open("checkin", accountId, "cookie_jar_cipher", cookie)
                        .contains("subject-" + accountId)) {
                    throw new IllegalStateException("Fixture credential failed its owner-bound verification");
                }
            }
            jdbc.batchUpdate("""
                    INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,
                        priority,max_parallel,concurrency_policy,version,create_by,update_by,create_time,update_time)
                    VALUES (?,? ,?,'checkin',?,'ACTIVE',?,'{}',0,1,'SERIAL',1,1,1,?,?)
                    """, definitions);
            jdbc.batchUpdate("""
                    INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,
                        site_adapter_type,cookie_jar_cipher,credential_version,session_generation,auth_generation,
                        session_health,use_proxy_pool,proxy_group_id,enabled,version,create_by,update_by,create_time,update_time)
                    VALUES (?,?,?,?,?,'COOKIE_IMPORT',?,?,1,1,1,'VALID',TRUE,?,TRUE,1,1,1,?,?)
                    """, accounts);
            jdbc.batchUpdate("""
                    INSERT INTO job_trigger(id,definition_id,name,type,status,timezone,once_at,start_at,end_at,next_fire_at,
                        schedule_version,misfire_policy,misfire_grace_seconds,catch_up_limit,catch_up_age_seconds,jitter_seconds,
                        version,create_by,update_by,create_time,update_time)
                    VALUES (?,?,?,'ONCE',?,'UTC',?,?,NULL,?,1,'CATCH_UP',3600,1000,7200,0,1,1,1,?,?)
                    """, triggers);
        }
    }

    private String cookieEnvelope(String origin, long ownerId, String kind) {
        try {
            Map<String, Object> cookie = new LinkedHashMap<>();
            cookie.put("name", "sid");
            cookie.put("value", "subject-" + ownerId);
            cookie.put("domain", CapacityTargetFixture.TEST_HOST);
            cookie.put("path", "/");
            cookie.put("hostOnly", true);
            cookie.put("secure", true);
            cookie.put("httpOnly", true);
            cookie.put("sameSite", "LAX");
            return vault.seal(
                    "checkin",
                    ownerId,
                    "cookie_jar_cipher",
                    1,
                    JSON.writeValueAsString(Map.of("origin", origin, "cookies", List.of(cookie))));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Cannot create isolated credential fixture", failure);
        }
    }

    private void insertDormantDefinitions(LocalDateTime now, int count) {
        var values = new ArrayList<Object[]>();
        for (int i = 0; i < count; i++) {
            long id = PLACEHOLDER_ID_BASE + i;
            values.add(new Object[] {id, "dormant-" + id, "Capacity placeholder " + i, now, now});
        }
        for (int start = 0; start < values.size(); start += CHUNK) {
            jdbc.batchUpdate("""
                    INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,
                        priority,max_parallel,concurrency_policy,version,create_by,update_by,create_time,update_time)
                    VALUES (?,? ,?,'capacity-fixture','CHECKIN','PAUSED','{}','{}',0,1,'SERIAL',1,1,1,?,?)
                    """, values.subList(start, Math.min(start + CHUNK, values.size())));
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private record Task(long index, String kind, Instant when) {}

    private static final class DurationMath {
        static long millis(int seconds) {
            return seconds * 1000L;
        }
    }

    record Seed(
            long definitions,
            long baselineFirstDefinition,
            long baselineLastDefinition,
            long burstFirstDefinition,
            long burstLastDefinition,
            int baselineTasks,
            int burstTasks,
            Instant baselineStart,
            int durationSeconds) {}

    private void insertEngineSettings(LocalDateTime now) {
        Map<String, Object> settings = new LinkedHashMap<>(JobPolicyRules.defaults());
        Map<String, Object> engine = new LinkedHashMap<>();
        ((Map<?, ?>) settings.get("engine")).forEach((key, value) -> engine.put(key.toString(), value));
        engine.put("dispatcherEnabled", false);
        engine.put("nodeHttpConcurrency", 24);
        engine.put("nodeBrowserConcurrency", 8);
        engine.put("scanSeconds", 1);
        engine.put("scanBatch", 100);
        settings.put("engine", engine);
        settings.put("version", 1);
        jdbc.update("""
                INSERT INTO sys_config(id,config_name,config_key,config_value,config_type,create_time,update_time)
                VALUES ((SELECT COALESCE(MAX(id),0)+1 FROM sys_config),'T48 engine','job.settings.v1',?,1,?,?)
                ON CONFLICT(config_key) DO UPDATE SET config_value=EXCLUDED.config_value,update_time=EXCLUDED.update_time
                """, JSON.writeValueAsString(settings), now, now);
    }

    void startBaseline(Seed seed, Instant begins) {
        long shiftMillis =
                java.time.Duration.between(seed.baselineStart(), begins).toMillis();
        jdbc.update(
                """
                UPDATE job_trigger SET once_at=once_at+(?*INTERVAL '1 millisecond'),
                    start_at=start_at+(?*INTERVAL '1 millisecond'),next_fire_at=next_fire_at+(?*INTERVAL '1 millisecond')
                WHERE definition_id BETWEEN ? AND ?
                """,
                shiftMillis,
                shiftMillis,
                shiftMillis,
                seed.baselineFirstDefinition(),
                seed.baselineLastDefinition());
        jdbc.update("""
                UPDATE sys_config SET config_value=jsonb_set(config_value::jsonb,'{engine,dispatcherEnabled}','true'::jsonb)::text
                WHERE config_key='job.settings.v1'
                """);
    }

    Instant startBurst(Seed seed) {
        Instant at = Instant.now().plusSeconds(3);
        LocalDateTime time = utc(at);
        jdbc.update("""
                UPDATE job_trigger SET status='ACTIVE',once_at=?,start_at=?,next_fire_at=?,
                    schedule_version=schedule_version+1,version=version+1
                WHERE definition_id BETWEEN ? AND ?
                """, time, time, time, seed.burstFirstDefinition(), seed.burstLastDefinition());
        return at;
    }
}
