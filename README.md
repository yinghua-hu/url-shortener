# Agentic URL shortener

An orchestration layer that takes a requirement through the SDLC (requirements, design, implementation, tests, docs, verification, release readiness, release) with agents doing the work and people approving the high-impact steps. The product it builds is a URL shortener.

- Architecture, control flow and key decisions: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- The three scenarios, risks, assumptions and limits (the final engineering summary): [docs/SUMMARY.md](docs/SUMMARY.md)

## Setup

Requires JDK 17 (a JDK, not a JRE: the verify stage uses the compiler). Maven is downloaded by the wrapper.

    .\mvnw.cmd -q package -DskipTests      # Windows
    ./mvnw -q package -DskipTests          # macOS / Linux

Then use `demo.cmd` (Windows) or `./demo.sh`. No API key is needed for the default mode.

## Run a scenario

    demo run greenfield                          # runs until the design needs approval
    demo approve greenfield design --by alice    # after reading .orchestrator/greenfield/artifacts/requirements.md
    demo run greenfield                          # runs until the release needs approval
    demo approve greenfield release --by alice   # after reading artifacts/readiness.md
    demo run greenfield                          # releases
    demo serve greenfield --port 8080            # runs the released service
    demo status greenfield                       # stage states, audit log check, reliability metrics

Scenarios: `greenfield`, `brownfield` (starts from the greenfield result), `ambiguous` (starts from greenfield + brownfield).

Try the controls:

    demo run greenfield --fault flaky            # agent times out once: bounded retry
    demo run greenfield --fault secret           # agent leaks a key: policy gate rejects, retry
    demo run greenfield --fault bad-code         # code never compiles: retries exhausted, fallback used
    demo run greenfield --fault broken-release   # release fails its smoke test: rolled back, run fails
    demo run greenfield --amend "must support QR codes"   # re-plan: only changed stages rerun, design needs re-approval
    demo stop greenfield                         # safe stop from another terminal

Delete `.orchestrator/<scenario>` to start a scenario over. Use a fresh directory per fault experiment.

## Demo walkthrough (Windows PowerShell)

From the repository root, build and run the pipeline, approving the two high-impact steps:

    .\mvnw.cmd -q package -DskipTests
    .\demo run greenfield                              # stops for design approval
    .\demo approve greenfield design --by alice
    .\demo run greenfield                              # stops for release approval
    .\demo approve greenfield release --by alice
    .\demo run greenfield                              # releases
    .\demo status greenfield
    .\demo serve greenfield                            # serves on port 8080; leave it running

In a second terminal, call the service:

    # create a short link with the alias "demo"
    curl.exe -s -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\",\"alias\":\"demo\"}'

    curl.exe -i http://127.0.0.1:8080/demo             # redirect
    curl.exe -s http://127.0.0.1:8080/api/links/demo/stats
    curl.exe -s http://127.0.0.1:8080/health

The `\"` escaping is for Windows PowerShell 5.1. In PowerShell 7.3 or later, write plain `"` inside the single quotes.

### Swagger UI

All three scenarios serve Swagger UI at http://127.0.0.1:8080/swagger, and the OpenAPI document at http://127.0.0.1:8080/openapi.yaml. Open the first in a browser while `serve` is running and use "Try it out" on the create, statistics and health operations. The redirect is easier to show with `curl` or the address bar. The page loads Swagger UI from unpkg.com, so it needs internet access.

`serve` runs the code in `.orchestrator\<scenario>\release`, which changes only when the scenario releases. If `/swagger` returns 404, that release was made before Swagger was added. Stop the server (Ctrl+C), set the old run aside, then repeat that scenario's run and approve steps below:

    Rename-Item .orchestrator\brownfield brownfield.old    # or greenfield, ambiguous

Renaming the folder is required: `run` on a finished scenario reuses every stage and leaves the old release in place. The old folder keeps the saved links and audit log. To bring the links back, copy `brownfield.old\data` into the new `.orchestrator\brownfield` before `serve`.

### Rate limit

Creating links is limited per client address to a burst of 20, refilling at 5 per second. Redirects, statistics and health checks are not limited. With a server running, in the second terminal:

    # 40 create requests in quick succession: about 20 return 201, then 429
    curl.exe -s -o NUL -w "%{http_code} " -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\"}' "http://127.0.0.1:8080/api/links?n=[1-40]"

    # run straight afterwards to show the rejection: 429, Retry-After: 1, rate limit exceeded
    curl.exe -s -i -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\"}' "http://127.0.0.1:8080/api/links?n=[1-10]"

    # after 4 seconds the full burst is available again
    Start-Sleep 4
    curl.exe -s -i -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\"}' http://127.0.0.1:8080/api/links

