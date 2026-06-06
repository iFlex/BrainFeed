package com.brainfeed.harvester.repository;

import com.brainfeed.harvester.domain.SourceRecord;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Repository
@RequiredArgsConstructor
@Slf4j
public class SourceRepository {

    private static final String FIND_DUE = """
            SELECT id, name, url, type, fetch_interval_minutes, last_fetched_at, is_active, config::text
            FROM sources
            WHERE is_active = true
              AND (last_fetched_at IS NULL
                   OR last_fetched_at + (fetch_interval_minutes * INTERVAL '1 minute') <= NOW())
            ORDER BY COALESCE(last_fetched_at, '1970-01-01'::timestamptz)
            """;

    private static final String UPDATE_LAST_FETCHED = """
            UPDATE sources SET last_fetched_at = :fetchedAt WHERE id = :id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public List<SourceRecord> findDueForFetch() {
        return jdbc.query(FIND_DUE, Collections.emptyMap(), (rs, n) -> new SourceRecord(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("url"),
                rs.getString("type"),
                rs.getInt("fetch_interval_minutes"),
                toInstant(rs.getTimestamp("last_fetched_at")),
                rs.getBoolean("is_active"),
                parseConfig(rs.getString("config"))
        ));
    }

    public void updateLastFetchedAt(long sourceId, Instant fetchedAt) {
        jdbc.update(UPDATE_LAST_FETCHED, new MapSqlParameterSource()
                .addValue("id", sourceId)
                .addValue("fetchedAt", Timestamp.from(fetchedAt)));
    }

    private Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseConfig(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("Failed to parse source config JSON: {}", json, e);
            return Collections.emptyMap();
        }
    }
}
