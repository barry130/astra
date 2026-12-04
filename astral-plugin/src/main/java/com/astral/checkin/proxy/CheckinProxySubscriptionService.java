package com.astral.checkin.proxy;

import com.astral.checkin.CheckinPlugin;
import com.astral.checkin.CheckinSubscriptionDownloader;
import com.astral.checkin.proxy.CheckinProxyService.GroupInput;
import com.astral.checkin.proxy.CheckinProxyService.NodeInput;
import com.astral.common.exception.BusinessException;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.database.JobTransactionTemplate;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
public final class CheckinProxySubscriptionService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String URL_FIELD = "subscription_url_cipher";
    private static final String PREVIEW_FIELD = "subscription_preview_cipher";
    private final JdbcTemplate jdbc;
    private final CheckinProxyService proxies;
    private final JobCredentialVault vault;
    private final CheckinSubscriptionDownloader downloader;
    private final TransactionTemplate tx;

    public CheckinProxySubscriptionService(
            JdbcTemplate jdbc,
            CheckinProxyService proxies,
            JobCredentialVault vault,
            CheckinSubscriptionDownloader downloader,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.proxies = proxies;
        this.vault = vault;
        this.downloader = downloader;
        this.tx = new JobTransactionTemplate(transactions);
    }

    public Settings settings(long groupId) {
        proxies.groupSettings(groupId);
        GroupState state = group(groupId, false);
        return new Settings(state.version(), state.url() != null, state.updatedAt());
    }

    public Preview preview(long actor, long groupId, PreviewInput input) {
        authorize(actor, groupId);
        if (input == null) throw invalid("请填写订阅地址或内容");
        GroupState before = group(groupId, false);
        version(before, input.expectedVersion());
        String url;
        String content;
        if (input.content() != null) {
            if (input.url() != null || Boolean.TRUE.equals(input.useSaved())) throw invalid("请选择一种订阅来源");
            url = null;
            content = input.content();
        } else if (Boolean.TRUE.equals(input.useSaved())) {
            if (input.url() != null || before.url() == null) throw invalid("没有已保存的订阅地址");
            url = open(groupId, URL_FIELD, before.url());
            content = downloader.download(url);
        } else {
            url = CheckinSubscriptionDownloader.validateUrl(input.url());
            content = downloader.download(url);
        }
        List<ProxySubscriptionParser.Entry> entries = ProxySubscriptionParser.parse(content);
        String token = UUID.randomUUID().toString();
        Snapshot snapshot = new Snapshot(
                token, actor, before.version(), Instant.now().plusSeconds(600).getEpochSecond(), url, entries, null);
        String serialized = JSON.writeValueAsString(snapshot);
        if (serialized.getBytes(StandardCharsets.UTF_8).length > 900_000) throw invalid("节点配置过大，请拆分订阅");
        boolean hysteria2Available = XrayTunnel.hysteria2Available();
        return tx.execute(status -> {
            GroupState current = group(groupId, true);
            version(current, before.version());
            jdbc.update(
                    "UPDATE checkin_proxy_group SET subscription_preview_cipher=? WHERE id=?",
                    vault.seal(CheckinPlugin.ID, groupId, PREVIEW_FIELD, current.version(), serialized),
                    groupId);
            return new Preview(
                    token,
                    entries.stream()
                            .map(entry -> new PreviewNode(
                                    entry.name(),
                                    entry.scheme(),
                                    entry.host(),
                                    entry.port(),
                                    entry.reason() == null,
                                    entry.reason()))
                            .toList(),
                    XrayTunnel.available(),
                    hysteria2Available);
        });
    }

    public ImportResult apply(long actor, long groupId, ApplyInput input) {
        authorize(actor, groupId);
        if (input == null || input.token() == null || !input.token().matches("[a-f0-9-]{36}"))
            throw invalid("请重新获取订阅预览");
        return tx.execute(status -> {
            GroupState current = group(groupId, true);
            if (current.archived() || current.preview() == null) throw invalid("订阅预览已失效，请重新获取");
            Snapshot snapshot = JSON.readValue(open(groupId, PREVIEW_FIELD, current.preview()), Snapshot.class);
            if (!Objects.equals(snapshot.token(), input.token())
                    || snapshot.actor() != actor
                    || snapshot.expiresAt() < Instant.now().getEpochSecond()) {
                throw invalid("订阅预览已失效，请重新获取");
            }
            if (snapshot.result() != null) return snapshot.result();
            version(current, snapshot.version());
            List<ProxySubscriptionParser.Entry> supported = snapshot.entries().stream()
                    .filter(entry -> entry.reason() == null)
                    .toList();
            if (supported.isEmpty()) throw invalid("订阅中没有当前支持的可导入节点");
            var identities = new HashSet<String>();
            jdbc.query(
                    "SELECT id,scheme,host,port,username_cipher,password_cipher,protocol_config_cipher FROM checkin_proxy_node WHERE group_id=? AND archived_at IS NULL ORDER BY id",
                    rows -> {
                        long nodeId = rows.getLong("id");
                        identities.add(ProxySubscriptionParser.identity(new ProxySubscriptionParser.Entry(
                                "",
                                rows.getString("scheme"),
                                rows.getString("host"),
                                rows.getInt("port"),
                                open(nodeId, "username_cipher", rows.getString("username_cipher")),
                                open(nodeId, "password_cipher", rows.getString("password_cipher")),
                                open(nodeId, "protocol_config_cipher", rows.getString("protocol_config_cipher")),
                                null)));
                    },
                    groupId);
            int added = 0;
            for (var entry : supported) {
                if (!identities.add(ProxySubscriptionParser.identity(entry))) continue;
                proxies.createNode(
                        actor,
                        new NodeInput(
                                null,
                                Long.toString(groupId),
                                entry.scheme(),
                                entry.host(),
                                entry.port(),
                                1,
                                true,
                                entry.name(),
                                entry.username(),
                                entry.secret(),
                                null,
                                entry.proxyUri()));
                added++;
            }
            var updated = proxies.updateGroup(
                    actor, groupId, new GroupInput(current.version(), null, null, null, null, null, null, null));
            ImportResult result = new ImportResult(
                    added, supported.size() - added, snapshot.entries().size() - supported.size(), updated.version());
            Snapshot receipt = new Snapshot(
                    snapshot.token(), actor, updated.version(), snapshot.expiresAt(), null, List.of(), result);
            String urlCipher = snapshot.url() == null
                    ? current.url()
                    : vault.seal(CheckinPlugin.ID, groupId, URL_FIELD, updated.version(), snapshot.url());
            jdbc.update(
                    """
                    UPDATE checkin_proxy_group SET subscription_url_cipher=?,subscription_preview_cipher=?,subscription_updated_at=?
                    WHERE id=?
                    """,
                    urlCipher,
                    vault.seal(
                            CheckinPlugin.ID,
                            groupId,
                            PREVIEW_FIELD,
                            updated.version(),
                            JSON.writeValueAsString(receipt)),
                    LocalDateTime.now(ZoneOffset.UTC),
                    groupId);
            return result;
        });
    }

    public void clear(long actor, long groupId, int expectedVersion) {
        authorize(actor, groupId);
        tx.executeWithoutResult(status -> {
            GroupState state = group(groupId, true);
            version(state, expectedVersion);
            proxies.updateGroup(
                    actor, groupId, new GroupInput(expectedVersion, null, null, null, null, null, null, null));
            jdbc.update(
                    "UPDATE checkin_proxy_group SET subscription_url_cipher=NULL,subscription_preview_cipher=NULL,subscription_updated_at=NULL WHERE id=?",
                    groupId);
        });
    }

    private void authorize(long actor, long groupId) {
        if (actor <= 0) throw invalid("无效操作人");
        proxies.groupSettings(groupId);
    }

    private GroupState group(long groupId, boolean lock) {
        List<GroupState> rows = jdbc.query(
                lock ? """
                          SELECT version,archived_at,subscription_url_cipher,subscription_preview_cipher,
                                 subscription_updated_at
                          FROM checkin_proxy_group
                          WHERE id=? AND deleted_at IS NULL FOR UPDATE
                          """ : """
                          SELECT version,archived_at,subscription_url_cipher,subscription_preview_cipher,
                                 subscription_updated_at
                          FROM checkin_proxy_group
                          WHERE id=? AND deleted_at IS NULL
                          """,
                (row, number) -> new GroupState(
                        row.getInt("version"),
                        row.getObject("archived_at") != null,
                        row.getString(URL_FIELD),
                        row.getString(PREVIEW_FIELD),
                        row.getObject("subscription_updated_at", LocalDateTime.class)),
                groupId);
        if (rows.isEmpty()) throw invalid("代理分组不存在");
        return rows.getFirst();
    }

    private static void version(GroupState state, Integer expected) {
        if (state.archived() || expected == null || expected != state.version()) throw invalid("代理分组已变化，请刷新后重新获取订阅");
    }

    private String open(long id, String field, String value) {
        if (value == null) return null;
        try {
            return vault.open(CheckinPlugin.ID, id, field, value);
        } catch (RuntimeException exception) {
            throw invalid("订阅或节点凭据无法解密，请检查凭据密钥配置");
        }
    }

    private static BusinessException invalid(String message) {
        return BusinessException.of(message);
    }

    public record PreviewInput(
            Integer expectedVersion,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String url,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String content,

            Boolean useSaved) {
        @Override
        public String toString() {
            return "SubscriptionPreviewInput[redacted]";
        }
    }

    public record ApplyInput(String token) {}

    public record Settings(int version, boolean configured, LocalDateTime updatedAt) {}

    public record Preview(String token, List<PreviewNode> nodes, boolean vlessAvailable, boolean hysteria2Available) {}

    public record PreviewNode(
            String name, String scheme, String host, Integer port, boolean supported, String reason) {}

    public record ImportResult(int added, int skipped, int unsupported, int version) {}

    private record GroupState(int version, boolean archived, String url, String preview, LocalDateTime updatedAt) {
        @Override
        public String toString() {
            return "SubscriptionGroupState[redacted]";
        }
    }

    private record Snapshot(
            String token,
            long actor,
            int version,
            long expiresAt,
            String url,
            List<ProxySubscriptionParser.Entry> entries,
            ImportResult result) {
        @Override
        public String toString() {
            return "SubscriptionSnapshot[redacted]";
        }
    }
}
