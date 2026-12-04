package com.astral.system.notify;

import com.astral.common.constant.NoticeConstants;
import com.astral.dao.entity.SysMailAccount;
import com.astral.dao.entity.SysMailTemplate;
import com.astral.dao.entity.SysNotice;
import com.astral.dao.entity.SysNotifyRule;
import com.astral.dao.entity.SysNotifyRuleChannel;
import com.astral.dao.entity.SysNotifyRuleRecipient;
import com.astral.dao.entity.SysSmsProvider;
import com.astral.dao.entity.SysSmsTemplate;
import com.astral.dao.mapper.SysNoticeMapper;
import com.astral.job.api.JobNotificationBridge;
import com.astral.system.mail.MailService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.ObjectMapper;

/** Host notification adapter. The job consumer owns delivery receipts and their state transitions. */
@Service
public class HostJobNotificationBridge implements JobNotificationBridge {
    private static final int MAX_TARGETS = 1000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DefaultRedisScript<String> RESERVE = new DefaultRedisScript<>("""
            local state = redis.call('HGET', KEYS[1], 'state')
            if state == 'RESERVED' or state == 'CONSUMED' then
              return redis.call('HGET', KEYS[1], 'ref')
            end
            if not state and ARGV[4] == '1' then return '!MISSING' end
            if tonumber(ARGV[1]) <= 0 then return '!UNLIMITED' end
            local used = tonumber(redis.call('GET', KEYS[2]) or '0')
            if used >= tonumber(ARGV[1]) then return '' end
            local n = redis.call('INCR', KEYS[2])
            if n == 1 then redis.call('EXPIRE', KEYS[2], ARGV[2]) end
            local seq = redis.call('HINCRBY', KEYS[1], 'seq', 1)
            local ref = ARGV[3] .. ':' .. seq
            redis.call('HSET', KEYS[1], 'state', 'RESERVED', 'ref', ref, 'counter', KEYS[2])
            redis.call('PERSIST', KEYS[1])
            return ref
            """, String.class);
    private static final DefaultRedisScript<Long> SETTLE = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'ref') ~= ARGV[1] then return 0 end
            if redis.call('HGET', KEYS[1], 'state') ~= 'RESERVED' then return 0 end
            if ARGV[2] == 'RELEASED' then
              local counter = redis.call('HGET', KEYS[1], 'counter')
              local used = tonumber(redis.call('GET', counter) or '0')
              if used > 0 then redis.call('DECR', counter) end
            end
            redis.call('HSET', KEYS[1], 'state', ARGV[2])
            redis.call('EXPIRE', KEYS[1], 31622400)
            return 1
            """, Long.class);

    private final NotifyPublisher resolver;
    private final JdbcTemplate jdbc;
    private final SysNoticeMapper notices;
    private final MailService mail;
    private final SmsService sms;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;

    public HostJobNotificationBridge(
            NotifyPublisher resolver,
            JdbcTemplate jdbc,
            SysNoticeMapper notices,
            MailService mail,
            SmsService sms,
            StringRedisTemplate redis,
            PlatformTransactionManager manager,
            ObjectMapper json) {
        this.resolver = resolver;
        this.jdbc = jdbc;
        this.notices = notices;
        this.mail = mail;
        this.sms = sms;
        this.redis = redis;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.json = json;
    }

    private record Lane(
            SysNotifyRule rule,
            SysNotifyRuleChannel channel,
            Long templateId,
            List<SysNotifyRuleRecipient> recipients,
            List<String> resolved) {}

    private record Snapshot(
            int format,
            String eventCode,
            long ruleId,
            long channelId,
            String channel,
            String recipient,
            long templateId,
            Long providerId,
            String ruleRevision,
            String templateRevision,
            String subject,
            String content,
            String templateCode,
            String signName,
            Map<String, String> variables,
            String platform,
            String sender,
            String noticeType,
            int dailyLimit,
            String dailyLimitScope) {}

    @Override
    public List<Target> plan(String eventCode, Map<String, String> payload) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Notification planning must precede the outbox transaction");
        }
        NotifyEventDef event = NotifyEventRegistry.find(eventCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown notification event"));
        Map<String, String> variables = new TreeMap<>();
        for (String field : event.payloadFieldNames()) {
            String value = payload == null ? null : payload.get(field);
            if (value != null) variables.put(field, safeValue(field, value));
        }
        return transaction.execute(status -> freeze(event, Map.copyOf(variables)));
    }

    private List<Target> freeze(NotifyEventDef event, Map<String, String> variables) {
        List<SysNotifyRule> rules = rows(
                SysNotifyRule.class,
                "SELECT * FROM sys_notify_rule WHERE event_code=? AND enabled=1 ORDER BY id FOR UPDATE",
                event.code());
        List<Lane> lanes = new ArrayList<>();
        int total = 0;
        for (SysNotifyRule rule : rules) {
            for (SysNotifyRuleChannel channel : rows(
                    SysNotifyRuleChannel.class,
                    "SELECT * FROM sys_notify_rule_channel WHERE rule_id=? AND enabled=1 ORDER BY id",
                    rule.getId())) {
                if (!event.channels().contains(channel.getChannel())) continue;
                var recipients = recipients(channel.getId());
                var resolved = resolveBounded(channel, recipients, variables);
                total += resolved.size();
                if (total > MAX_TARGETS) throw new RecipientLimitException();
                if (!resolved.isEmpty())
                    lanes.add(new Lane(rule, channel, resolver.resolveTemplateId(rule, channel), recipients, resolved));
            }
        }
        // All planners take parent locks, then mail templates by ID, then SMS templates by ID.
        Map<Long, SysMailTemplate> mailTemplates = new LinkedHashMap<>();
        for (long id : lanes.stream()
                .filter(lane -> !NotifyChannel.SMS.equals(lane.channel().getChannel()))
                .mapToLong(Lane::templateId)
                .distinct()
                .sorted()
                .toArray()) {
            mailTemplates.put(
                    id, one(SysMailTemplate.class, "SELECT * FROM sys_mail_template WHERE id=? FOR UPDATE", id));
        }
        Map<Long, SysSmsTemplate> smsTemplates = new LinkedHashMap<>();
        for (long id : lanes.stream()
                .filter(lane -> NotifyChannel.SMS.equals(lane.channel().getChannel()))
                .mapToLong(Lane::templateId)
                .distinct()
                .sorted()
                .toArray()) {
            smsTemplates.put(id, one(SysSmsTemplate.class, "SELECT * FROM sys_sms_template WHERE id=? FOR UPDATE", id));
        }
        List<Target> targets = new ArrayList<>();
        for (Lane lane : lanes) {
            String channel = lane.channel().getChannel();
            Long providerId = null;
            String subject = null;
            String content = null;
            String templateCode = null;
            String signName = null;
            String templateRevision;
            if (NotifyChannel.SMS.equals(channel)) {
                SysSmsTemplate template = smsTemplates.get(lane.templateId());
                if (template == null || !event.code().equals(template.getEventCode()))
                    throw new IllegalStateException("TEMPLATE_UNAVAILABLE");
                var providers =
                        rows(SysSmsProvider.class, "SELECT * FROM sys_sms_provider WHERE enabled=1 ORDER BY id");
                if (!providers.isEmpty()) {
                    var provider = new WeightedCandidates<>(providers, SysSmsProvider::getWeight).next();
                    providerId = provider.getId();
                    signName = template.getSignName() == null
                                    || template.getSignName().isBlank()
                            ? provider.getSignName()
                            : template.getSignName();
                }
                templateCode = template.getProviderTemplateCode();
                templateRevision = digest(json.writeValueAsString(template));
            } else {
                SysMailTemplate template = mailTemplates.get(lane.templateId());
                if (!matches(template, event.code(), channel)) throw new IllegalStateException("TEMPLATE_UNAVAILABLE");
                subject = render(template.getSubject(), variables);
                content = render(template.getContent(), variables);
                templateRevision = digest(json.writeValueAsString(template));
                if (NotifyChannel.EMAIL.equals(channel)) {
                    var providers =
                            rows(SysMailAccount.class, "SELECT * FROM sys_mail_account WHERE enabled=1 ORDER BY id");
                    if (!providers.isEmpty())
                        providerId = new WeightedCandidates<>(providers, SysMailAccount::getWeight)
                                .next()
                                .getId();
                }
            }
            String revision = digest(
                    json.writeValueAsString(List.of(lane.rule(), lane.channel(), lane.recipients(), lane.resolved())));
            for (String recipient : lane.resolved()) {
                Snapshot snapshot = new Snapshot(
                        1,
                        event.code(),
                        lane.rule().getId(),
                        lane.channel().getId(),
                        channel,
                        recipient,
                        lane.templateId(),
                        providerId,
                        revision,
                        templateRevision,
                        subject,
                        content,
                        templateCode,
                        signName,
                        variables,
                        lane.channel().getPlatform(),
                        event.sender(),
                        event.noticeType() == null ? NoticeConstants.TYPE_ANNOUNCE : event.noticeType(),
                        lane.channel().getDailyLimit() == null
                                ? 0
                                : lane.channel().getDailyLimit(),
                        lane.channel().getDailyLimitScope());
                String key = digest(lane.rule().getId() + ":" + channel + ":" + recipient);
                targets.add(new Target(key, channel, json.writeValueAsString(snapshot)));
            }
        }
        return List.copyOf(targets);
    }

    @Override
    public boolean eligible(Target target) {
        Snapshot snapshot = snapshot(target);
        SysNotifyRule rule = one(SysNotifyRule.class, "SELECT * FROM sys_notify_rule WHERE id=?", snapshot.ruleId());
        SysNotifyRuleChannel channel = one(
                SysNotifyRuleChannel.class,
                "SELECT * FROM sys_notify_rule_channel WHERE rule_id=? AND channel=?",
                snapshot.ruleId(),
                snapshot.channel());
        if (rule == null
                || !Integer.valueOf(1).equals(rule.getEnabled())
                || !snapshot.eventCode().equals(rule.getEventCode())
                || channel == null
                || !Integer.valueOf(1).equals(channel.getEnabled())
                || !Objects.equals(channel.getRuleId(), rule.getId())
                || !snapshot.channel().equals(channel.getChannel())
                || (NotifyChannel.INAPP.equals(snapshot.channel())
                        && !Objects.equals(snapshot.platform(), channel.getPlatform()))) return false;
        boolean member = isCurrentRecipient(channel, recipients(channel.getId()), snapshot);
        if (!member) return false;
        if (NotifyChannel.SMS.equals(snapshot.channel())) {
            var template =
                    one(SysSmsTemplate.class, "SELECT * FROM sys_sms_template WHERE id=?", snapshot.templateId());
            return template != null
                    && Integer.valueOf(2).equals(template.getAuditStatus())
                    && snapshot.eventCode().equals(template.getEventCode())
                    && Objects.equals(snapshot.templateCode(), template.getProviderTemplateCode())
                    && enabled("sys_sms_provider", snapshot.providerId());
        }
        if (!matches(
                one(SysMailTemplate.class, "SELECT * FROM sys_mail_template WHERE id=?", snapshot.templateId()),
                snapshot.eventCode(),
                snapshot.channel())) return false;
        if (NotifyChannel.EMAIL.equals(snapshot.channel())) return enabled("sys_mail_account", snapshot.providerId());
        return jdbc.queryForObject(
                        "SELECT count(*) FROM sys_user WHERE id=? AND status=1 AND deleted=0",
                        Integer.class,
                        Long.parseLong(snapshot.recipient()))
                == 1;
    }

    @Override
    public Quota reserveQuota(Target target, String deliveryKey, String priorReference) {
        Snapshot snapshot = snapshot(target);
        var channel = one(
                SysNotifyRuleChannel.class,
                "SELECT * FROM sys_notify_rule_channel WHERE rule_id=? AND channel=?",
                snapshot.ruleId(),
                snapshot.channel());
        if (channel == null || !Integer.valueOf(1).equals(channel.getEnabled()))
            return new Quota(priorReference, false);
        int limit = channel.getDailyLimit() == null ? 0 : channel.getDailyLimit();
        ZonedDateTime now = ZonedDateTime.now();
        String day = now.format(DAY);
        String counter = "astral:notify:quota:" + snapshot.ruleId() + ":" + snapshot.channel() + ":"
                + ("GLOBAL".equalsIgnoreCase(channel.getDailyLimitScope()) ? "_" : snapshot.recipient()) + ":" + day;
        long ttl = Math.max(
                60,
                Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(now.getZone()))
                                .getSeconds()
                        + 60);
        String reference = redis.execute(
                RESERVE,
                List.of(reservationKey(deliveryKey), counter),
                Integer.toString(limit),
                Long.toString(ttl),
                "q1:" + day + ":" + digest(deliveryKey),
                priorReference == null ? "0" : "1");
        if (reference == null || "!MISSING".equals(reference)) throw new IllegalStateException("QUOTA_UNAVAILABLE");
        if ("!UNLIMITED".equals(reference)) return new Quota(null, true);
        return new Quota(reference.isEmpty() ? priorReference : reference, !reference.isEmpty());
    }

    @Override
    public void settleQuota(Target target, String deliveryKey, String reference, boolean consumed) {
        if (reference == null) return;
        snapshot(target);
        if (redis.execute(SETTLE, List.of(reservationKey(deliveryKey)), reference, consumed ? "CONSUMED" : "RELEASED")
                == null) {
            throw new IllegalStateException("QUOTA_UNAVAILABLE");
        }
    }

    @Override
    public SendResult sendOnce(Target target, String deliveryKey) {
        Snapshot snapshot = snapshot(target);
        boolean inapp = NotifyChannel.INAPP.equals(snapshot.channel());
        boolean active = TransactionSynchronizationManager.isActualTransactionActive();
        if (inapp != active)
            throw new IllegalStateException(
                    inapp
                            ? "INAPP receipt and notice require the caller transaction"
                            : "Remote notification must run outside a database transaction");
        if (inapp) {
            // Same parent order as planning and rule writers; hold authorization until receipt commit.
            jdbc.queryForList("SELECT id FROM sys_notify_rule WHERE id=? FOR UPDATE", snapshot.ruleId());
            jdbc.queryForList("SELECT id FROM sys_mail_template WHERE id=? FOR UPDATE", snapshot.templateId());
            jdbc.queryForList("SELECT id FROM sys_user WHERE id=? FOR UPDATE", Long.parseLong(snapshot.recipient()));
        }
        if (!eligible(target)) return new SendResult(Outcome.CONFIRMED_REJECTED, "AUTHORIZATION", null);
        if (NotifyChannel.EMAIL.equals(snapshot.channel()))
            return mail.sendOnce(
                    snapshot.providerId(), snapshot.recipient(), snapshot.subject(), snapshot.content(), deliveryKey);
        if (NotifyChannel.SMS.equals(snapshot.channel()))
            return sms.sendOnce(
                    snapshot.templateId(),
                    snapshot.providerId(),
                    snapshot.recipient(),
                    snapshot.templateCode(),
                    snapshot.signName(),
                    snapshot.variables(),
                    deliveryKey);
        SysNotice notice = new SysNotice();
        notice.setUserId(Long.parseLong(snapshot.recipient()));
        notice.setTitle(snapshot.subject());
        notice.setContent(snapshot.content());
        notice.setScene(snapshot.eventCode());
        notice.setSender(snapshot.sender());
        notice.setNoticeType(snapshot.noticeType());
        notice.setChannel(
                snapshot.platform() == null || snapshot.platform().isBlank()
                        ? NoticeConstants.CHANNEL_ALL
                        : snapshot.platform());
        notice.setDisplay(4L);
        notice.setIsShow(1L);
        notice.setIsTop(0L);
        notice.setAudience("ALL");
        notice.setUrl(snapshot.variables().get("detailUrl"));
        if (notices.insert(notice) != 1 || notice.getId() == null)
            throw new IllegalStateException("INAPP_INSERT_FAILED");
        return new SendResult(
                Outcome.CONFIRMED_SENT, "COMMITTED_WITH_RECEIPT", notice.getId().toString());
    }

    private Snapshot snapshot(Target target) {
        Snapshot result = json.readValue(target.snapshotJson(), Snapshot.class);
        if (result.format() != 1
                || !target.channel().equals(result.channel())
                || !target.key().equals(digest(result.ruleId() + ":" + result.channel() + ":" + result.recipient()))) {
            throw new IllegalArgumentException("Invalid notification snapshot");
        }
        return result;
    }

    private List<SysNotifyRuleRecipient> recipients(long channelId) {
        return rows(
                SysNotifyRuleRecipient.class,
                "SELECT * FROM sys_notify_rule_recipient WHERE channel_id=? ORDER BY id",
                channelId);
    }

    private List<String> resolveBounded(
            SysNotifyRuleChannel channel, List<SysNotifyRuleRecipient> recipients, Map<String, String> variables) {
        java.util.Set<String> values = new java.util.TreeSet<>();
        for (SysNotifyRuleRecipient recipient : recipients) {
            String type = Objects.requireNonNullElse(recipient.getRecipientType(), "FIXED")
                    .toUpperCase(Locale.ROOT);
            String value = recipient.getRecipientValue();
            if ("ROLE".equals(type)) {
                if (value == null || value.isBlank()) continue;
                List<String> expanded = roleRecipients(channel.getChannel(), value.trim());
                for (String expandedValue : expanded)
                    values.add(normalizeRecipient(channel.getChannel(), expandedValue));
            } else {
                if ("PAYLOAD_FIELD".equals(type)) value = value == null ? null : variables.get(value);
                if (value != null && !value.isBlank()) values.add(normalizeRecipient(channel.getChannel(), value));
            }
            if (values.size() > MAX_TARGETS) throw new RecipientLimitException();
        }
        return List.copyOf(values);
    }

    private boolean isCurrentRecipient(
            SysNotifyRuleChannel channel, List<SysNotifyRuleRecipient> recipients, Snapshot snapshot) {
        for (SysNotifyRuleRecipient recipient : recipients) {
            String type = Objects.requireNonNullElse(recipient.getRecipientType(), "FIXED")
                    .toUpperCase(Locale.ROOT);
            String value = recipient.getRecipientValue();
            if ("ROLE".equals(type)) {
                if (value == null || value.isBlank()) continue;
                if (roleRecipientMatches(channel.getChannel(), value.trim(), snapshot.recipient())) return true;
            } else {
                if ("PAYLOAD_FIELD".equals(type))
                    value = value == null ? null : snapshot.variables().get(value);
                if (value != null
                        && !value.isBlank()
                        && snapshot.recipient().equals(normalizeRecipient(channel.getChannel(), value))) return true;
            }
        }
        return false;
    }

    private List<String> roleRecipients(String channel, String roleCode) {
        return switch (channel) {
            case NotifyChannel.EMAIL -> jdbc.queryForList("""
                    SELECT DISTINCT TRIM(u.email) AS recipient
                    FROM sys_user u
                    JOIN sys_user_role ur ON ur.user_id=u.id
                    JOIN sys_role r ON r.id=ur.role_id
                    WHERE r.role_code=? AND u.status=1 AND u.deleted=0
                      AND TRIM(u.email) IS NOT NULL AND TRIM(u.email)<>''
                    ORDER BY recipient LIMIT ?
                    """, String.class, roleCode, MAX_TARGETS + 1);
            case NotifyChannel.SMS -> jdbc.queryForList("""
                    SELECT DISTINCT TRIM(u.phone) AS recipient
                    FROM sys_user u
                    JOIN sys_user_role ur ON ur.user_id=u.id
                    JOIN sys_role r ON r.id=ur.role_id
                    WHERE r.role_code=? AND u.status=1 AND u.deleted=0
                      AND TRIM(u.phone) IS NOT NULL AND TRIM(u.phone)<>''
                    ORDER BY recipient LIMIT ?
                    """, String.class, roleCode, MAX_TARGETS + 1);
            case NotifyChannel.INAPP -> jdbc.queryForList("""
                    SELECT DISTINCT CAST(u.id AS VARCHAR) AS recipient
                    FROM sys_user u
                    JOIN sys_user_role ur ON ur.user_id=u.id
                    JOIN sys_role r ON r.id=ur.role_id
                    WHERE r.role_code=? AND u.status=1 AND u.deleted=0
                      AND CAST(u.id AS VARCHAR) IS NOT NULL AND CAST(u.id AS VARCHAR)<>''
                    ORDER BY recipient LIMIT ?
                    """, String.class, roleCode, MAX_TARGETS + 1);
            default -> throw new IllegalArgumentException("Unknown notification channel");
        };
    }

    private boolean roleRecipientMatches(String channel, String roleCode, String recipient) {
        String sql = switch (channel) {
            case NotifyChannel.EMAIL -> """
                    SELECT 1 FROM sys_user u
                    JOIN sys_user_role ur ON ur.user_id=u.id
                    JOIN sys_role r ON r.id=ur.role_id
                    WHERE r.role_code=? AND u.status=1 AND u.deleted=0 AND TRIM(u.email)=?
                    LIMIT 1
                    """;
            case NotifyChannel.SMS -> """
                    SELECT 1 FROM sys_user u
                    JOIN sys_user_role ur ON ur.user_id=u.id
                    JOIN sys_role r ON r.id=ur.role_id
                    WHERE r.role_code=? AND u.status=1 AND u.deleted=0 AND TRIM(u.phone)=?
                    LIMIT 1
                    """;
            case NotifyChannel.INAPP -> """
                    SELECT 1 FROM sys_user u
                    JOIN sys_user_role ur ON ur.user_id=u.id
                    JOIN sys_role r ON r.id=ur.role_id
                    WHERE r.role_code=? AND u.status=1 AND u.deleted=0 AND CAST(u.id AS VARCHAR)=?
                    LIMIT 1
                    """;
            default -> throw new IllegalArgumentException("Unknown notification channel");
        };
        return !jdbc.queryForList(sql, Integer.class, roleCode, recipient).isEmpty();
    }

    private boolean enabled(String entity, Long id) {
        String sql = switch (entity) {
            case "sys_sms_provider" -> "SELECT count(*) FROM sys_sms_provider WHERE id=? AND enabled=1";
            case "sys_mail_account" -> "SELECT count(*) FROM sys_mail_account WHERE id=? AND enabled=1";
            default -> throw new IllegalArgumentException("Unknown notification provider");
        };
        return id != null && jdbc.queryForObject(sql, Integer.class, id) == 1;
    }

    private <T> List<T> rows(Class<T> type, String sql, Object... arguments) {
        return jdbc.query(sql, BeanPropertyRowMapper.newInstance(type), arguments);
    }

    private <T> T one(Class<T> type, String sql, Object... arguments) {
        List<T> values = rows(type, sql, arguments);
        return values.isEmpty() ? null : values.getFirst();
    }

    private static boolean matches(SysMailTemplate template, String event, String channel) {
        return template != null && channel.equals(template.getChannel()) && event.equals(template.getScene());
    }

    private static String normalizeRecipient(String channel, String value) {
        String trimmed = value.trim();
        return NotifyChannel.INAPP.equals(channel) ? Long.toString(Long.parseLong(trimmed)) : trimmed;
    }

    private static String render(String template, Map<String, String> variables) {
        String source = template == null ? "" : template;
        StringBuilder result = new StringBuilder(source.length());
        int cursor = 0;
        while (cursor < source.length()) {
            int start = source.indexOf("$" + "{", cursor);
            if (start < 0) break;
            int end = source.indexOf('}', start + 2);
            if (end < 0) break;
            result.append(source, cursor, start);
            String value = variables.get(source.substring(start + 2, end));
            if (value == null) result.append(source, start, end + 1);
            else result.append(HtmlUtils.htmlEscape(value));
            cursor = end + 1;
        }
        return result.append(source, cursor, source.length()).toString();
    }

    private static String safeValue(String field, String value) {
        if (value.length() > 16384) throw new IllegalArgumentException("Notification field too large");
        if ("detailUrl".equals(field)) {
            if (!value.startsWith("/dashboard/") || value.contains("?") || value.contains("#")) return "";
        }
        return value;
    }

    private static String reservationKey(String deliveryKey) {
        return "astral:notify:reservation:" + digest(deliveryKey);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
