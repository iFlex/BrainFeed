package com.brainfeed.harvester.processor;

import com.brainfeed.harvester.config.HarvesterProperties;
import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.ExistingArticle;
import com.brainfeed.harvester.domain.SourceRecord;
import com.brainfeed.harvester.extractor.ContentExtractor;
import com.brainfeed.harvester.repository.ArticleRepository;
import com.brainfeed.harvester.repository.AuthorRepository;
import com.brainfeed.harvester.writer.ArticleWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class ArticleProcessor {

    private static final String DEFAULT_CONTENT_FORMAT = "text/plain";
    private static final String USER_AGENT = "BrainFeed/1.0 (feed aggregator)";

    private final HttpClient httpClient;
    private final HarvesterProperties props;
    private final ContentExtractor contentExtractor;
    private final UrlNormalizer urlNormalizer;
    private final ArticleWriter articleWriter;
    private final ArticleRepository articleRepository;
    private final AuthorRepository authorRepository;

    public void process(CandidateArticle candidate, SourceRecord source) {
        String rawHtml = candidate.rawHtml();

        if (candidate.needsContentFetch()) {
            try {
                rawHtml = httpGet(candidate.url());
            } catch (IOException e) {
                log.warn("Failed to fetch content for {}: {}", candidate.url(), e.getMessage());
                return;
            }
        }

        if (rawHtml == null || rawHtml.isBlank()) {
            log.warn("No content available for {}", candidate.url());
            return;
        }

        String extractedText = contentExtractor.extract(rawHtml, source.config());
        if (extractedText.isBlank()) {
            log.warn("Content extraction yielded empty result for {}", candidate.url());
            return;
        }

        String normalisedUrl = urlNormalizer.normalise(candidate.url());
        String urlHash = urlNormalizer.hash(normalisedUrl);
        String contentHash = UrlNormalizer.sha256(extractedText);

        Optional<ExistingArticle> existing = articleRepository.findByUrlHash(urlHash);
        if (existing.isEmpty()) {
            insertNewArticle(candidate, source, extractedText, urlHash, contentHash);
        } else {
            ExistingArticle art = existing.get();
            if (!art.contentHash().equals(contentHash)) {
                updateChangedArticle(art, candidate, extractedText, contentHash);
            }
        }
    }

    private void insertNewArticle(CandidateArticle candidate, SourceRecord source,
                                  String extractedText, String urlHash, String contentHash) {
        UUID id = UUID.randomUUID();
        int version = 1;
        Instant fetchedAt = Instant.now();
        Instant dateForPath = candidate.publishedAt() != null ? candidate.publishedAt() : fetchedAt;

        Path filePath = articleWriter.resolvePath(
                props.storeRoot(), id, source.name(), dateForPath, DEFAULT_CONTENT_FORMAT);

        try {
            articleWriter.writeTextArticle(filePath, id, candidate, version, extractedText);
        } catch (IOException e) {
            log.error("Failed to write article file {}: {}", filePath, e.getMessage());
            return;
        }

        String contentPath = articleWriter.storeRelativePath(props.storeRoot(), filePath);
        articleRepository.insert(
                id, source.id(), candidate.url(), urlHash, candidate.title(),
                candidate.language(), candidate.publishedAt(), fetchedAt,
                contentPath, contentHash, DEFAULT_CONTENT_FORMAT, version);

        if (!candidate.authors().isEmpty()) {
            authorRepository.upsertAndLink(id, candidate.authors());
        }

        log.info("Stored new article [{}] {}", id, candidate.url());
    }

    private void updateChangedArticle(ExistingArticle existing, CandidateArticle candidate,
                                      String newText, String newContentHash) {
        Path currentPath = Path.of(props.storeRoot()).resolve(existing.contentPath());

        try {
            articleWriter.archiveRevision(
                    props.storeRoot(), currentPath, existing.id(),
                    existing.version(), existing.contentFormat());
        } catch (IOException e) {
            log.error("Failed to archive revision for article {}: {}", existing.id(), e.getMessage());
            return;
        }

        articleRepository.insertRevision(
                existing.id(), existing.version(), existing.title(),
                existing.contentPath(), existing.contentHash());

        int newVersion = existing.version() + 1;
        try {
            articleWriter.writeTextArticle(currentPath, existing.id(), candidate, newVersion, newText);
        } catch (IOException e) {
            log.error("Failed to overwrite article file {}: {}", currentPath, e.getMessage());
            return;
        }

        articleRepository.updateAfterRevision(
                existing.id(), existing.contentPath(), newContentHash,
                candidate.title(), newVersion);

        log.info("Updated article [{}] to version {} ({})", existing.id(), newVersion, candidate.url());
    }

    private String httpGet(String url) throws IOException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(props.httpTimeoutSeconds()))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();

        for (int attempt = 0; attempt <= props.httpMaxRetries(); attempt++) {
            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return response.body();
                }
                if (response.statusCode() >= 400 && response.statusCode() < 500) {
                    throw new IOException("HTTP " + response.statusCode() + " fetching " + url);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching " + url, e);
            } catch (IOException e) {
                if (attempt == props.httpMaxRetries()) throw e;
            }
        }
        throw new IOException("All retries exhausted for " + url);
    }
}
