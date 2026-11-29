package com.astral.job.api.security;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Key material comes from deployment secrets bound to {@code astral.job.credentials.keys.<keyId>}. */
@ConfigurationProperties("astral.job.credentials")
public record JobCredentialProperties(
        String activeKeyId, @JsonIgnore Map<String, String> keys) {

    public JobCredentialProperties {
        keys = keys == null ? Map.of() : Map.copyOf(keys);
        activeKeyId = activeKeyId == null || activeKeyId.isBlank() ? null : activeKeyId;
    }

    @Override
    public String toString() {
        return "JobCredentialProperties[redacted]";
    }
}
