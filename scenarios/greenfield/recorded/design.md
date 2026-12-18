# Design: URL shortener v1

## Components
- `ShortenerServer`: HTTP routing and status codes (JDK HttpServer, no framework)
- `LinkService`: code generation and alias rules
- `LinkStore`: in-memory index over an append-only JSON-lines journal
- `UrlValidator`: which URLs are accepted
- `RateLimiter`: token bucket per client address, injected clock

## API
- `POST /api/links` `{"url": "...", "alias": "optional"}` returns 201 `{"code","url","shortPath","createdAt","clicks","lastAccessedAt"}`
- `GET /{code}` returns 302 with Location
- `GET /api/links/{code}/stats` returns the same fields as create
- `GET /health` returns 200 `{"status":"up"}`

## Key decisions
- A journal instead of a database: no new dependency, survives restarts, replaceable behind `LinkStore`.
- 302 not 301, so browsers do not cache the redirect and every click is counted.
- Random 7-character codes, so links cannot be enumerated in sequence.

## Tasks
- T1: Link model and journal store (depends: none)
- T2: URL validation (depends: none)
- T3: Rate limiter (depends: none)
- T4: Link service (depends: T1, T2)
- T5: HTTP server and entry point (depends: T3, T4)
- T6: HTTP tests (depends: T5)
- T7: API documentation (depends: T5)

## Risks
- The journal grows without bound; it needs compaction before production.
- The rate limit is per source address and per instance; behind a proxy all clients share one bucket.
