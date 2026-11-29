package com.astral.checkin.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.checkin.CheckinPlugin;
import com.astral.checkin.CheckinService.CredentialVault;
import com.astral.job.api.security.JobCredentialConfiguration;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.api.security.JobCredentialVault.Failure;
import com.astral.job.api.security.JobCredentialVault.VaultException;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class CheckinCredentialsTest {

    private static final long OWNER = 51L;
    private static final String FIELD = "candidate_credentials_cipher";
    private static final String FIXTURE = "synthetic-candidate";

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(JobCredentialConfiguration.class, CheckinCredentials.class);

    @Test
    void registeredPortSavesCandidateWithCheckinContext() {
        byte[] syntheticKey = new byte[32];
        syntheticKey[0] = 1;
        context.withPropertyValues(
                        "astral.job.credentials.active-key-id=demo",
                        "astral.job.credentials.keys.demo="
                                + Base64.getEncoder().encodeToString(syntheticKey))
                .run(configured -> {
                    CredentialVault port = configured.getBean(CredentialVault.class);
                    JobCredentialVault vault = configured.getBean(JobCredentialVault.class);
                    String stored = port.seal(CheckinPlugin.ID, OWNER, FIELD, 1, FIXTURE);
                    assertThat(vault.open(CheckinPlugin.ID, OWNER, FIELD, stored))
                            .isEqualTo(FIXTURE);
                    assertThatThrownBy(() -> port.seal("other", OWNER, FIELD, 1, FIXTURE))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("Invalid check-in credential namespace");
                });
    }

    @Test
    void registeredPortRejectsWritesWithNoDeploymentKey() {
        context.run(empty -> {
            CredentialVault port = empty.getBean(CredentialVault.class);
            assertThatThrownBy(() -> port.seal(CheckinPlugin.ID, OWNER, FIELD, 1, FIXTURE))
                    .isInstanceOfSatisfying(
                            VaultException.class,
                            error -> assertThat(error.reason()).isEqualTo(Failure.WRITE_KEY_UNAVAILABLE))
                    .hasMessage("Credential unavailable");
        });
    }
}
