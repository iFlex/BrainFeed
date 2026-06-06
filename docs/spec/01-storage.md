# Storage Specification

## Overview

Two complementary stores:

1. **PostgreSQL 16** — the index. Stores metadata, relationships, enrichment results, feed configuration, and user state. All components share this database. The schema is the primary integration contract between components.
2. **Filesystem store** — the knowledge base. Stores full article content as files, keyed by UUID. Survives a database rebuild. Content format is flexible per source type.

## Technology Choices

| Choice | Rationale |
|--------|-----------|
| PostgreSQL 16 | Full-text search, JSONB, LISTEN/NOTIFY, strong referential integrity, mature tooling |
| pgvector extension | Stores and queries article embeddings without a separate vector DB; HNSW indexes give fast approximate nearest-neighbour search |
| `tsvector` full-text | Built-in, avoids Elasticsearch for a personal-scale system |
| JSONB columns | Used for flexible config (source scraping rules, feed filter/rank parameters) without schema churn |
| Filesystem content store | Decouples raw knowledge from the operational DB; supports any file format and size; enables DB rebuild from files |

---

## File Storage

### Store Root

The store root is configured via environment variable `BRAINFEED_STORE_ROOT` (e.g. `/data/brainfeed-store`). All paths stored in the DB are **relative to this root**, so the store can be moved without a data migration.

### Path Scheme

```
{store_root}/articles/{YYYY}/{MM}/{DD}/{source_slug}/{uuid}.{ext}
```

Example:
```
/data/brainfeed-store/articles/2024/06/05/ars-technica/3fa7c821-49b2-4e10-a3d1-0c8f2e7b1d45.md
```

`source_slug` is derived from `sources.name`: lowercased, whitespace and special characters replaced with hyphens, consecutive hyphens collapsed (e.g. `Ars Technica` → `ars-technica`).

The date component uses `published_at` when available, falling back to `fetched_at` if `published_at` is null. The Harvester resolves the date before writing the file.

The UUID remains in the filename to guarantee uniqueness within a day — a source can publish multiple articles on the same date.

### Content Formats

| `content_format` | Extension | Use case |
|------------------|-----------|----------|
| `text/plain` | `.txt` | Extracted clean text from HTML sources |
| `text/markdown` | `.md` | Converted from HTML, preserves headings and structure |
| `text/html` | `.html` | Raw HTML, when re-extraction may be needed later |
| `application/pdf` | `.pdf` | arxiv papers, EU documents, whitepapers |
| `application/json` | `.json` | Structured API responses |

### Metadata Embedding

For `text/plain` and `text/markdown` files, a YAML frontmatter block is embedded at the top of the file so it is self-describing independently of the DB:

```yaml
---
id: 3fa7c821-49b2-4e10-a3d1-0c8f2e7b1d45
url: https://example.com/article
title: RISC-V Summit 2024 Recap
source: example.com
fetched_at: 2024-06-06T14:23:00Z
published_at: 2024-06-05T09:00:00Z
---

Article content here...
```

For `application/pdf` and `application/json` files, a companion sidecar is written alongside:

```
3fa7c821-49b2-4e10-a3d1-0c8f2e7b1d45.pdf
3fa7c821-49b2-4e10-a3d1-0c8f2e7b1d45.meta.json
```

### Revisions Path

When the Harvester detects a content change on an already-stored article, the previous version of the file is archived before the current file is overwritten:

```
{store_root}/revisions/{uuid}/v{n}.{ext}
```

Example — an article on its third version:
```
/data/brainfeed-store/articles/2024/06/05/ars-technica/3fa7c821-...-.md   ← current (v3)
/data/brainfeed-store/revisions/3fa7c821-.../v1.md                        ← original
/data/brainfeed-store/revisions/3fa7c821-.../v2.md                        ← first edit
```

The extension matches the article's `content_format`. The `revisions/` tree is keyed only by UUID — no date/source sharding — because revisions are accessed by article identity, not browsed by date.

### Write Order

**New article:**
1. Write file to `articles/` path
2. Insert `articles` row (`version = 1`, `content_hash` = SHA-256 of file)

**Updated article (hash mismatch):**
1. Copy current file to `revisions/{uuid}/v{n}.{ext}`
2. Insert `article_revisions` row with old `content_path`, `content_hash`, `title`, `version`
3. Overwrite file at the existing `articles/` path with new content
4. Update `articles` row: new `content_hash`, increment `version`, reset `parse_status = 'pending'`

