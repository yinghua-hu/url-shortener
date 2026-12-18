# Requirements: link lifetime and reserved alias bug

## Problem
Add optional expiry to links and stop accepting aliases that the server's own routes shadow.

## Ambiguities
- Is lifetime a duration or an absolute timestamp?
- Should expired links be deleted, and are their statistics still readable?
- What happens to links created before this change?

## Assumptions
- The client sends `ttlSeconds` (a duration), at most ten years.
- Expired links return 410, keep their statistics, and their codes are not reused.
- Existing links never expire; the old journal format must still load.
- `api` and `health` become reserved aliases.

## Acceptance criteria
- AC1: A link with ttlSeconds redirects before expiry and returns 410 after.
- AC2: Invalid ttlSeconds is rejected with 400.
- AC3: Creating the alias `health` returns 400.
- AC4: A journal written by v1 still loads.
