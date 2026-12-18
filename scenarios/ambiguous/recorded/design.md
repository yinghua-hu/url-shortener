# Design: safer links (approved interpretation required)

## Impacted modules
- `UrlValidator`: rejects user information and local or private literal hosts.
- `ShortenerServer`: adds `Referrer-Policy` and `X-Content-Type-Options`.
- Data format and existing links: unchanged.

## Alternatives rejected
- Reputation service: leaks user URLs and adds a runtime dependency.
- DNS resolution at create time: slow, and defeated by changing the record afterwards.

## Tasks
- T1: Host and user-information rules (depends: none)
- T2: Response headers (depends: none)
- T3: Tests for each rejected form (depends: T1, T2)
- T4: API documentation (depends: T1)

## Risks
- A public name that resolves to a private address is still accepted.
- Legitimate intranet links are now refused: a behaviour change to announce before release.
