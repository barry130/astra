package com.astral.job.api.security;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JobCredentialProperties.class)
public class JobCredentialConfiguration {

    @Bean
    JobCredentialVault jobCredentialVault(JobCredentialProperties properties) {
        return new JobCredentialVault(properties.activeKeyId(), properties.keys());
    }
}
