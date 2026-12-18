# Design: link lifetime and reserved alias bug

## Impacted modules and data flow
- Create: `ShortenerServer.create` parses ttlSeconds, `LinkService.create` validates and computes expiresAt, `LinkStore.create` persists it.
- Redirect: `ShortenerServer.route` checks `Link.expiredAt` before recording the click.
- Data: journal `create` entries gain `expiresAt`; a missing value means 0 (never).
- API: request gains `ttlSeconds`; responses gain `expiresAt`; redirect can return 410.
- Unchanged: `UrlValidator`, `RateLimiter`, `Main`.

## Root cause of the bug
`route` matches `/health` before the redirect pattern, so a link with that code is stored but unreachable.

## Tasks
- T1: Link and journal format with backward-compatible replay (depends: none)
- T2: Service validation and reserved aliases (depends: T1)
- T3: HTTP parsing and 410 (depends: T2)
- T4: Tests, including a v1 journal (depends: T3)
- T5: API documentation (depends: T3)

## Risks
- Rollback to v1 ignores expiresAt, so expired links would redirect again.
- Expiry uses the server clock; a clock step changes when links expire.
