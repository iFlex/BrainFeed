package com.brainfeed.harvester.fetcher;

import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.SourceRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class HtmlSourceFetcher implements SourceFetcher {

    private static final int DEFAULT_MAX_LINKS = 20;

    private final RssFeedFetcher rssFeedFetcher;

    @Override
    public String supportedType() {
        return "HTML";
    }

    @Override
    public List<CandidateArticle> fetch(SourceRecord source) throws IOException {
        String html = rssFeedFetcher.httpGet(source.url());
        Document doc = Jsoup.parse(html, source.url());

        String linkSelector = (String) source.config().getOrDefault("link_selector", "a[href]");
        int maxLinks = ((Number) source.config().getOrDefault("max_links", DEFAULT_MAX_LINKS)).intValue();

        String baseHost = URI.create(source.url()).getHost();
        List<CandidateArticle> candidates = new ArrayList<>();

        for (Element link : doc.select(linkSelector)) {
            String href = link.absUrl("href");
            if (href.isBlank()) continue;

            // Stay on the same host
            try {
                String linkHost = URI.create(href).getHost();
                if (!baseHost.equals(linkHost)) continue;
            } catch (IllegalArgumentException e) {
                continue;
            }

            String title = link.text().strip();
            if (title.isBlank()) title = null;

            candidates.add(new CandidateArticle(
                    source.id(),
                    source.name(),
                    href,
                    title,
                    List.of(),
                    null,       // publishedAt unknown at link-discovery stage
                    "en",
                    null,       // rawHtml not yet fetched
                    true        // full content fetch required
            ));

            if (candidates.size() >= maxLinks) break;
        }

        log.debug("HtmlSourceFetcher found {} candidate links from {}", candidates.size(), source.url());
        return candidates;
    }
}