If any step fails after step 1, the revision file is an orphan — recoverable on next fetch. The `articles` row is only updated after the revision is safely archived.

The store can be used to rebuild the DB index: scan all files, parse frontmatter or sidecar metadata, re-insert rows. This is the disaster recovery path.

---

## Schema

### `sources`

Configured sources the Harvester monitors.

```sql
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
```

`config` is type-specific:
- `HTML` sources: `{ "content_selector": "article.post", "title_selector": "h1" }`
- `API` sources: `{ "endpoint": "...", "api_key_env": "ARXIV_KEY", "params": {} }`
- RSS/ATOM: empty `{}`

---

### `articles`

Metadata for harvested articles. Written by the Harvester; full content lives on the filesystem.

```sql
CREATE TABLE articles (
    id             UUID        PRIMARY KEY,           -- generated by Harvester before any I/O
    source_id      BIGINT      NOT NULL REFERENCES sources(id),
    url            TEXT        NOT NULL,
    url_hash       TEXT        NOT NULL UNIQUE,       -- SHA-256 of normalised URL, dedup key
    title          TEXT,
    language       TEXT        NOT NULL DEFAULT 'en',  -- BCP 47 language tag, e.g. 'en', 'fr', 'de'
    published_at   TIMESTAMPTZ,
    fetched_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    content_path   TEXT        NOT NULL,              -- relative to BRAINFEED_STORE_ROOT
    content_hash   TEXT        NOT NULL,              -- SHA-256 of file content, change detection key
    content_format TEXT        NOT NULL CHECK (content_format IN (
                       'text/plain', 'text/markdown', 'text/html',
                       'application/pdf', 'application/json'
                   )),
    version        INTEGER     NOT NULL DEFAULT 1,
    parse_status   TEXT        NOT NULL DEFAULT 'pending'
                               CHECK (parse_status IN ('pending', 'parsed', 'failed')),
    parse_error    TEXT,
    search_vec     TSVECTOR                           -- populated by Enricher after file is processed
);

CREATE INDEX articles_source_id_idx    ON articles (source_id);
CREATE INDEX articles_published_at_idx ON articles (published_at DESC);
CREATE INDEX articles_parse_status_idx ON articles (parse_status) WHERE parse_status = 'pending';
CREATE INDEX articles_search_vec_idx   ON articles USING GIN (search_vec);
```

`url_hash` is the deduplication key. The Harvester computes SHA-256 of the URL after stripping tracking parameters before any I/O.

`search_vec` is a plain column, not generated. The Enricher populates it after reading and extracting text from the content file.

---

### `article_revisions`

Previous versions of articles whose content changed after initial harvest. The `articles` table always holds the current version; this table holds all prior versions.

```sql
CREATE TABLE article_revisions (
    id           BIGSERIAL   PRIMARY KEY,
    article_id   UUID        NOT NULL REFERENCES articles(id),
    version      INTEGER     NOT NULL,
    title        TEXT,
    content_path TEXT        NOT NULL,   -- path to archived revision file, relative to BRAINFEED_STORE_ROOT
    content_hash TEXT        NOT NULL,
    detected_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (article_id, version)
);

CREATE INDEX article_revisions_article_id_idx ON article_revisions (article_id);
```

`version` matches the `articles.version` value that was current at the time the revision was archived — so if `articles.version = 3`, revisions 1 and 2 are in this table.

---

### `enrichments`

NLP results produced by the Enricher. One row per article, created when enrichment starts.

```sql
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE enrichments (
    article_id         UUID        PRIMARY KEY REFERENCES articles(id),
    summary            TEXT,
    embedding          VECTOR(384),                  -- all-MiniLM-L6-v2; see Open Questions
    enrichment_status  TEXT        NOT NULL DEFAULT 'pending'
                                   CHECK (enrichment_status IN ('pending', 'enriched', 'failed')),
    enriched_at        TIMESTAMPTZ,
    enrichment_model   TEXT,                         -- e.g. 'all-MiniLM-L6-v2', 'ollama:mistral'
    error              TEXT
);

CREATE INDEX enrichments_status_idx ON enrichments (enrichment_status)
    WHERE enrichment_status = 'pending';

CREATE INDEX enrichments_embedding_idx ON enrichments
    USING hnsw (embedding vector_cosine_ops)
    WITH (m = 16, ef_construction = 64);
```

The Enricher picks up work by querying for `articles` with `parse_status = 'parsed'` that have no corresponding `enrichments` row, or where `enrichments.enrichment_status = 'pending'`.

