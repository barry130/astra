package com.astral.checkin.crypto;

import com.astral.checkin.CheckinPlugin;
import com.astral.checkin.CheckinService.CredentialVault;
import com.astral.job.api.security.JobCredentialVault;
import org.springframework.stereotype.Component;

/** Adapts the host key ring to the check-in credential port and fixes its namespace. */
@Component
public final class CheckinCredentials implements CredentialVault {

    private final JobCredentialVault vault;

    public CheckinCredentials(JobCredentialVault vault) {
        this.vault = vault;
    }

    @Override
    public String seal(String namespace, long ownerId, String field, long secretRevision, String plaintext) {
        if (!CheckinPlugin.ID.equals(namespace)) {
            throw new IllegalArgumentException("Invalid check-in credential namespace");
        }
        return vault.seal(CheckinPlugin.ID, ownerId, field, secretRevision, plaintext);
    }
}
