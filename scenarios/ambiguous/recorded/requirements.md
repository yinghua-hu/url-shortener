# Requirements: "make the links safer"

## Problem
The request names no threat. It could mean protecting visitors, the service's network, link owners or the data.

## Ambiguities
- Safer for whom, and against what: phishing, malware, internal network probing, enumeration, or tampering?
- Is a third-party reputation service allowed? That sends user URLs outside the service.
- Should existing links be re-checked or disabled?
- Is authentication expected?

## Assumptions
These are a proposed interpretation. A person must approve them before design proceeds.
- The priority is destinations that are obviously dangerous or deceptive: local and private hosts, and URLs with user information (`https://bank.example@evil.example`).
- No external reputation service. Host names are resolved once, when the link is created, and refused if they point at a non-public address.
- Only new links are checked; existing links keep working.
- Authentication is out of scope and recommended as the next change.

## Acceptance criteria
- AC1: URLs naming localhost, private or link-local addresses, or unusual numeric hosts, return 400. So do names that resolve to such an address or do not resolve at all.
- AC2: URLs with user information return 400.
- AC3: Redirects send `Referrer-Policy: no-referrer`.
- AC4: Ordinary public URLs still work.