---

### `authors`

Canonical author records, deduplicated across sources. One author can publish across many sources and appear with name variations.

```sql
CREATE TABLE authors (
    id              BIGSERIAL PRIMARY KEY,
    display_name    TEXT      NOT NULL,
    normalized_name TEXT      NOT NULL UNIQUE,   -- lowercased, whitespace-collapsed, for dedup
    aliases         TEXT[]    NOT NULL DEFAULT '{}',
    affiliation     TEXT,
    external_ids    JSONB     NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX authors_normalized_name_idx ON authors (normalized_name);
```

`external_ids` shape — all fields optional:
```json
{
  "orcid":   "0000-0002-1825-0097",
  "github":  "jsmith",
  "website": "https://jsmith.dev",
  "twitter": "jsmith"
}
```

`aliases` holds known name variations encountered during extraction (e.g. `["J. Smith", "John A. Smith"]`). The Enricher appends to this array when it encounters a new variation that fuzzy-matches an existing author. Definitive merging of ambiguous authors is manual.

---

### `article_authors`

Many-to-many: which authors are credited on which articles.

```sql
CREATE TABLE article_authors (
    article_id      UUID    NOT NULL REFERENCES articles(id),
    author_id       BIGINT  NOT NULL REFERENCES authors(id),
    name_as_credited TEXT   NOT NULL,    -- exact string as it appeared in the source
    position        INTEGER NOT NULL DEFAULT 1,  -- 1 = first/primary author
    PRIMARY KEY (article_id, author_id)
);

CREATE INDEX article_authors_author_id_idx ON article_authors (author_id);
```

`name_as_credited` preserves the raw attribution string before normalization, useful for auditing deduplication decisions. The `author_id` index enables longitudinal queries: "all articles by author X, ordered by `published_at`".

---

### `entities`

Canonical named entities extracted across all articles. Deduplicated by `(normalized_name, type)`.

```sql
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
```

`normalized_name` is lowercased and whitespace-collapsed. The Enricher upserts on `(normalized_name, type)`.

---

### `article_entities`

Many-to-many: which entities appear in which articles, with salience.

```sql
CREATE TABLE article_entities (
    article_id    UUID    NOT NULL REFERENCES articles(id),
    entity_id     BIGINT  NOT NULL REFERENCES entities(id),
    mention_count INTEGER NOT NULL DEFAULT 1,
    salience      FLOAT,                              -- 0.0–1.0, higher = more central to the article
    PRIMARY KEY (article_id, entity_id)
);

CREATE INDEX article_entities_entity_id_idx ON article_entities (entity_id);
```

The `entity_id` index enables longitudinal queries: "all articles mentioning entity X, ordered by `published_at`".

---

### `topics`

Hierarchical topic taxonomy. Pre-seeded with top-level topics; the Enricher assigns articles to leaf nodes.

```sql
CREATE TABLE topics (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT NOT NULL UNIQUE,
    slug        TEXT NOT NULL UNIQUE,
    parent_id   BIGINT REFERENCES topics(id),
    description TEXT
);
```

Example hierarchy:
```
Hardware
  └── CPUs
  └── GPUs
  └── Memory
Software
  └── Operating Systems
  └── Compilers
Research
  └── Machine Learning
  └── Biology
EU / Policy
  └── Digital Markets Act
  └── AI Act
```

---

### `article_topics`

Many-to-many: topic assignments per article with confidence score.

```sql
CREATE TABLE article_topics (
    article_id UUID   NOT NULL REFERENCES articles(id),
    topic_id   BIGINT NOT NULL REFERENCES topics(id),
    confidence FLOAT  NOT NULL DEFAULT 1.0,
    PRIMARY KEY (article_id, topic_id)
);

CREATE INDEX article_topics_topic_id_idx ON article_topics (topic_id);
```

---

### `feeds`

User-defined feed configurations.

```sql
CREATE TABLE feeds (
    id            BIGSERIAL   PRIMARY KEY,
    name          TEXT        NOT NULL,
    description   TEXT,
    filter_config JSONB       NOT NULL DEFAULT '{}',
    rank_config   JSONB       NOT NULL DEFAULT '{}',
    is_active       BOOLEAN     NOT NULL DEFAULT TRUE,
    last_opened_at  TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
```

`filter_config` shape:
```json
{
  "topic_ids":        [1, 5, 12],
  "source_ids":       [3, 7],
  "entity_ids":       [42],
  "keywords":         ["RISC-V", "open hardware"],
  "exclude_keywords": ["sponsored"]
}
```

