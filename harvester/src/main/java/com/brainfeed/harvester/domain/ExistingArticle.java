package com.brainfeed.harvester.domain;

import java.util.UUID;

/**
 * Minimal projection of the articles table used for deduplication and change detection.
 */
public record ExistingArticle(
        UUID id,
        String urlHash,
        String contentHash,
        String contentPath,
        String contentFormat,
        String title,
        int version
) {}
