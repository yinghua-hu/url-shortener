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
