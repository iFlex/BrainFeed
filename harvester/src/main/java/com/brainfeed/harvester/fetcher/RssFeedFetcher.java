package com.brainfeed.harvester.fetcher;

import com.brainfeed.harvester.config.HarvesterProperties;
import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.SourceRecord;
import com.rometools.rome.feed.synd.SyndContent;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import com.rometools.rome.feed.synd.SyndPerson;
import com.rometools.rome.io.SyndFeedInput;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.xml.sax.InputSource;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class RssFeedFetcher implements SourceFetcher {

    private static final String USER_AGENT = "BrainFeed/1.0 (feed aggregator)";

    private final HttpClient httpClient;
    private final HarvesterProperties props;

    @Override
    public String supportedType() {
        return "RSS";
    }

    @Override
    public List<CandidateArticle> fetch(SourceRecord source) throws IOException {
        String feedXml = httpGet(source.url());

        SyndFeed feed;
        try {
            SyndFeedInput input = new SyndFeedInput();
            input.setAllowDoctypes(true);
            feed = input.build(new InputSource(new StringReader(feedXml)));
        } catch (Exception e) {
            throw new IOException("Failed to parse feed from " + source.url(), e);
        }

        String feedLanguage = feed.getLanguage() != null ? normaliseLanguage(feed.getLanguage()) : "en";
        boolean alwaysFetchFull = Boolean.TRUE.equals(source.config().get("fetch_full_content"));

        List<CandidateArticle> candidates = new ArrayList<>();
        for (SyndEntry entry : feed.getEntries()) {
            String url = entry.getLink();
            if (url == null || url.isBlank()) continue;

            String rawHtml = null;
            boolean needsContentFetch = true;

            if (!alwaysFetchFull) {
                // Prefer content:encoded / Atom <content> if available
                if (!entry.getContents().isEmpty()) {
                    rawHtml = entry.getContents().stream()
                            .filter(c -> "html".equals(c.getType()) || c.getType() == null)
                            .findFirst()
                            .map(SyndContent::getValue)
                            .orElse(null);
                    if (rawHtml != null) needsContentFetch = false;
                }
                // Fall back to description/summary
                if (rawHtml == null && entry.getDescription() != null) {
                    rawHtml = entry.getDescription().getValue();
                    // Description is usually just a summary — still fetch the full article
                }
            }

            candidates.add(new CandidateArticle(
                    source.id(),
                    source.name(),
                    url.strip(),
                    entry.getTitle() != null ? entry.getTitle().strip() : null,
                    extractAuthors(entry),
                    resolvePublishedAt(entry),
                    feedLanguage,
                    rawHtml,
                    needsContentFetch
            ));
        }
        return candidates;
    }

    public String httpGet(String url) throws IOException {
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
                log.warn("HTTP {} fetching {}, attempt {}/{}", response.statusCode(), url, attempt + 1, props.httpMaxRetries() + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching " + url, e);
            } catch (IOException e) {
                if (attempt == props.httpMaxRetries()) throw e;
                log.warn("Fetch error for {}, attempt {}/{}: {}", url, attempt + 1, props.httpMaxRetries() + 1, e.getMessage());
            }
        }
        throw new IOException("All retries exhausted for " + url);
    }

    private List<String> extractAuthors(SyndEntry entry) {
        if (!entry.getAuthors().isEmpty()) {
            return entry.getAuthors().stream()
                    .map(SyndPerson::getName)
                    .filter(name -> name != null && !name.isBlank())
                    .toList();
        }
        String singleAuthor = entry.getAuthor();
        return (singleAuthor != null && !singleAuthor.isBlank())
                ? List.of(singleAuthor)
                : List.of();
    }

    private Instant resolvePublishedAt(SyndEntry entry) {
        Date published = entry.getPublishedDate();
        if (published != null) return published.toInstant();
        Date updated = entry.getUpdatedDate();
        return updated != null ? updated.toInstant() : null;
    }

    private String normaliseLanguage(String lang) {
        // BCP 47: use the primary subtag, e.g. "en-US" -> "en"
        return lang.split("[-_]")[0].toLowerCase();
    }
}
