# Harvester Specification

## Overview

The Harvester is a Java/Spring Boot application responsible for monitoring configured sources, fetching new and updated content, extracting clean article text, and persisting articles to the filesystem and database. It is the only component that writes to the filesystem store and the only component that writes to the `articles`, `article_revisions`, and `sources` tables.

It runs on the same local machine as the Enricher. The Display and API Backend run separately.

---

## Technology Choices

| Choice | Rationale |
|--------|-----------|
| Java 21 + Spring Boot 3 | User's primary language; virtual threads available for I/O-heavy fetch workload |
| Spring `@Scheduled` | Sufficient for polling sources on a fixed rate; Quartz and Spring Batch are overkill at this scale |
| Rome | De-facto standard Java library for RSS and Atom parsing |
| jsoup | HTML parsing and CSS selector-based content extraction |
| Boilerpipe | Fallback full-content extraction from HTML when no CSS selector is configured |
| Apache HttpClient 5 | Mature, configurable HTTP client; supports per-host timeouts and connection pooling |
| jOOQ | Type-safe SQL for the DB operations in this component; preferred over JPA for its explicitness |
| Flyway | Manages DB migrations; runs on Harvester startup before the scheduler starts |
| Jackson | YAML frontmatter serialisation for text/markdown files |

---

## Processing Pipeline

```
SourcePoller (every 60s)
  └── queries sources due for fetch
        └── for each source → FetchWorker (virtual thread pool)
              ├── RssFeedFetcher      (type = RSS, ATOM)
              ├── HtmlSourceFetcher   (type = HTML)
              └── ApiSourceFetcher    (type = API)
                    └── returns List<CandidateArticle>
                          └── ArticleProcessor
                                ├── normalise + hash URL
                                ├── deduplicate against DB
                                ├── extract full content
                                ├── hash content
                                ├── detect change vs existing
                                └── ArticleWriter
                                      ├── write file to filesystem
                                      └── upsert DB row
```

---

## Components

### SourcePoller

Runs every 60 seconds. Queries:

```sql
SELECT * FROM sources
WHERE is_active = TRUE
  AND (last_fetched_at IS NULL
       OR last_fetched_at + (fetch_interval_minutes * interval '1 minute') <= NOW())
```

Submits each due source to the `FetchWorker` thread pool. Updates `sources.last_fetched_at` after the fetch completes (success or failure).

The thread pool is sized to the number of sources (bounded, e.g. max 20 concurrent fetches). Each fetch is isolated — a failure in one source does not affect others.

---

### RssFeedFetcher

Handles `type = RSS` and `type = ATOM` sources using Rome.

For each entry in the parsed feed:
1. Use `<content:encoded>` (RSS) or `<content>` (Atom) if present — these contain the full article body.
2. If only a summary is present, record the entry URL for full-content fetch (see **Content Fetching** below).
3. Extract: `title`, `url`, `author`, `publishedDate`, `language` (from `xml:lang` or feed-level language tag).

Returns a `List<CandidateArticle>`.

---

### HtmlSourceFetcher

Handles `type = HTML` sources using jsoup.

Uses `sources.config` to drive behaviour:
- `"link_selector"` — CSS selector to find article links on the source page (e.g. `"a.article-title"`). If absent, falls back to extracting all `<a>` tags with sufficient link text.
- `"content_selector"` — CSS selector for the article body on the linked page.
- `"title_selector"` — CSS selector for the article title.
- `"author_selector"` — CSS selector for the byline.
- `"date_selector"` + `"date_format"` — for parsing the published date.

Returns article link URLs as `CandidateArticle` stubs; full content is fetched in the **Content Fetching** step.

