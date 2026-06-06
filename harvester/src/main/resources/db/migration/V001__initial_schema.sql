-- BrainFeed initial schema
-- Requires pgvector extension: https://github.com/pgvector/pgvector
-- Install with: CREATE EXTENSION vector; (requires pgvector to be installed on the server)

CREATE EXTENSION IF NOT EXISTS vector;

-- ============================================================
-- Sources
-- ============================================================

CREATE TABLE sources (
    id                     BIGSERIAL   PRIMARY KEY,
    name                   TEXT        NOT NULL,
    url                    TEXT        NOT NULL UNIQUE,
    type                   TEXT        NOT NULL CHECK (type IN ('RSS', 'ATOM', 'HTML', 'API')),
    fetch_interval_minutes INTEGER     NOT NULL DEFAULT 60,
    last_fetched_at        TIMESTAMPTZ,
    is_active              BOOLEAN     NOT NULL DEFAULT TRUE,
    config                 JSONB       NOT NULL DEFAULT '{}',
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ============================================================
-- Articles
-- ============================================================

CREATE TABLE articles (
    id             UUID        PRIMARY KEY,
    source_id      BIGINT      NOT NULL REFERENCES sources(id),
    url            TEXT        NOT NULL,
    url_hash       TEXT        NOT NULL UNIQUE,
    title          TEXT,
    language       TEXT        NOT NULL DEFAULT 'en',
    published_at   TIMESTAMPTZ,
    fetched_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    content_path   TEXT        NOT NULL,
    content_hash   TEXT        NOT NULL,
    content_format TEXT        NOT NULL CHECK (content_format IN (
                       'text/plain', 'text/markdown', 'text/html',
                       'application/pdf', 'application/json'
                   )),
    version        INTEGER     NOT NULL DEFAULT 1,
    parse_status   TEXT        NOT NULL DEFAULT 'pending'
                               CHECK (parse_status IN ('pending', 'parsed', 'failed')),
    parse_error    TEXT,
    search_vec     TSVECTOR
);

CREATE INDEX articles_source_id_idx    ON articles (source_id);
CREATE INDEX articles_published_at_idx ON articles (published_at DESC);
CREATE INDEX articles_parse_status_idx ON articles (parse_status) WHERE parse_status = 'pending';
CREATE INDEX articles_search_vec_idx   ON articles USING GIN (search_vec);

-- ============================================================
-- Article revisions
-- ============================================================

CREATE TABLE article_revisions (
    id           BIGSERIAL   PRIMARY KEY,
    article_id   UUID        NOT NULL REFERENCES articles(id),
    version      INTEGER     NOT NULL,
    title        TEXT,
    content_path TEXT        NOT NULL,
    content_hash TEXT        NOT NULL,
    detected_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (article_id, version)
);

CREATE INDEX article_revisions_article_id_idx ON article_revisions (article_id);

-- ============================================================
-- Enrichments
-- ============================================================

CREATE TABLE enrichments (
    article_id         UUID        PRIMARY KEY REFERENCES articles(id),
    summary            TEXT,
    embedding          VECTOR(384),
    enrichment_status  TEXT        NOT NULL DEFAULT 'pending'
                                   CHECK (enrichment_status IN ('pending', 'enriched', 'failed')),
    enriched_at        TIMESTAMPTZ,
    enrichment_model   TEXT,
    error              TEXT
);

CREATE INDEX enrichments_status_idx ON enrichments (enrichment_status)
    WHERE enrichment_status = 'pending';

CREATE INDEX enrichments_embedding_idx ON enrichments
    USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);

-- ============================================================
-- Authors
-- ============================================================

