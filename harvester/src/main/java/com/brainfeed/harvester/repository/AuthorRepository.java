package com.brainfeed.harvester.repository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
@Slf4j
public class AuthorRepository {

    private static final String FIND_BY_NORMALIZED = """
            SELECT id FROM authors WHERE normalized_name = :normalizedName
            """;

    private static final String INSERT_AUTHOR = """
            INSERT INTO authors (display_name, normalized_name, aliases)
            VALUES (:displayName, :normalizedName, ARRAY[]::text[])
            RETURNING id
            """;

    private static final String ADD_ALIAS = """
            UPDATE authors
            SET aliases = array_append(aliases, :alias)
            WHERE id = :id AND NOT (:alias = ANY(aliases))
            """;

    private static final String INSERT_ARTICLE_AUTHOR = """
            INSERT INTO article_authors (article_id, author_id, name_as_credited, position)
            VALUES (:articleId, :authorId, :nameAsCredited, :position)
            ON CONFLICT DO NOTHING
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public void upsertAndLink(UUID articleId, List<String> rawAuthorNames) {
        for (int i = 0; i < rawAuthorNames.size(); i++) {
            String rawName = rawAuthorNames.get(i).strip();
            if (rawName.isBlank()) continue;

            String normalizedName = normalize(rawName);
            long authorId = findOrCreate(rawName, normalizedName);

            jdbc.update(INSERT_ARTICLE_AUTHOR, new MapSqlParameterSource()
                    .addValue("articleId", articleId)
                    .addValue("authorId", authorId)
                    .addValue("nameAsCredited", rawName)
                    .addValue("position", i + 1));
        }
    }

    private long findOrCreate(String displayName, String normalizedName) {
        var results = jdbc.queryForList(FIND_BY_NORMALIZED,
                Map.of("normalizedName", normalizedName), Long.class);

        if (!results.isEmpty()) {
            long id = results.get(0);
            // Record the variation if the display name differs from what we know
            jdbc.update(ADD_ALIAS, new MapSqlParameterSource()
                    .addValue("id", id)
                    .addValue("alias", displayName));
            return id;
        }

        var keys = jdbc.queryForObject(INSERT_AUTHOR, new MapSqlParameterSource()
                .addValue("displayName", displayName)
                .addValue("normalizedName", normalizedName), Long.class);

        return keys != null ? keys : -1L;
    }

    private String normalize(String name) {
        // Parse "email@example.com (Full Name)" format common in RSS
        String cleaned = name.replaceAll("^[^(]*\\(([^)]+)\\).*$", "$1");
        if (cleaned.equals(name)) {
            // No parentheses — strip email addresses
            cleaned = name.replaceAll("[a-zA-Z0-9._%+\\-]+@[a-zA-Z0-9.\\-]+\\.[a-zA-Z]{2,}", "").strip();
        }
        return cleaned.toLowerCase().replaceAll("\\s+", " ").strip();
    }
}
