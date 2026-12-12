package com.astral.system.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.RoleMapper;
import com.astral.dao.mapper.SysMailTemplateMapper;
import com.astral.dao.mapper.SysNoticeMapper;
import com.astral.dao.mapper.SysNotifyRuleChannelMapper;
import com.astral.dao.mapper.SysNotifyRuleMapper;
import com.astral.dao.mapper.SysNotifyRuleRecipientMapper;
import com.astral.dao.mapper.SysSmsLogMapper;
import com.astral.dao.mapper.SysSmsProviderMapper;
import com.astral.dao.mapper.SysSmsTemplateMapper;
import com.astral.dao.mapper.UserMapper;
import com.astral.dao.mapper.UserRoleMapper;
import com.astral.job.api.JobNotificationBridge.Outcome;
import com.astral.system.mail.MailServiceImpl;
import com.astral.system.notify.sms.MockSmsProvider;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Actual host persistence; local notices share the delivery owner's transaction. */
class ReliableNotificationBridgeTest {
    @Test
    void changedTemplateCannotRewriteFrozenNoticeAndRollbackCannotLeaveAnOrphan() throws Exception {
        try (Fixture f = new Fixture(null)) {
            var target = f.bridge
                    .plan("jobExecutionFailed", Map.of("reason", "Initial failure", "userId", "41"))
                    .getFirst();
            f.jdbc.update("UPDATE sys_mail_template SET subject='Replacement',content='Replacement body' WHERE id=3");
            assertTrue(f.bridge.eligible(target));
            f.tx.executeWithoutResult(status -> {
                assertEquals(
                        Outcome.CONFIRMED_SENT,
                        f.bridge.sendOnce(target, "delivery:0").outcome());
                status.setRollbackOnly();
            });
            assertEquals(0, f.jdbc.queryForObject("SELECT count(*) FROM sys_notice", Integer.class));
            var sent = f.tx.execute(status -> f.bridge.sendOnce(target, "delivery:0"));
            assertEquals(Outcome.CONFIRMED_SENT, sent.outcome());
            assertEquals(
                    "Failure Initial failure", f.jdbc.queryForObject("SELECT title FROM sys_notice", String.class));
            assertEquals("Frozen body", f.jdbc.queryForObject("SELECT content FROM sys_notice", String.class));
            assertTrue(sent.remoteReceipt().matches("[0-9]+"));
        }
    }

    @Test
    void payloadTextCannotBecomeASecondTemplateExpression() throws Exception {
        try (Fixture f = new Fixture(null)) {
            String reason = "$" + "{reason}";
            String user = "$" + "{userId}";
            String templateSubject = String.join(" / ", reason, user);
            String expectedTitle = String.join(" / ", user, reason);
            f.jdbc.update("UPDATE sys_mail_template SET subject=? WHERE id=?", templateSubject, 3L);
            var target = f.bridge
                    .plan("jobExecutionFailed", Map.of("reason", user, "userId", reason))
                    .getFirst();
            f.tx.executeWithoutResult(status -> f.bridge.sendOnce(target, "literal:0"));
            assertEquals(expectedTitle, f.jdbc.queryForObject("SELECT title FROM sys_notice", String.class));
        }
    }

    @Test
    void savingUnchangedRuleWithReplacementChannelIdsKeepsItsFrozenRecipientIdentity() throws Exception {
        try (Fixture f = new Fixture(null)) {
            var target = f.bridge
                    .plan("jobExecutionFailed", Map.of("reason", "Failed", "userId", "41"))
                    .getFirst();
            f.jdbc.update("UPDATE sys_notify_rule_channel SET id=12 WHERE id=2");
            f.jdbc.update("UPDATE sys_notify_rule_recipient SET channel_id=12 WHERE id=4");
            assertTrue(
                    f.bridge.eligible(target),
                    "rule edits recreate child rows but retain rule/channel/recipient identity");
            assertEquals(
                    target.key(),
                    f.bridge
                            .plan("jobExecutionFailed", Map.of("reason", "Later", "userId", "41"))
                            .getFirst()
                            .key());
        }
    }

