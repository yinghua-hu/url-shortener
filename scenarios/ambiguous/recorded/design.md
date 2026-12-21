# Design: safer links (approved interpretation required)

## Impacted modules
- `UrlValidator`: rejects user information and local or private hosts, both as written and as resolved (every address a name maps to must be public; a name that does not resolve is refused).
- `ShortenerServer`: adds `Referrer-Policy` and `X-Content-Type-Options`.
- Data format and existing links: unchanged.

## Alternatives rejected
- Reputation service: leaks user URLs and adds a runtime dependency.
- Re-resolving on every redirect: adds a lookup to each click. Resolution happens once, at create time, with a 3 second limit.

## Tasks
- T1: Host and user-information rules (depends: none)
- T2: Response headers (depends: none)
- T3: Tests for each rejected form (depends: T1, T2)
- T4: API documentation (depends: T1)

## Risks
- The lookup is a filter at creation, not a guarantee: DNS can change afterwards (rebinding), and the server only sends a `Location` header, so the visitor's client does the final connection.
- Creation now depends on DNS being reachable; an outage makes new links fail with 400 until it returns.
- Legitimate intranet links are now refused: a behaviour change to announce before release.