`rank_config` shape:
```json
{
  "recency_weight":    0.4,
  "similarity_weight": 0.4,
  "rating_weight":     0.2,
  "source_boosts":     { "3": 1.5, "7": 0.8 },
  "max_age_days":      30
}
```

---

### `feed_items`

Computed membership of articles in feeds. Populated and refreshed by the Feed Engine.

```sql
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
```

---

### `ratings`

User feedback on articles. Both explicit (button press) and implicit (read behaviour) signals.

```sql
CREATE TABLE ratings (
    id              BIGSERIAL   PRIMARY KEY,
    article_id      UUID        NOT NULL REFERENCES articles(id),
    feed_id         BIGINT      REFERENCES feeds(id),
    explicit_rating TEXT        CHECK (explicit_rating IN ('up', 'down', 'save')),
    read_time_ms    INTEGER,                          -- time spent reading; NULL if not measured
    skipped         BOOLEAN     DEFAULT FALSE,
    rated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX ratings_article_id_idx ON ratings (article_id);
```

---

## Key Access Patterns

| Query | How |
|-------|-----|
| Fetch next sources to harvest | `SELECT * FROM sources WHERE is_active AND (last_fetched_at IS NULL OR last_fetched_at + (fetch_interval_minutes * interval '1 minute') <= NOW())` |
| Deduplicate before insert | `SELECT id FROM articles WHERE url_hash = $1` |
| Check for content change | `SELECT id, content_hash, version FROM articles WHERE url_hash = $1` |
| Fetch revision history | `SELECT version, title, content_path, detected_at FROM article_revisions WHERE article_id = $1 ORDER BY version` |
| Fetch articles pending enrichment | `SELECT a.id, a.content_path, a.content_format FROM articles a LEFT JOIN enrichments e ON e.article_id = a.id WHERE a.parse_status = 'parsed' AND e.article_id IS NULL LIMIT 50` |
| Load a feed (unread, ranked) | `SELECT fi.score, a.id, a.title, a.url, a.published_at FROM feed_items fi JOIN articles a ON a.id = fi.article_id WHERE fi.feed_id = $1 AND fi.is_read = FALSE ORDER BY fi.score DESC LIMIT 50` |
| Longitudinal author query | `SELECT a.published_at, a.title, a.url, aa.name_as_credited FROM articles a JOIN article_authors aa ON aa.article_id = a.id WHERE aa.author_id = $1 ORDER BY a.published_at` |
| Longitudinal entity query | `SELECT a.published_at, a.title, a.url FROM articles a JOIN article_entities ae ON ae.article_id = a.id WHERE ae.entity_id = $1 ORDER BY a.published_at` |
| Semantic similarity search | `SELECT article_id, embedding <=> $1 AS distance FROM enrichments ORDER BY distance LIMIT 20` |
| Full-text search | `SELECT id, title FROM articles WHERE search_vec @@ plainto_tsquery('english', $1) ORDER BY ts_rank(search_vec, plainto_tsquery('english', $1)) DESC` |

---

## Notification Contract

The Enricher subscribes to article inserts via PostgreSQL `LISTEN/NOTIFY` to avoid polling:

```sql
CREATE OR REPLACE FUNCTION notify_article_ready() RETURNS TRIGGER AS $$
BEGIN
    PERFORM pg_notify('article_ready', NEW.id::text);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER article_ready_trigger
    AFTER UPDATE OF parse_status ON articles
    FOR EACH ROW
    WHEN (NEW.parse_status = 'parsed')
    EXECUTE FUNCTION notify_article_ready();
```

The Enricher also polls for `pending` rows on startup and after a reconnect, to catch any notifications missed during downtime.

---

## Migration Strategy

Migrations are managed with **Flyway** (integrates with Spring Boot for the Harvester and API Backend). Files live in `db/migrations/`, named `V{version}__{description}.sql`.

The Python Enricher never runs migrations. The Harvester or API Backend must apply all migrations before the Enricher starts.

---

## Open Questions

- `VECTOR(384)` assumes `all-MiniLM-L6-v2`. Switching to a 768-dim model later requires an `ALTER COLUMN`, which rebuilds the HNSW index. Document the chosen model in the initial migration comment.
- The topic taxonomy is pre-seeded and user-managed. Should the Enricher be permitted to propose new leaf topics (written to a staging table for user approval), or is the taxonomy strictly manual?