> **Note:** For sources that lack RSS feeds, consider routing through [RSSHub](https://rsshub.app) and configuring them as `RSS` type sources. This eliminates the need for custom HTML scraping in most cases.

---

### ApiSourceFetcher

Handles `type = API` sources. Dispatches on `sources.config["api_type"]`:

| `api_type` | Description |
|------------|-------------|
| `"arxiv"` | Queries the arxiv Atom API (`export.arxiv.org/api/query`) with configured search terms or category filters |
| `"custom"` | Generic HTTP GET/POST to a configured endpoint; expects JSON or Atom/RSS response |

New API types are added by implementing the `ApiAdapter` interface and registering a bean.

---

### Content Fetching

For entries where full content was not available in the feed, the Harvester fetches the article URL:

1. HTTP GET the article URL with a browser-like `User-Agent`.
2. Parse with jsoup.
3. If `content_selector` is configured on the source, apply it directly.
4. Otherwise, attempt extraction in order:
   - Common article selectors: `article`, `main`, `.post-content`, `.entry-content`
   - Boilerpipe `ArticleExtractor` as final fallback
5. Strip remaining HTML tags to produce clean plain text.
6. Convert to Markdown if structure (headings, lists, code blocks) is worth preserving — configurable per source via `sources.config["output_format"]`.

---

### URL Normalisation

Before computing `url_hash`, the Harvester normalises the URL:

1. Lowercase scheme and host.
2. Remove standard tracking parameters: `utm_*`, `fbclid`, `gclid`, `ref`, `source`.
3. Remove fragment (`#...`).
4. Sort query parameters alphabetically.
5. Remove trailing slash from path (unless path is `/`).

SHA-256 of the normalised URL string is stored as `articles.url_hash`.

---

### ArticleProcessor

For each `CandidateArticle` after content is fetched:

1. Compute `url_hash` from normalised URL.
2. Query DB: `SELECT id, content_hash, version FROM articles WHERE url_hash = ?`

**Case A — New article:**
1. Generate UUID.
2. Compute `content_hash` (SHA-256 of extracted text).
3. Resolve file path: `articles/{YYYY}/{MM}/{DD}/{source_slug}/{uuid}.{ext}` using `published_at` date (or `fetched_at` if null).
4. Write file (see **File Writing**).
5. Insert `articles` row: `version = 1`, `parse_status = 'parsed'`.

**Case B — Existing article, hash unchanged:**
Skip. No writes.

**Case C — Existing article, hash changed:**
1. Compute new `content_hash`.
2. Archive current file: copy to `revisions/{uuid}/v{current_version}.{ext}`.
3. Insert `article_revisions` row: old `content_path`, old `content_hash`, old `title`, old `version`.
4. Overwrite file at existing `content_path` with new content (updates frontmatter too).
5. Update `articles` row: new `content_hash`, `version = version + 1`, `parse_status = 'pending'`.

---

### File Writing

**For `text/plain` and `text/markdown` files:**

Writes a YAML frontmatter block followed by the extracted text:

```yaml
---
id: {uuid}
url: {original url}
title: {title}
source: {sources.name}
language: {language}
fetched_at: {ISO-8601}
published_at: {ISO-8601 or null}
version: {n}
---

{article content}
```

**For `application/pdf`:**

Writes the raw PDF bytes. Writes a companion `{uuid}.meta.json` sidecar:

```json
{
  "id": "{uuid}",
  "url": "...",
  "title": "...",
  "source": "...",
  "language": "en",
  "fetched_at": "...",
  "published_at": "...",
  "version": 1
}
```

**For `application/json`:**

Writes the raw API response JSON. Writes a companion `{uuid}.meta.json` sidecar with the same shape as above.

---

### DB Operations

All DB writes within a single article's processing happen in one transaction:

- **New article**: INSERT into `articles`.
- **Changed article**: INSERT into `article_revisions` + UPDATE `articles`.
- **After all articles for a source are processed**: UPDATE `sources.last_fetched_at`.

The `last_fetched_at` update is intentionally outside the per-article transaction — it commits even if some individual articles failed, so the source is not re-fetched immediately on the next poll cycle.

---

## Scheduling Configuration

```yaml
brainfeed:
  harvester:
    poll-interval-seconds: 60        # how often SourcePoller runs
    fetch-thread-pool-size: 20       # max concurrent source fetches
    http-timeout-seconds: 30         # per-request HTTP timeout
    http-max-retries: 2              # retries on transient failure (5xx, timeout)
    store-root: /data/brainfeed-store
```

---

## Error Handling

| Scenario | Behaviour |
|----------|-----------|
| HTTP 4xx on source feed | Log warning, mark source fetch as failed, update `last_fetched_at`, continue |
| HTTP 5xx / timeout | Retry up to `http-max-retries` with exponential backoff, then log and move on |
| Content extraction yields empty text | Store article with `parse_status = 'failed'`, `parse_error = 'empty content'` |
| File write failure | Do not insert DB row; article will be retried on next fetch cycle |
| DB insert failure after file write | File is an orphan; logged for manual recovery or re-index scan |
| Unhandled exception in FetchWorker | Caught at thread boundary; does not crash the scheduler |

---

## Source Slug Derivation

Used in file paths. Computed once at write time from `sources.name`:

1. Lowercase.
2. Replace all non-alphanumeric characters with `-`.
3. Collapse consecutive `-` into one.
4. Strip leading/trailing `-`.

Example: `"Ars Technica (RSS)"` → `"ars-technica-rss"`.

---

## Open Questions

- For RSS feeds that only provide summaries, should the Harvester always fetch the full article URL, or make this configurable per source (`"fetch_full_content": true`)? Always fetching doubles the HTTP requests but produces much better enrichment input.
- Should the Harvester store raw HTML as a separate file alongside the extracted text, to allow re-extraction with a different strategy later? This trades storage for flexibility.
- arxiv papers have both an abstract page and a PDF. Should the Harvester store the abstract as `text/markdown` and the PDF separately, or only the PDF?
