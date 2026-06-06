package com.brainfeed.harvester.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("brainfeed.harvester")
public record HarvesterProperties(
        int pollIntervalSeconds,
        int fetchThreadPoolSize,
        int httpTimeoutSeconds,
        int httpMaxRetries,
        String storeRoot
) {}
