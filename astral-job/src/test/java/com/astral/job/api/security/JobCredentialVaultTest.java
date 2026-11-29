package com.astral.job.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.job.api.security.JobCredentialVault.Failure;
import com.astral.job.api.security.JobCredentialVault.VaultException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class JobCredentialVaultTest {

    private static final String NAMESPACE = "checkin";
    private static final long OWNER = 73L;
    private static final String FIELD = "cookie_jar_cipher";
    private static final String FIXTURE = "synthetic credential ✓";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void sealAuthenticatesContentWithFreshNonceAndExplicitVersions() {
        JobCredentialVault vault = ring("first");
        String a = vault.seal(NAMESPACE, OWNER, FIELD, 4, FIXTURE);
        String b = vault.seal(NAMESPACE, OWNER, FIELD, 4, FIXTURE);
        ObjectNode envelope = envelope(a);
        assertThat(a).doesNotContain(FIXTURE);
        assertThat(vault.open(NAMESPACE, OWNER, FIELD, a)).isEqualTo(FIXTURE);
        assertThat(vault.open(NAMESPACE, OWNER, FIELD, b)).isEqualTo(FIXTURE);
        assertThat(envelope.get("version").asInt()).isEqualTo(1);
        assertThat(envelope.get("aadVersion").asInt()).isEqualTo(1);
        assertThat(envelope.get("keyId").asString()).isEqualTo("first");
        assertThat(envelope.get("secretRevision").asLong()).isEqualTo(4);
        assertThat(decoded(envelope, "nonce")).hasSize(12).isNotEqualTo(decoded(envelope(b), "nonce"));
        assertThat(decoded(envelope, "tag")).hasSize(16);
    }

    @Test
    void wrongNamespaceOwnerFieldRevisionKeyIdAndTagCannotAuthenticate() {
        // The two key IDs deliberately share the same synthetic bytes to prove the ID itself is authenticated.
        JobCredentialVault vault =
                new JobCredentialVault("first", Map.of("first", key((byte) 1), "alias", key((byte) 1)));
        String sealed = vault.seal(NAMESPACE, OWNER, FIELD, 4, FIXTURE);
        fails(Failure.AUTHENTICATION_FAILED, () -> vault.open("other", OWNER, FIELD, sealed));
        fails(Failure.AUTHENTICATION_FAILED, () -> vault.open(NAMESPACE, OWNER + 1, FIELD, sealed));
        fails(Failure.AUTHENTICATION_FAILED, () -> vault.open(NAMESPACE, OWNER, "access_token_cipher", sealed));
        fails(
                Failure.AUTHENTICATION_FAILED,
                () -> vault.open(
                        NAMESPACE,
                        OWNER,
                        FIELD,
                        envelope(sealed).put("secretRevision", 5).toString()));
        fails(
                Failure.AUTHENTICATION_FAILED,
                () -> vault.open(
                        NAMESPACE,
                        OWNER,
                        FIELD,
                        envelope(sealed).put("keyId", "alias").toString()));
        ObjectNode modified = envelope(sealed);
        byte[] tag = decoded(modified, "tag");
        tag[0] ^= 1;
        modified.put("tag", Base64.getUrlEncoder().withoutPadding().encodeToString(tag));
        fails(Failure.AUTHENTICATION_FAILED, () -> vault.open(NAMESPACE, OWNER, FIELD, modified.toString()));
    }

    @Test
    void rotationVerifiesAndKeepsTheFieldRevisionAndSupportsOtherOldFields() {
        JobCredentialVault before = ring("first");
        JobCredentialVault after = ring("second");
        String original = before.seal(NAMESPACE, OWNER, FIELD, 4, FIXTURE);
        String unchanged = before.seal(NAMESPACE, OWNER, "refresh_token_cipher", 2, FIXTURE);
        String rotated = after.rotate(NAMESPACE, OWNER, FIELD, original);
        assertThat(envelope(rotated).get("keyId").asString()).isEqualTo("second");
        assertThat(envelope(rotated).get("secretRevision").asLong()).isEqualTo(4);
        assertThat(after.open(NAMESPACE, OWNER, FIELD, rotated)).isEqualTo(FIXTURE);
        assertThat(after.open(NAMESPACE, OWNER, "refresh_token_cipher", unchanged))
                .isEqualTo(FIXTURE);
        assertThat(after.rotate(NAMESPACE, OWNER, FIELD, rotated)).isEqualTo(rotated);
        JobCredentialVault retired = new JobCredentialVault("second", Map.of("second", key((byte) 2)));
        fails(Failure.READ_KEY_UNAVAILABLE, () -> retired.open(NAMESPACE, OWNER, FIELD, original));
        assertThat(retired.open(NAMESPACE, OWNER, FIELD, rotated)).isEqualTo(FIXTURE);
    }

    @Test
    void missingWriteKeyAllowsOpeningConfiguredOldKeyAndMalformedEnvelopeIsDistinct() {
        String sealed = ring("first").seal(NAMESPACE, OWNER, FIELD, 4, FIXTURE);
        JobCredentialVault readOnly = new JobCredentialVault("missing", Map.of("first", key((byte) 1)));
        assertThat(readOnly.canSeal()).isFalse();
        assertThat(readOnly.open(NAMESPACE, OWNER, FIELD, sealed)).isEqualTo(FIXTURE);
        fails(Failure.WRITE_KEY_UNAVAILABLE, () -> readOnly.seal(NAMESPACE, OWNER, FIELD, 5, FIXTURE));
        fails(Failure.WRITE_KEY_UNAVAILABLE, () -> readOnly.rotate(NAMESPACE, OWNER, FIELD, sealed));
        fails(Failure.INVALID_ENVELOPE, () -> readOnly.open(NAMESPACE, OWNER, FIELD, "v1:" + FIXTURE));
        fails(Failure.INVALID_ENVELOPE, () -> readOnly.open(NAMESPACE, OWNER, FIELD, sealed + " {}"));
        fails(
                Failure.INVALID_ENVELOPE,
                () -> readOnly.open(NAMESPACE, OWNER, FIELD, "{\"version\":1," + sealed.substring(1)));
        fails(
                Failure.INVALID_ENVELOPE,
                () -> readOnly.open(
                        NAMESPACE,
                        OWNER,
                        FIELD,
                        envelope(sealed).put("aadVersion", 2).toString()));
    }

    @Test
    void configurationBindsExternalKeyRingAndMissingRingLeavesWritesUnavailable() {
        ApplicationContextRunner context =
                new ApplicationContextRunner().withUserConfiguration(JobCredentialConfiguration.class);
        context.run(empty ->
                assertThat(empty.getBean(JobCredentialVault.class).canSeal()).isFalse());
        context.withPropertyValues(
                        "astral.job.credentials.active-key-id=first",
                        "astral.job.credentials.keys.first=" + key((byte) 1))
                .run(configured -> {
                    JobCredentialVault vault = configured.getBean(JobCredentialVault.class);
                    assertThat(vault.canSeal()).isTrue();
                    assertThat(vault.open(NAMESPACE, OWNER, FIELD, vault.seal(NAMESPACE, OWNER, FIELD, 1, FIXTURE)))
                            .isEqualTo(FIXTURE);
                    JobCredentialProperties properties = configured.getBean(JobCredentialProperties.class);
                    assertThat(properties.toString()).doesNotContain(key((byte) 1));
                    assertThat(JSON.writeValueAsString(properties)).doesNotContain(key((byte) 1));
                });
    }

    @Test
    void badKeyMaterialFailsWithSafeConfigurationError() {
        assertThatThrownBy(() -> new JobCredentialVault("first", Map.of("first", FIXTURE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid job credential key ring configuration");
    }

    private static JobCredentialVault ring(String active) {
        return new JobCredentialVault(active, Map.of("first", key((byte) 1), "second", key((byte) 2)));
    }

    private static ObjectNode envelope(String sealed) {
        return (ObjectNode) JSON.readTree(sealed);
    }

    private static byte[] decoded(ObjectNode envelope, String field) {
        return Base64.getUrlDecoder().decode(envelope.get(field).asString());
    }

    private static String key(byte marker) {
        byte[] material = new byte[32];
        Arrays.fill(material, marker);
        return Base64.getEncoder().encodeToString(material);
    }

    private static void fails(Failure reason, Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        VaultException.class, ex -> assertThat(ex.reason()).isEqualTo(reason))
                .hasMessage("Credential unavailable")
                .hasNoCause();
    }
}
