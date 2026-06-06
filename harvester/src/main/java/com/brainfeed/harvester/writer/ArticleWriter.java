package com.brainfeed.harvester.writer;

import com.brainfeed.harvester.domain.CandidateArticle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.UUID;

@Component
@Slf4j
public class ArticleWriter {

    private static final Map<String, String> FORMAT_TO_EXT = Map.of(
            "text/plain", ".txt",
            "text/markdown", ".md",
            "text/html", ".html",
            "application/pdf", ".pdf",
            "application/json", ".json"
    );

    public Path resolvePath(String storeRoot, UUID id, String sourceName,
                             Instant date, String contentFormat) {
        ZonedDateTime zdt = date.atZone(ZoneOffset.UTC);
        String ext = FORMAT_TO_EXT.getOrDefault(contentFormat, ".txt");
        return Path.of(storeRoot, "articles",
                String.format("%04d", zdt.getYear()),
                String.format("%02d", zdt.getMonthValue()),
                String.format("%02d", zdt.getDayOfMonth()),
                toSlug(sourceName),
                id + ext);
    }

    public Path resolveRevisionPath(String storeRoot, UUID articleId, int version, String contentFormat) {
        String ext = FORMAT_TO_EXT.getOrDefault(contentFormat, ".txt");
        return Path.of(storeRoot, "revisions", articleId.toString(), "v" + version + ext);
    }

    public void writeTextArticle(Path path, UUID id, CandidateArticle candidate,
                                  int version, String extractedText) throws IOException {
        Files.createDirectories(path.getParent());
        String content = buildFrontmatter(id, candidate, version) + extractedText;
        Files.writeString(path, content);
    }

    public void archiveRevision(String storeRoot, Path currentPath, UUID articleId,
                                 int currentVersion, String contentFormat) throws IOException {
        Path revisionPath = resolveRevisionPath(storeRoot, articleId, currentVersion, contentFormat);
        Files.createDirectories(revisionPath.getParent());
        Files.copy(currentPath, revisionPath, StandardCopyOption.REPLACE_EXISTING);
        log.debug("Archived revision {} for article {}", currentVersion, articleId);
    }

    public String storeRelativePath(String storeRoot, Path absolutePath) {
        return Path.of(storeRoot).relativize(absolutePath).toString().replace('\\', '/');
    }

    private String buildFrontmatter(UUID id, CandidateArticle candidate, int version) {
        return "---\n" +
                "id: " + id + "\n" +
                "url: " + yamlStr(candidate.url()) + "\n" +
                "title: " + yamlStr(candidate.title()) + "\n" +
                "source: " + yamlStr(candidate.sourceName()) + "\n" +
                "language: " + candidate.language() + "\n" +
                "fetched_at: " + Instant.now() + "\n" +
                "published_at: " + (candidate.publishedAt() != null ? candidate.publishedAt() : "null") + "\n" +
                "version: " + version + "\n" +
                "---\n\n";
    }

    private String yamlStr(String value) {
        if (value == null) return "null";
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    public static String toSlug(String name) {
        return name.toLowerCase()
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
    }
}
