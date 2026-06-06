package com.brainfeed.harvester.fetcher;

import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.SourceRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
@Slf4j
public class FetchDispatcher {

    private final Map<String, SourceFetcher> fetchers;

    public FetchDispatcher(List<SourceFetcher> fetchers) {
        this.fetchers = fetchers.stream()
                .collect(Collectors.toMap(SourceFetcher::supportedType, Function.identity()));
        log.info("Registered source fetchers: {}", this.fetchers.keySet());
    }

    public List<CandidateArticle> dispatch(SourceRecord source) throws IOException {
        SourceFetcher fetcher = fetchers.get(source.type());
        if (fetcher == null) {
            throw new UnsupportedOperationException("No fetcher registered for source type: " + source.type());
        }
        return fetcher.fetch(source);
    }
}