    @Test
    void disablingRuleOrWithdrawingRecipientRevokesTheFrozenDelivery() throws Exception {
        try (Fixture f = new Fixture(null)) {
            var target = f.bridge
                    .plan("jobExecutionFailed", Map.of("reason", "Failed", "userId", "41"))
                    .getFirst();
            f.jdbc.update("UPDATE sys_notify_rule SET enabled=0 WHERE id=1");
            assertFalse(f.bridge.eligible(target));
            f.jdbc.update("UPDATE sys_notify_rule SET enabled=1 WHERE id=1");
            f.jdbc.update("DELETE FROM sys_notify_rule_recipient WHERE id=4");
            assertFalse(f.bridge.eligible(target));
            f.tx.executeWithoutResult(status -> assertEquals(
                    Outcome.CONFIRMED_REJECTED,
                    f.bridge.sendOnce(target, "delivery:0").outcome()));
            assertEquals(0, f.jdbc.queryForObject("SELECT count(*) FROM sys_notice", Integer.class));
        }
    }

    @Test
    void rolePopulationGrowthCannotRewriteFrozenTargetsAndWithdrawalRevokesMembership() throws Exception {
        try (Fixture f = new Fixture(null)) {
            f.jdbc.update(
                    "UPDATE sys_notify_rule_recipient SET recipient_type='ROLE',recipient_value='OPERATORS' WHERE id=4");
            f.jdbc.update("INSERT INTO sys_role(id,role_code,status) VALUES(5,'OPERATORS',1)");
            f.jdbc.update("INSERT INTO sys_user_role(id,user_id,role_id) VALUES(6,41,5)");
            var target =
                    f.bridge.plan("jobExecutionFailed", Map.of("userId", "41")).getFirst();
            for (int i = 0; i < 1001; i++) {
                long userId = Math.addExact(20_000L, i);
                String username = "member%d".formatted(i);
                f.jdbc.update(
                        "INSERT INTO sys_user(id,username,status,deleted,user_type) VALUES(?,?,1,0,'ADMIN')",
                        userId,
                        username);
                f.jdbc.update("INSERT INTO sys_user_role(id,user_id,role_id) VALUES(?,?,5)", userId, userId);
            }
            assertThrows(IllegalStateException.class, () -> f.bridge.plan("jobExecutionFailed", Map.of()));
            assertTrue(f.bridge.eligible(target), "population growth does not replace the previously frozen plan");
            f.jdbc.update("DELETE FROM sys_user_role WHERE user_id=41");
            assertFalse(f.bridge.eligible(target));
            assertEquals(0, f.jdbc.queryForObject("SELECT count(*) FROM sys_notice", Integer.class));
        }
    }

