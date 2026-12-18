# Requirements: URL shortener v1

## Problem
Provide an HTTP service that maps long URLs to short codes, redirects visitors, and reports usage.

## Ambiguities
- "Analytics" is undefined: per-link counters, or per-click events with referrer and geography?
- "Reliability features" is undefined: availability, durability, abuse protection?
- Are custom aliases, authentication or deletion required?

## Assumptions
- Analytics means click count and last access time per link. No visitor data is stored (privacy by default).
- Reliability means links survive restarts, create requests are rate limited, and a health endpoint exists.
- Custom aliases are included. Authentication and deletion are out of scope.
- Single instance; no distributed storage.

## Acceptance criteria
- AC1: POST /api/links with an http(s) URL returns 201 and a short code.
- AC2: GET /{code} returns 302 to the original URL; unknown codes return 404.
- AC3: GET /api/links/{code}/stats returns the click count and last access time.
- AC4: Links and counts survive a restart.
- AC5: A client that exceeds the create limit receives 429 with Retry-After.
- AC6: Non-http(s) URLs and malformed bodies are rejected with 400; a taken alias returns 409.
