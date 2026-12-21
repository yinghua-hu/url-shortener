# Architecture

## Components

| Component | Package | Job |
|---|---|---|
| Engine | `demo.orchestrator` | Runs a dependency graph with gates, retries, fallback, rollback, approvals, safe stop. Knows nothing about software. |
| SDLC workflow | `demo.sdlc.Sdlc` | Defines the stages, their dependencies and gates. The same graph serves every scenario. |
| Agents | `ReplayAgent`, `ClaudeAgent`, deterministic agents in `Sdlc` | Do the work of a stage. Replay and Claude agents are interchangeable. |
| Gates | `Gates`, `Policy`, `Build` | Decide whether a stage may start or its output may be used. |
| Release | `ReleaseAgent` | The only stage with a lasting side effect. Keeps the previous release for rollback. |
| CLI | `demo.sdlc.Main` | run, approve, stop, status, serve. Writes stage outputs to files a reviewer reads before approving. |

## The graph

```
codebase ──┐
requirements ─ design* ─┬─ implement ─┐
(codebase) ─────────────┼─ tests ─────┴─ verify ─┐
                        └─ docs ─────────────────┴─ readiness ─ release*        * needs a human approval
```

- `implement`, `tests` and `docs` run in parallel. `verify` waits for `implement` and `tests`; `readiness` waits for `verify` and `docs`. Every stage also reads `codebase`, the analysis and files of the starting code.
- The stages are not a chain: independent branches overlap, joins wait, and a stage reruns only when its inputs changed.

## Control flow

1. A stage becomes ready when everything it depends on has succeeded.
2. Its **input hash** covers its dependencies' outputs (and the requirement, for root stages). If the stage already succeeded with the same hash, it is reused.
3. If it needs approval and the exact hash has not been approved, the run pauses.
4. Otherwise: entry gates, then the agent, then exit gates. A failed attempt is undone and retried up to a limit; after that, one fallback agent; after that the stage fails.
5. A stage failure stops new work, undoes the stages that ran in this run (newest first) and ends the run `FAILED`.
6. `STOP` (the `stop` command) lets running stages finish and starts nothing new.

Every step is written to a hash-chained audit log. Metrics (stage success rate, retries, fallbacks, rollbacks, mean time to recover, mean run latency) are computed from that log, not kept separately.

## Where each requirement of the brief lives

| Requirement | Mechanism |
|---|---|
| Explicit dependency graph, entry/exit gates | `Workflow` validates a DAG; `Stage` has entry and exit gates; a gate that throws rejects |
| Sequential and parallel paths with synchronization | Ready stages run concurrently; a stage with several dependencies is the join |
| Context and decision lineage | Each stage sees its dependencies' outputs only; its input hash is in the log; an approval records the hash it covers and who gave it |
| Human approval for high-impact actions | `design` (approves the interpretation of the requirement) and `release`. Approval is bound to exact inputs, so changed inputs need a new approval |
| Bounded retries, fallback, rollback, safe stop | `maxAttempts`, one `fallback`, `Agent.rollback`, `requestStop` |
| Policy guardrails: security, compliance, change control | `Policy` (see below), applied as exit gates to every agent-written file and again to the final file set |
| Audit-grade observability | Append-only JSON lines, each entry hashes the one before; `verify()` is checked before every run and approval |
| Reliability metrics | `Metrics.from(log)` |
| Dynamic re-planning | Change the requirement (`--amend`) and rerun: changed stages rerun, the rest are reused, approvals on changed inputs are void |
| Controlled autonomy | Agents have no tools and no file access: they return text or a file bundle that gates check. Only `ReleaseAgent` writes outside scratch space, and only after approval |

## Policy guardrails (`Policy`)

- **Security**: no secrets (cloud, Slack, Google, JWT and private-key patterns, credential assignments); none of `Runtime.getRuntime`, `ProcessBuilder`, reflection, `java.lang.invoke`, `ClassLoader`, `ServiceLoader`, `Unsafe`, `javax.script/tools/naming`, `System.exit/getenv/load/setProperty`. Source is checked after comments and spacing around dots are removed, and unicode escapes are rejected, so a name cannot be split or encoded to slip past. Main code may not open sockets or HTTP clients (tests may, to call the service). Generated code never sees secrets (its JVM runs with variables matching `KEY/TOKEN/SECRET/PASSWORD/AUTH/COOKIE/SESSION/AWS_/GITHUB/ANTHROPIC` removed) and has a heap cap. Files read back from disk are never followed through symlinks.
- **Link safety (shortener, not the gate)**: host names are resolved at creation and refused if any address is non-public; see `UrlValidator`.
- **Compliance**: the HTTP server must be created on an explicit loopback address (`new InetSocketAddress("127.0.0.1", port)`); a mention elsewhere does not count; no visitor data is stored (a design assumption checked by review, not by a rule).
- **Change control**: an agent may only write under its stage's folder; paths cannot escape it; only JDK, Jackson and JUnit may be imported (no new dependencies); a change may not reduce the number of `@Test` methods in a file; the file count and size are capped.

These are static checks. They catch mistakes and obvious misuse; they are not a sandbox and do not replace review.

## Verification (`Build`)

`implement` is gated on compilation of baseline + change, so an agent that produces uncompilable code is told the compiler errors and retries. `verify` compiles baseline + code + tests and runs every test in a separate JVM with a time limit. The release is gated on a smoke test of the files actually written to the release folder: start the service, check `/health`, create a link, follow the redirect.

## Key decisions

- **Stage outputs are strings.** Hashing, persistence and audit become trivial; code travels as a JSON file bundle. Code stages are pure (they return files), so retries and reuse need no cleanup. Only release has a side effect.
- **Approval is tied to inputs, not to a stage name.** An approval of design v1 cannot approve design v2.
- **Retry with feedback.** A gate's rejection reaches the agent on the next attempt (`Feedback`), so retries fix the actual problem.
- **Same graph for every scenario.** Brownfield and ambiguous work differ in inputs (starting code, a vaguer requirement), not in machinery.
- **Replay and live agents share an interface.** Everything except the model call is exercised without a key and deterministically.
- **No web framework** for the generated service: JDK `HttpServer`, a journal file for storage. Nothing to approve as a dependency, and the store sits behind a small class that can be swapped.
- **Fail closed.** A gate or scanner that throws counts as a rejection.