`[1-40]` makes `curl` repeat the request 40 times. Each successful request saves a link.

### Brownfield: change the existing service

This scenario adds an optional link lifetime and fixes a bug where the alias `health` was accepted but never redirected. It starts from the recorded greenfield code, so you don't need to run greenfield first. Stop the greenfield server (Ctrl+C) to free port 8080.

    .\demo run brownfield                              # stops for design approval
    .\demo approve brownfield design --by alice        # after reading artifacts\requirements.md and codebase.md
    .\demo run brownfield                              # stops for release approval
    .\demo approve brownfield release --by alice       # after reading artifacts\readiness.md
    .\demo run brownfield                              # releases
    .\demo status brownfield
    .\demo serve brownfield                            # leave it running

The artifacts are under `.orchestrator\brownfield`. In a second terminal:

    # bug fix: "health" is now rejected (400, alias is reserved)
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\",\"alias\":\"health\"}'

    # new feature: a link that lives for 30 seconds
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\",\"alias\":\"short\",\"ttlSeconds\":30}'

    curl.exe -i http://127.0.0.1:8080/short            # 302 redirect
    Start-Sleep 30
    curl.exe -i http://127.0.0.1:8080/short            # 410, link has expired

### Ambiguous: "Make the links safer."

The requirement names no threat, so the point of this demo is that the pipeline states its interpretation and waits for a person to approve it. It starts from the recorded greenfield and brownfield code. Stop any server on port 8080 (Ctrl+C) first.

    .\demo run ambiguous                               # stops for design approval
    Get-Content .orchestrator\ambiguous\artifacts\requirements.md   # show the ambiguities and assumptions
    .\demo approve ambiguous design --by alice
    .\demo run ambiguous                               # stops for release approval
    .\demo approve ambiguous release --by alice        # after reading artifacts\readiness.md
    .\demo run ambiguous                               # releases
    .\demo status ambiguous
    .\demo serve ambiguous                             # leave it running

In a second terminal:

    # each of these is rejected with 400: local host, private address, numeric host, user information, or a name that resolves to a private address
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"http://localhost/admin\"}'
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"http://192.168.1.1\"}'
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"http://2130706433\"}'
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"https://bank.example@evil.example\"}'

    # an ordinary URL still works, and the redirect sends Referrer-Policy: no-referrer
    curl.exe -i -X POST http://127.0.0.1:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\",\"alias\":\"safe\"}'
    curl.exe -i http://127.0.0.1:8080/safe

## Two agent modes

- **replay** (default): each agent returns a stored output from `scenarios/<name>/recorded/`. Everything after the agents is real: the gates, compilation, the generated tests (run in a separate JVM), the smoke test of the release, approvals, audit log and metrics. The stored outputs were written by hand (by Claude, during development); they are fixtures, not captured model responses.
- **live** (`--live`): the same agents call Claude (default `claude-opus-5-5`, change with `--model`). Needs credentials: `ant auth login`, or set `ANTHROPIC_API_KEY`. **Live mode has not been run against the real API in this repository** (no credentials were available when it was written); it compiles and its prompts and parsing are untested.

## Tests

    .\mvnw.cmd test

- `orchestrator/OrchestratorTest`: the engine (parallel branches, gates, retries, fallback, rollback, approvals, re-planning, safe stop, audit tampering).
- `sdlc/SdlcScenariosTest`: all three scenarios end to end in replay mode, plus each injected fault and re-planning on a changed requirement. It compiles the generated service and runs its tests.
- `sdlc/PolicyTest`: each policy rule.

The generated service's own tests are inside `scenarios/*/recorded/tests` and run during the verify stage, not by Maven directly.

## Layout

    src/main/java/demo/orchestrator   engine: graph, gates, retries, approvals, audit log, metrics
    src/main/java/demo/sdlc           the SDLC workflow built on the engine, agents, gates, policy, CLI
    scenarios/<name>/requirement.md   the input
    scenarios/<name>/recorded/        replay outputs, including the generated service source
    .orchestrator/<name>/             run state, audit log, artifacts for review, release (git-ignored)
