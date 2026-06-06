package com.brainfeed.harvester.domain;

import java.time.Instant;
import java.util.List;

/**
 * Intermediate model produced by a SourceFetcher before deduplication and persistence.
 * rawHtml may be null if needsContentFetch is true — the ArticleProcessor fetches
 * the article URL before calling ContentExtractor.
 */
public record CandidateArticle(
        long sourceId,
        String sourceName,
        String url,
        String title,
        List<String> authors,
        Instant publishedAt,
        String language,
        String rawHtml,
        boolean needsContentFetch
) {}
