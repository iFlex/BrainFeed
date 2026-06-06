package com.brainfeed.harvester.repository;

import com.brainfeed.harvester.domain.ExistingArticle;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class ArticleRepository {

    private static final String FIND_BY_URL_HASH = """
            SELECT id, url_hash, content_hash, content_path, content_format, title, version
            FROM articles
            WHERE url_hash = :urlHash
            """;

    private static final String INSERT = """
            INSERT INTO articles
                (id, source_id, url, url_hash, title, language, published_at, fetched_at,
                 content_path, content_hash, content_format, version, parse_status)
            VALUES
                (:id, :sourceId, :url, :urlHash, :title, :language, :publishedAt, :fetchedAt,
                 :contentPath, :contentHash, :contentFormat, :version, 'parsed')
            """;

    private static final String UPDATE_AFTER_REVISION = """
            UPDATE articles
            SET content_hash  = :contentHash,
                content_path  = :contentPath,
                version       = :version,
                title         = :title,
                parse_status  = 'pending',
                parse_error   = NULL
            WHERE id = :id
            """;

    private static final String INSERT_REVISION = """
            INSERT INTO article_revisions (article_id, version, title, content_path, content_hash, detected_at)
            VALUES (:articleId, :version, :title, :contentPath, :contentHash, NOW())
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public Optional<ExistingArticle> findByUrlHash(String urlHash) {
        var results = jdbc.query(FIND_BY_URL_HASH, Map.of("urlHash", urlHash), (rs, n) ->
                new ExistingArticle(
                        rs.getObject("id", UUID.class),
                        rs.getString("url_hash"),
                        rs.getString("content_hash"),
                        rs.getString("content_path"),
                        rs.getString("content_format"),
                        rs.getString("title"),
                        rs.getInt("version")
                ));
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    public void insert(UUID id, long sourceId, String url, String urlHash, String title,
                       String language, Instant publishedAt, Instant fetchedAt,
                       String contentPath, String contentHash, String contentFormat, int version) {
        jdbc.update(INSERT, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("sourceId", sourceId)
                .addValue("url", url)
                .addValue("urlHash", urlHash)
                .addValue("title", title)
                .addValue("language", language)
                .addValue("publishedAt", publishedAt != null ? Timestamp.from(publishedAt) : null)
                .addValue("fetchedAt", Timestamp.from(fetchedAt))
                .addValue("contentPath", contentPath)
                .addValue("contentHash", contentHash)
                .addValue("contentFormat", contentFormat)
                .addValue("version", version));
    }

    public void updateAfterRevision(UUID id, String newContentPath, String newContentHash,
                                    String newTitle, int newVersion) {
        jdbc.update(UPDATE_AFTER_REVISION, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("contentPath", newContentPath)
                .addValue("contentHash", newContentHash)
                .addValue("title", newTitle)
                .addValue("version", newVersion));
    }

    public void insertRevision(UUID articleId, int version, String title,
                                String contentPath, String contentHash) {
        jdbc.update(INSERT_REVISION, new MapSqlParameterSource()
                .addValue("articleId", articleId)
                .addValue("version", version)
                .addValue("title", title)
                .addValue("contentPath", contentPath)
                .addValue("contentHash", contentHash));
    }
}
