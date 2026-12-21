# Final engineering summary

## What was built

1. A **workflow engine** (`demo.orchestrator`): dependency graph, gates, bounded retries, fallback, rollback, approvals bound to inputs, safe stop, persisted state with re-planning, hash-chained audit log, metrics from the log.
2. An **SDLC workflow** (`demo.sdlc`) on top of it: nine stages, real gates (policy scan, compilation, a test run in a separate JVM, a post-release smoke test), a CLI with review artifacts and approvals.
3. A **URL shortener** (`scenarios/*/recorded/implement`): create (with optional alias and lifetime), redirect, statistics, expiry, rate limiting, durable storage, health check, OpenAPI document. It is the output of the three scenarios below, so its history is reviewable as three steps.

## Scenarios

Each is run with `demo run <name>`; each uses the same graph and stops twice for approval.

### Greenfield: "Build a URL shortener service from scratch with core APIs, analytics and reliability features."

- **Understanding.** The request names three undefined things (analytics, reliability, scope). The requirements stage lists them as ambiguities and proposes assumptions: analytics is a click count and last access time with no visitor data; reliability is durable storage, rate limiting and a health check; aliases yes, authentication no.
- **Decomposition.** Seven tasks with dependencies (journal store and validation and rate limiter, then service, then server, then tests and docs), checked by a gate that each task depends only on earlier tasks.
- **Orchestration.** Implementation, tests and docs run in parallel after the design is approved; verify and readiness are joins.
- **Validation.** Policy checks, compilation, 5 tests in a separate JVM (create/redirect/count, restart after a torn write, bad input, Swagger page, rate limit), release smoke test.

### Brownfield: "Optional link lifetime, and fix: alias `health` is accepted but never redirects."

- **Codebase reasoning.** The codebase stage reads the starting files and reports which modules use which, the HTTP routes, the persistence format and the existing tests. The design uses it to name the impacted modules and data flow, and finds the root cause of the bug (the `/health` route is matched before the redirect pattern).
- **Scope control.** Only `Link`, `LinkStore`, `LinkService`, `ShortenerServer`, the tests and the OpenAPI file change. The readiness report lists changed files against the starting code; `RateLimiter`, `UrlValidator` and `Main` are untouched.
- **Compatibility.** A test writes a journal in the old format and checks it still loads. Change control stops tests from being removed.
- **Validation.** 8 tests (the 5 originals still pass, 3 new).

### Ambiguous: "Make the links safer."

- **Handling ambiguity.** The requirements stage does not guess silently. It lists who and what "safer" could mean, proposes one interpretation (refuse local, private and deceptive destinations, including names that resolve to private addresses; no-referrer redirects; no external reputation service) and the workflow **stops for approval of that interpretation** before any design exists. Rejected alternatives and their reasons are in the design.
- **Validation.** 14 tests, including each form of local address (decimal, short, IPv6, `.local`) and `user@host` URLs. Responses carry `Cache-Control: no-store` and a restrictive CSP, and non-string JSON fields are refused rather than coerced.
- **Stated limit.** Host names are resolved at creation time (3 s limit) and refused if any address is private, loopback, link-local, CGNAT or otherwise non-public, or if the name does not resolve. DNS can change afterwards, so this is a filter at creation, not a guarantee at click time.

## Failure behaviour demonstrated (tests in `SdlcScenariosTest`)

| Fault | What happens |
|---|---|
| Agent times out once | Retried; metrics show 1 retry |
| Agent writes a key into the code | Policy gate rejects, the reason is fed back, the retry is clean; the file never reaches the release |
| Code never compiles | Two attempts fail with compiler errors, the fallback agent is used, metrics show 1 fallback |
| Release fails its smoke test | Release folder removed (or the previous release restored), run ends `FAILED`, rollback is in the log |
| Requirement amended after completion | Requirements and design rerun, design needs approval again, implement/tests/docs/verify/readiness/release are not rerun because the design came out the same |

## Testing approach

- Engine behaviours are unit tested with tiny agents.
- The workflow is tested end to end in replay mode with real compilation and real test execution, so a broken fixture, gate or build step fails the build.
- Policy rules each have a test, including path traversal and weakened tests.
- The generated service has HTTP-level tests only (no mocking), written against a fixed contract so they are independent of the implementation.

## Risks and trade-offs

- **Replay fixtures are authored, not captured.** They prove the pipeline, gates and controls; they say nothing about how well a model performs on these requirements. Treat the replay demo as a test of the harness.
- **Live mode is untested.** It compiles, uses structured output for file bundles, adaptive thinking (model default), streaming, and the refusal fallback. Prompts and the response parsing have not run against the API. Expect to adjust prompts. Its fallback agent is the replay fixture, which is only coherent because the HTTP contract is fixed in the prompts.
- **Policy is regex-level.** A determined or merely unlucky generation can pass it. The real protections are the separate JVM with secrets removed, the time limit, human review at release, and the smoke test. The generated code still runs with the user's file and network permissions: run live mode in a container or VM.
- **Approval quality depends on the reviewer.** The system makes the evidence easy to find (artifacts folder, readiness report) and binds the approval to it, but cannot make anyone read it.
- **Parallel branches are generated from the same design without seeing each other.** That is why the contract is fixed and tests use only HTTP. It trades some generality for reliability.
- **Journal storage** is simple and durable across restarts but grows without bound, is not fsynced per write, and supports one instance.

## Assumptions

- One run at a time per state directory; a person is available to approve.
- The starting code of a brownfield scenario is the recorded output of the earlier scenarios, not a live repository.
- Java 17 JDK with Maven access to Maven Central.

## Limitations

- No stage timeouts in the engine: a hung agent hangs the run. (The SDK has its own request timeout; test runs are killed after 180 seconds.)
- A crash between a side effect and the state write reruns the stage, so agents must be idempotent. Code stages are; release removes and recreates its folder.
- Rollback covers stages executed in the current run. Earlier approved results stay valid and are reused; if release fails in a later run than design, the design is not rolled back.
- Removing the newest audit log lines is not detected.
- A changed agent or gate with unchanged inputs does not trigger a rerun.
- A failed `verify` (tests failing) fails the run; there is no automatic repair loop back to `implement` after tests fail. Compilation failures are repaired in `implement` because that gate is in the stage.
- Rate limiting is per source address in one process.
- Not built: authentication, link deletion, journal compaction, a web UI.