    @Test
    void excessiveRecipientPlanFailsAsAWholeAndRejectsAmbientTransaction() throws Exception {
        try (Fixture f = new Fixture(null)) {
            for (int i = 0; i < 1001; i++) {
                f.jdbc.update(
                        "INSERT INTO sys_notify_rule_recipient(id,channel_id,recipient_type,recipient_value) VALUES(?,2,'FIXED',?)",
                        10000L + i,
                        Long.toString(10000L + i));
            }
            assertThrows(IllegalStateException.class, () -> f.bridge.plan("jobExecutionFailed", Map.of()));
            assertEquals(0, f.jdbc.queryForObject("SELECT count(*) FROM sys_notice", Integer.class));
            assertThrows(
                    IllegalStateException.class,
                    () -> f.tx.execute(status -> f.bridge.plan("jobExecutionFailed", Map.of())));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
    void inappReceiptTransactionSerializesWithRuleTemplateAndUserRevocation() throws Exception {
        try (Fixture f = new Fixture(null, true)) {
            var target =
                    f.bridge.plan("jobExecutionFailed", Map.of("userId", "41")).getFirst();
            f.tx.executeWithoutResult(status -> {
                assertEquals(
                        Outcome.CONFIRMED_SENT,
                        f.bridge.sendOnce(target, "receipt-race:0").outcome());
                assertWritesBlocked(f.source);
            });
            f.jdbc.update("UPDATE sys_notify_rule SET enabled=0 WHERE id=1");
            assertFalse(f.bridge.eligible(target));
            assertEquals(1, f.jdbc.queryForObject("SELECT count(*) FROM sys_notice", Integer.class));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "audit.redis.port", matches = "[0-9]+")
    void repeatedQuotaReservationAndCompensationSpendAtMostOneUnit() throws Exception {
        var connection =
                new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getProperty("audit.redis.port")));
        connection.afterPropertiesSet();
        connection.start();
        try (Fixture f = new Fixture(new StringRedisTemplate(connection))) {
            long ruleId = UUID.randomUUID().getMostSignificantBits() >>> 1;
            f.jdbc.update("UPDATE sys_notify_rule SET id=? WHERE id=1", ruleId);
            f.jdbc.update("UPDATE sys_notify_rule_channel SET rule_id=?,daily_limit=1 WHERE id=2", ruleId);
            var target =
                    f.bridge.plan("jobExecutionFailed", Map.of("userId", "41")).getFirst();
            String delivery = UUID.randomUUID().toString();
            var first = f.bridge.reserveQuota(target, delivery, null);
            assertTrue(first.reserved());
            assertEquals(first, f.bridge.reserveQuota(target, delivery, first.reference()));
            assertFalse(f.bridge.reserveQuota(target, delivery + "-other", null).reserved());
            f.jdbc.update("UPDATE sys_notify_rule_channel SET daily_limit=0 WHERE id=2");
            assertEquals(
                    first,
                    f.bridge.reserveQuota(target, delivery, null),
                    "an existing reservation survives a limit change and a lost DB receipt");
            f.jdbc.update("UPDATE sys_notify_rule_channel SET daily_limit=1 WHERE id=2");
            f.bridge.settleQuota(target, delivery, first.reference(), false);
            f.bridge.settleQuota(target, delivery, first.reference(), false);
            var second = f.bridge.reserveQuota(target, delivery + "-other", null);
            assertTrue(second.reserved());
            f.bridge.settleQuota(target, delivery + "-other", second.reference(), true);
            f.bridge.settleQuota(target, delivery + "-other", second.reference(), false);
            assertFalse(f.bridge.reserveQuota(target, delivery + "-third", null).reserved());
        } finally {
            connection.destroy();
        }
    }

    private static void assertWritesBlocked(javax.sql.DataSource source) {
        try (var other = source.getConnection();
                var statement = other.createStatement()) {
            statement.execute("SET lock_timeout='150ms'");
            var rule = assertThrows(
                    java.sql.SQLException.class,
                    () -> statement.executeUpdate("UPDATE sys_notify_rule SET enabled=0 WHERE id=1"));
            assertEquals("55P03", rule.getSQLState());
            var template = assertThrows(
                    java.sql.SQLException.class,
                    () -> statement.executeUpdate("DELETE FROM sys_mail_template WHERE id=3"));
            assertEquals("55P03", template.getSQLState());
            var user = assertThrows(
                    java.sql.SQLException.class,
                    () -> statement.executeUpdate("UPDATE sys_user SET status=0 WHERE id=41"));
            assertEquals("55P03", user.getSQLState());
        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final JdbcTemplate jdbc;
        final TransactionTemplate tx;
        final HostJobNotificationBridge bridge;
        final javax.sql.DataSource source;
        final JdbcTemplate admin;
        final String schema;

        Fixture(StringRedisTemplate redis) throws Exception {
            this(redis, false);
        }

        Fixture(StringRedisTemplate redis, boolean postgres) throws Exception {
            if (postgres) {
                String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
                admin = new JdbcTemplate(
                        new org.springframework.jdbc.datasource.DriverManagerDataSource(url, "astral_audit", ""));
                schema = "notify_bridge_" + UUID.randomUUID().toString().replace("-", "");
                admin.execute(
                        String.format("CREATE SCHEMA %s", com.astral.common.util.SqlIdentifiers.requireSafe(schema)));
                source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        url + "?currentSchema=" + schema, "astral_audit", "");
            } else {
                var h2 = new JdbcDataSource();
                h2.setURL("jdbc:h2:mem:job_notify_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
                source = h2;
                admin = null;
                schema = null;
            }
            jdbc = new JdbcTemplate(source);
            var json = JsonMapper.builder().build();
            for (String table : List.of(
                    "sys_notify_rule",
                    "sys_notify_rule_channel",
                    "sys_notify_rule_recipient",
                    "sys_mail_template",
                    "sys_sms_template",
                    "sys_mail_account",
                    "sys_sms_provider",
                    "sys_notice",
                    "sys_user",
                    "sys_role",
                    "sys_user_role")) {
                var schema = json.readTree(
                        Files.readString(Path.of("../astral-schema/src/main/resources/schema/" + table + ".json")));
                var columns = new ArrayList<String>();
                for (var field : schema.path("fields")) {
                    columns.add(field.path("columnName").asString() + " "
                            + field.path("jdbcType").asString().replace("TINYINT", "SMALLINT")
                            + (field.path("isPrimaryKey").asBoolean(false) ? " PRIMARY KEY" : ""));
                }
                jdbc.execute(String.format(
                        "CREATE TABLE %s (%s)", SqlIdentifiers.requireSafe(table), String.join(",", columns)));
            }
            jdbc.execute(
                    "INSERT INTO sys_notify_rule(id,rule_name,event_code,enabled) VALUES(1,'Fixture','jobExecutionFailed',1)");
            jdbc.execute(
                    "INSERT INTO sys_notify_rule_channel(id,rule_id,channel,template_id,enabled,daily_limit,platform) VALUES(2,1,'INAPP',3,1,0,'web')");
            jdbc.update(
                    "INSERT INTO sys_mail_template(id,scene,channel,subject,content) VALUES(3,'jobExecutionFailed','INAPP',?,'Frozen body')",
                    "Failure ${reason}");
            jdbc.execute(
                    "INSERT INTO sys_notify_rule_recipient(id,channel_id,recipient_type,recipient_value) VALUES(4,2,'FIXED','41')");
            jdbc.execute("INSERT INTO sys_user(id,username,status,deleted,user_type) VALUES(41,'fixture',1,0,'ADMIN')");
            var config = new MybatisConfiguration();
            config.setEnvironment(new Environment("fixture", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            AtomicLong ids = new AtomicLong(1000);
            GlobalConfigUtils.setGlobalConfig(
                    config,
                    new GlobalConfig()
                            .setDbConfig(new GlobalConfig.DbConfig())
                            .setMetaObjectHandler(new MetaObjectHandler() {
                                @Override
                                public void insertFill(MetaObject object) {
                                    if (object.hasSetter("id") && object.getValue("id") == null)
                                        object.setValue("id", ids.incrementAndGet());
                                    if (object.hasSetter("createTime"))
                                        object.setValue("createTime", LocalDateTime.now());
                                    if (object.hasSetter("updateTime"))
                                        object.setValue("updateTime", LocalDateTime.now());
                                }

                                @Override
                                public void updateFill(MetaObject object) {
                                    // Fixture only inserts notices; no update fill is needed.
                                }
                            }));
            for (Class<?> mapper : List.of(
                    SysNotifyRuleMapper.class,
                    SysNotifyRuleChannelMapper.class,
                    SysNotifyRuleRecipientMapper.class,
                    SysMailTemplateMapper.class,
                    SysSmsTemplateMapper.class,
                    SysSmsProviderMapper.class,
                    SysSmsLogMapper.class,
                    UserMapper.class,
                    RoleMapper.class,
                    UserRoleMapper.class,
                    SysNoticeMapper.class)) config.addMapper(mapper);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            var channels = session.getMapper(SysNotifyRuleChannelMapper.class);
            var recipients = session.getMapper(SysNotifyRuleRecipientMapper.class);
            var mailTemplates = session.getMapper(SysMailTemplateMapper.class);
            var smsTemplates = session.getMapper(SysSmsTemplateMapper.class);
            var ruleService = new SysNotifyRuleServiceImpl(channels, recipients, mailTemplates, smsTemplates);
            ReflectionTestUtils.setField(ruleService, "baseMapper", session.getMapper(SysNotifyRuleMapper.class));
            var mail = new MailServiceImpl();
            var sms = new SmsServiceImpl(
                    List.of(new MockSmsProvider()),
                    session.getMapper(SysSmsProviderMapper.class),
                    smsTemplates,
                    session.getMapper(SysSmsLogMapper.class));
            var notices = session.getMapper(SysNoticeMapper.class);
            var publisher = new NotifyPublisher(
                    ruleService,
                    channels,
                    recipients,
                    mailTemplates,
                    smsTemplates,
                    session.getMapper(RoleMapper.class),
                    session.getMapper(UserRoleMapper.class),
                    session.getMapper(UserMapper.class),
                    mail,
                    sms,
                    new InappServiceImpl(notices, mailTemplates),
                    redis);
            var manager = new DataSourceTransactionManager(source);
            tx = new TransactionTemplate(manager);
            bridge = new HostJobNotificationBridge(publisher, jdbc, notices, mail, sms, redis, manager, json);
        }

        @Override
        public void close() {
            if (admin == null) jdbc.execute("SHUTDOWN");
            else
                admin.execute(String.format(
                        "DROP SCHEMA %s CASCADE", com.astral.common.util.SqlIdentifiers.requireSafe(schema)));
        }
    }
}
