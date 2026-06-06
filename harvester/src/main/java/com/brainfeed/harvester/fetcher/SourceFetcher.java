package com.brainfeed.harvester.fetcher;

import com.brainfeed.harvester.domain.CandidateArticle;
import com.brainfeed.harvester.domain.SourceRecord;

import java.io.IOException;
import java.util.List;

public interface SourceFetcher {

    List<CandidateArticle> fetch(SourceRecord source) throws IOException;

    String supportedType();
}
