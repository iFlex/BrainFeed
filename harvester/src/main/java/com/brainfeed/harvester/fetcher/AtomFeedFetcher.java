package com.brainfeed.harvester.fetcher;

import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.SourceRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;

/**
 * Atom feeds use the same Rome-based parsing as RSS.
 * Delegates to RssFeedFetcher.
 */
@Component
@RequiredArgsConstructor
public class AtomFeedFetcher implements SourceFetcher {

    private final RssFeedFetcher rssFeedFetcher;

    @Override
    public String supportedType() {
        return "ATOM";
    }

    @Override
    public List<CandidateArticle> fetch(SourceRecord source) throws IOException {
        return rssFeedFetcher.fetch(source);
    }
}
