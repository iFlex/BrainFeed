package com.brainfeed.harvester.domain;

import java.time.Instant;
import java.util.Map;

public record SourceRecord(
        long id,
        String name,
        String url,
        String type,
        int fetchIntervalMinutes,
        Instant lastFetchedAt,
        boolean isActive,
        Map<String, Object> config
) {}
