package com.brainfeed.harvester.extractor;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class ContentExtractor {

    private static final List<String> CANDIDATE_SELECTORS = List.of(
            "article", "main", "[role=main]",
            ".post-content", ".entry-content", ".article-body",
            ".post-body", ".article-content", ".content-body"
    );

    private static final List<String> NOISE_SELECTORS = List.of(
            "nav", "header", "footer", "aside",
            ".sidebar", ".nav", ".menu", ".navigation",
            ".advertisement", ".ads", ".ad", ".cookie-banner",
            "script", "style", "noscript", "figure > figcaption"
    );

    public String extract(String html, Map<String, Object> sourceConfig) {
        Document doc = Jsoup.parse(html);

        // 1. Try configured selector
        String configuredSelector = (String) sourceConfig.get("content_selector");
        if (configuredSelector != null && !configuredSelector.isBlank()) {
            Elements elements = doc.select(configuredSelector);
            if (!elements.isEmpty()) {
                return cleanText(elements.text());
            }
        }

        // 2. Try common article selectors (require minimum content length to avoid nav hits)
        for (String selector : CANDIDATE_SELECTORS) {
            Elements elements = doc.select(selector);
            if (!elements.isEmpty()) {
                String text = cleanText(elements.first().text());
                if (text.length() > 200) {
                    return text;
                }
            }
        }

        // 3. Fallback: strip known noise elements and take body text
        NOISE_SELECTORS.forEach(doc::select);
        doc.select(String.join(", ", NOISE_SELECTORS)).remove();
        Element body = doc.body();
        return body != null ? cleanText(body.text()) : cleanText(doc.text());
    }

    private String cleanText(String text) {
        return text.replaceAll("\\s{3,}", "\n\n").strip();
    }
}
