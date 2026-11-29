package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.checkin.CheckinDtos.CookieEntry;
import com.astral.checkin.CheckinDtos.CookieImport;
import com.astral.checkin.CheckinDtos.DeviceFlowAvailability;
import com.astral.checkin.CheckinDtos.SameSite;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttempt;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CheckinBoundaryTest {

    private static final String ORIGIN = "https://signin.example.test";
    private static final String FIXTURE = "synthetic-fixture-value";
    private static final Instant NOW = Instant.parse("2026-11-19T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void headerImportPinsHostAndDoesNotLogValues() {
        CookieImport input = new CookieImport(ORIGIN, "sid=" + FIXTURE + "; theme=dark", null);
        var candidate = CheckinAuthPolicy.candidate(input, Set.of(ORIGIN), NOW);
        assertThat(candidate.entries()).allSatisfy(entry -> {
            assertThat(entry.domain()).isEqualTo("signin.example.test");
            assertThat(entry.path()).isEqualTo("/");
            assertThat(entry.hostOnly()).isTrue();
            assertThat(entry.secure()).isTrue();
        });
        assertThat(candidate.toString()).doesNotContain(FIXTURE);
        assertThat(input.toString()).doesNotContain(FIXTURE);
        assertThat(JSON.writeValueAsString(input)).doesNotContain(FIXTURE);
        assertThat(JSON.writeValueAsString(candidate.entries().getFirst())).doesNotContain(FIXTURE);
    }

    @Test
    void cookieCandidateKeepsDifferentPathsAndDropsExpiredAuxiliaryCookie() {
        var candidate = CheckinAuthPolicy.candidate(
                new CookieImport(
                        ORIGIN,
                        null,
                        List.of(
                                cookie("sid", "signin.example.test", "/", null),
                                cookie("sid", "signin.example.test", "/profile", null),
                                cookie("theme", "signin.example.test", "/", NOW))),
                Set.of(ORIGIN),
                NOW);
        assertThat(candidate.entries()).extracting(CookieEntry::path).containsExactly("/", "/profile");
    }

    @Test
    void cookieCandidateRejectsDifferentOriginDomainDuplicateOrHeaderInjection() {
        assertThatThrownBy(() -> CheckinAuthPolicy.candidate(
                        new CookieImport("https://other.example.test", "sid=" + FIXTURE, null), Set.of(ORIGIN), NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(FIXTURE);
        assertThatThrownBy(() -> CheckinAuthPolicy.candidate(
                        new CookieImport(ORIGIN, null, List.of(cookie("sid", "other.example.test", "/", null))),
                        Set.of(ORIGIN),
                        NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(FIXTURE);
        assertThatThrownBy(() -> CheckinAuthPolicy.candidate(
                        new CookieImport(ORIGIN, "sid=one; sid=two", null), Set.of(ORIGIN), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CheckinAuthPolicy.candidate(
                        new CookieImport(ORIGIN, "sid=" + FIXTURE + "\r\nX-Injected: x", null), Set.of(ORIGIN), NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(FIXTURE);
    }

    @Test
    void deviceFlowRequiresCapabilityBridgeRoutingAndTransportAndPinsVerificationOrigin() {
        assertThat(CheckinAuthPolicy.deviceFlow(true, true, false, true, true, false, false, true))
                .isEqualTo(DeviceFlowAvailability.MISSING_PROVIDER_CAPABILITY);
        assertThat(CheckinAuthPolicy.deviceFlow(true, true, true, true, false, false, false, true))
                .isEqualTo(DeviceFlowAvailability.MISSING_TARGET_BRIDGE);
        assertThat(CheckinAuthPolicy.deviceFlow(true, true, true, true, false, true, true, true))
                .isEqualTo(DeviceFlowAvailability.ROUTING_UNAVAILABLE);
        assertThat(CheckinAuthPolicy.deviceFlow(true, true, true, true, true, false, false, false))
                .isEqualTo(DeviceFlowAvailability.TRANSPORT_UNAVAILABLE);
        assertThat(CheckinAuthPolicy.deviceFlow(true, true, true, true, true, false, false, true))
                .isEqualTo(DeviceFlowAvailability.AVAILABLE);
        assertThat(CheckinAuthPolicy.deviceFlow(true, true, true, true, false, true, false, true))
                .isEqualTo(DeviceFlowAvailability.AVAILABLE);
        assertThat(CheckinAuthPolicy.verificationUri(ORIGIN + "/activate", Set.of(ORIGIN))
                        .getPath())
                .isEqualTo("/activate");
        assertThatThrownBy(() -> CheckinAuthPolicy.verificationUri(ORIGIN + ".other.test/activate", Set.of(ORIGIN)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CheckinAuthPolicy.verificationUri(
                        "https://signin.example.test@other.example.test/activate", Set.of(ORIGIN)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void projectionsExposeOnlySafeMetadata() {
        CheckinAccount account = new CheckinAccount();
        account.setId(9007199254740993L);
        account.setVersion(1);
        account.setCredentialVersion(4L);
        account.setLastVerifiedAt(LocalDateTime.of(2026, 11, 19, 0, 0));
        account.setCookieJarCipher(FIXTURE);
        account.setBrowserStorageCipher(FIXTURE);
        account.setAccessTokenCipher(FIXTURE);
        account.setRefreshTokenCipher(FIXTURE);
        account.setExtraSecretsCipher(FIXTURE);
        CheckinProvider provider = new CheckinProvider();
        provider.setVersion(1);
        provider.setClientSecretCipher(FIXTURE);
        provider.setTokenEndpoint(FIXTURE);
        CheckinAuthAttempt attempt = new CheckinAuthAttempt();
        attempt.setDeviceCodeCipher(FIXTURE);
        attempt.setUserCodeCipher(FIXTURE);
        attempt.setCandidateCredentialsCipher(FIXTURE);
        attempt.setVerificationUri(FIXTURE);
        var view = CheckinService.accountView(account);
        assertThat(view.id()).isEqualTo("9007199254740993");
        assertThat(view.credentialVersion()).isEqualTo("4");
        assertThat(view.lastVerifiedAt().toInstant()).isEqualTo(NOW);
        assertThat(view.hasCookie() && view.hasAccessToken() && view.hasRefreshToken())
                .isTrue();
        assertThat(CheckinService.providerView(provider).hasClientSecret()).isTrue();
        for (Object response :
                List.of(view, CheckinService.providerView(provider), CheckinService.attemptView(attempt))) {
            assertThat(JSON.writeValueAsString(response)).doesNotContain(FIXTURE, "Cipher", "verificationUri");
        }
    }

    @Test
    void schemaMatchesEntityFieldsAndSequenceFillContract() throws Exception {
        for (Class<?> row :
                List.of(CheckinSite.class, CheckinAccount.class, CheckinProvider.class, CheckinAuthAttempt.class)) {
            String table = row.getAnnotation(TableName.class).value();
            try (InputStream input = getClass().getResourceAsStream("/schema/" + table + ".json")) {
                assertThat(input).isNotNull();
                JsonNode schema = JSON.readTree(input);
                assertThat(schema.path("tableName").asString()).isEqualTo(table);
                Map<String, Field> fields = new LinkedHashMap<>();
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
                    }
                    if ("createTime".equals(field.getName())) {
                        assertThat(mapped.path("isAutoFill").asString()).isEqualTo("INSERT");
                        assertThat(field.getAnnotation(TableField.class).fill()).isEqualTo(FieldFill.INSERT);
                    }
                }
                assertThat(fields).isEmpty();
            }
        }
    }

    private static CookieEntry cookie(String name, String domain, String path, Instant expiry) {
        return new CookieEntry(name, FIXTURE, domain, path, true, true, true, SameSite.LAX, expiry);
    }
}