CREATE TABLE authors (
    id              BIGSERIAL   PRIMARY KEY,
    display_name    TEXT        NOT NULL,
    normalized_name TEXT        NOT NULL UNIQUE,
    aliases         TEXT[]      NOT NULL DEFAULT '{}',
    affiliation     TEXT,
    external_ids    JSONB       NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX authors_normalized_name_idx ON authors (normalized_name);

CREATE TABLE article_authors (
    article_id       UUID    NOT NULL REFERENCES articles(id),
    author_id        BIGINT  NOT NULL REFERENCES authors(id),
    name_as_credited TEXT    NOT NULL,
    position         INTEGER NOT NULL DEFAULT 1,
    PRIMARY KEY (article_id, author_id)
);

CREATE INDEX article_authors_author_id_idx ON article_authors (author_id);

-- ============================================================
-- Entities
-- ============================================================

CREATE TABLE entities (
    id              BIGSERIAL PRIMARY KEY,
    name            TEXT NOT NULL,
    normalized_name TEXT NOT NULL,
    type            TEXT NOT NULL CHECK (type IN (
                        'PERSON', 'ORG', 'PRODUCT', 'TECHNOLOGY',
                        'CONCEPT', 'LOCATION', 'EVENT', 'OTHER'
                    )),
    UNIQUE (normalized_name, type)
);

CREATE INDEX entities_normalized_name_idx ON entities (normalized_name);

CREATE TABLE article_entities (
    article_id    UUID    NOT NULL REFERENCES articles(id),
    entity_id     BIGINT  NOT NULL REFERENCES entities(id),
    mention_count INTEGER NOT NULL DEFAULT 1,
    salience      FLOAT,
    PRIMARY KEY (article_id, entity_id)
);

CREATE INDEX article_entities_entity_id_idx ON article_entities (entity_id);

-- ============================================================
-- Topics
-- ============================================================

CREATE TABLE topics (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT NOT NULL UNIQUE,
    slug        TEXT NOT NULL UNIQUE,
    parent_id   BIGINT REFERENCES topics(id),
    description TEXT
);

CREATE TABLE article_topics (
    article_id UUID   NOT NULL REFERENCES articles(id),
    topic_id   BIGINT NOT NULL REFERENCES topics(id),
    confidence FLOAT  NOT NULL DEFAULT 1.0,
    PRIMARY KEY (article_id, topic_id)
);

CREATE INDEX article_topics_topic_id_idx ON article_topics (topic_id);

-- ============================================================
-- Feeds
-- ============================================================

CREATE TABLE feeds (
    id              BIGSERIAL   PRIMARY KEY,
    name            TEXT        NOT NULL,
    description     TEXT,
    filter_config   JSONB       NOT NULL DEFAULT '{}',
    rank_config     JSONB       NOT NULL DEFAULT '{}',
    is_active       BOOLEAN     NOT NULL DEFAULT TRUE,
    last_opened_at  TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE feed_items (
    id          BIGSERIAL   PRIMARY KEY,
    feed_id     BIGINT      NOT NULL REFERENCES feeds(id),
    article_id  UUID        NOT NULL REFERENCES articles(id),
    score       FLOAT       NOT NULL DEFAULT 0.0,
    computed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    is_read     BOOLEAN     NOT NULL DEFAULT FALSE,
    UNIQUE (feed_id, article_id)
);

CREATE INDEX feed_items_feed_score_idx ON feed_items (feed_id, score DESC)
    WHERE is_read = FALSE;

-- ============================================================
-- Ratings
-- ============================================================

CREATE TABLE ratings (
    id              BIGSERIAL   PRIMARY KEY,
    article_id      UUID        NOT NULL REFERENCES articles(id),
    feed_id         BIGINT      REFERENCES feeds(id),
    explicit_rating TEXT        CHECK (explicit_rating IN ('up', 'down', 'save')),
    read_time_ms    INTEGER,
    skipped         BOOLEAN     DEFAULT FALSE,
    rated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX ratings_article_id_idx ON ratings (article_id);

-- ============================================================
-- Notification trigger (Enricher LISTEN/NOTIFY)
-- ============================================================

CREATE OR REPLACE FUNCTION notify_article_ready() RETURNS TRIGGER AS $$
BEGIN
    PERFORM pg_notify('article_ready', NEW.id::text);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER article_ready_trigger
    AFTER INSERT OR UPDATE OF parse_status ON articles
    FOR EACH ROW
    WHEN (NEW.parse_status = 'parsed')
    EXECUTE FUNCTION notify_article_ready();
