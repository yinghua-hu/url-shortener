# Agentic URL shortener (work in progress)

Requires JDK 17. Maven is downloaded by the wrapper.

    .\mvnw.cmd test      # Windows
    ./mvnw test          # macOS / Linux

## Done: orchestration engine (`src/main/java/demo/orchestrator`)

- Dependency graph with parallel branches and synchronization
- Entry and exit gates (a gate that throws rejects)
- Bounded retries, one fallback, rollback, safe stop
- Human approval tied to the exact inputs approved
- Persisted state; reruns only stages whose inputs changed
- Hash-chained audit log, and metrics computed from it

## Not done yet

- URL shortener service (create, redirect, stats, expiry, rate limit)
- LLM-backed agents and a recorded mode that needs no API key
- Real gates (build, tests, secret scan) and policy guardrails
- Greenfield, brownfield and ambiguous scenarios
- Architecture overview and final engineering summary

## Known limits of the engine

- Single process, one run at a time per state directory
- No stage timeouts: a hung agent hangs the run
- A crash between a side effect and the state write reruns the stage, so agents must be idempotent
- Rollback covers only stages executed in the current run
- Removing the newest audit log lines is not detected
- A changed agent or gate with unchanged inputs does not trigger a rerun
