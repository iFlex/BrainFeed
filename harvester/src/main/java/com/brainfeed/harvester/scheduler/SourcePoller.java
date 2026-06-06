package com.brainfeed.harvester.scheduler;

import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.SourceRecord;
import com.brainfeed.harvester.fetcher.FetchDispatcher;
import com.brainfeed.harvester.processor.ArticleProcessor;
import com.brainfeed.harvester.repository.SourceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

@Component
@RequiredArgsConstructor
@Slf4j
public class SourcePoller {

    private final SourceRepository sourceRepository;
    private final FetchDispatcher fetchDispatcher;
    private final ArticleProcessor articleProcessor;
    private final ExecutorService fetchExecutor;

    @Scheduled(fixedDelayString = "#{@harvesterProperties.pollIntervalSeconds() * 1000}",
               initialDelay = 5000)
    public void poll() {
        List<SourceRecord> dueSources = sourceRepository.findDueForFetch();
        if (dueSources.isEmpty()) return;

        log.info("Polling {} due source(s)", dueSources.size());

        List<CompletableFuture<Void>> futures = dueSources.stream()
                .map(source -> CompletableFuture
                        .runAsync(() -> fetchSource(source), fetchExecutor)
                        .whenComplete((v, ex) -> {
                            if (ex != null) log.error("Unhandled error processing source {}", source.name(), ex);
                            sourceRepository.updateLastFetchedAt(source.id(), Instant.now());
                        }))
                .toList();

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    }

    private void fetchSource(SourceRecord source) {
        log.debug("Fetching source: {} ({})", source.name(), source.url());
        List<CandidateArticle> candidates;
        try {
            candidates = fetchDispatcher.dispatch(source);
        } catch (IOException | UnsupportedOperationException e) {
            log.warn("Failed to fetch source {}: {}", source.name(), e.getMessage());
            return;
        }

        log.debug("Source {} yielded {} candidate(s)", source.name(), candidates.size());
        for (CandidateArticle candidate : candidates) {
            try {
                articleProcessor.process(candidate, source);
            } catch (Exception e) {
                log.error("Failed to process article {} from {}: {}", candidate.url(), source.name(), e.getMessage(), e);
            }
        }
    }
}
