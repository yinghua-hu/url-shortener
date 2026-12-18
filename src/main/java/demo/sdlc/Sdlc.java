package demo.sdlc;

import com.anthropic.client.AnthropicClient;
import demo.orchestrator.Stage;
import demo.orchestrator.Stage.Agent;
import demo.orchestrator.Workflow;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The SDLC as a dependency graph. All three scenarios use this same graph; only the requirement
 * and the starting code differ.
 *
 * <pre>
 * codebase ─────────────┬──────────────┬───────────────┬─────────────┐
 * requirements ─ design* ┴─ implement ─┐│               │             │
 *                        ├─ tests ─────┴┴─ verify ─┐    │             │
 *                        └─ docs ──────────────────┴─ readiness ─ release*     (* human approval)
 * </pre>
 */
final class Sdlc {
    /** Marks a late change to the requirement; see {@code --amend}. */
    static final String AMENDMENT = "\n\nAmendment: ";

    enum Mode { REPLAY, LIVE }

    enum Fault { NONE, FLAKY, SECRET, BAD_CODE, BROKEN_RELEASE }

    /** @param client only used in live mode */
    record Options(Mode mode, Fault fault, String model, AnthropicClient client) {
    }

    static final String MAIN = "src/main/java/demo/shortener/";
    static final String TEST = "src/test/java/demo/shortener/";

    private static final String CONTRACT = """
            The service is plain Java 17 in package demo.shortener. It may use only the JDK (including \
            com.sun.net.httpserver), Jackson (com.fasterxml.jackson) and, in tests, JUnit 5. \
            Fixed entry points, because tests are written separately from the implementation: \
            `ShortenerServer.start(int port, Path dataDir, RateLimiter limiter, Clock clock)` returns an \
            AutoCloseable with `int port()`; `new RateLimiter(int capacity, double refillPerSecond, Clock clock)`; \
            `Main` accepts --port and --data and prints `Listening on port N`. \
            HTTP API: POST /api/links {url, alias?, ...} -> 201 JSON link; GET /{code} -> 302 or 404; \
            GET /api/links/{code}/stats -> 200 JSON; GET /health -> 200; 400 invalid input; 409 alias taken; \
            429 with Retry-After when rate limited. Bind to 127.0.0.1 only.""";

    private Sdlc() {
    }

    static Workflow build(Scenario scenario, Options options, Path releaseDir) {
        Path recorded = scenario.recorded();
        boolean live = options.mode() == Mode.LIVE;
        int attempts = live ? 3 : 2;

        var implementFeedback = new Feedback();
        var testsFeedback = new Feedback();
        var docsFeedback = new Feedback();
        var textFeedback = new Feedback();

        Agent requirements = ReplayAgent.requirements(recorded.resolve("requirements.md"));
        Agent design = ReplayAgent.text(recorded.resolve("design.md"));
        Agent implement = ReplayAgent.bundle(recorded.resolve("implement"));
        Agent tests = ReplayAgent.bundle(recorded.resolve("tests"));
        Agent docs = ReplayAgent.bundle(recorded.resolve("docs"));
        Agent implementFallback = implement;
        Agent requirementsFallback = requirements;
        Agent designFallback = design;
        Agent testsFallback = tests;
        Agent docsFallback = docs;

        if (live) {
            var claude = new ClaudeAgents(options.client(), options.model());
            requirements = claude.requirements(textFeedback);
            design = claude.design(textFeedback);
            implement = claude.implement(implementFeedback);
            tests = claude.tests(testsFeedback);
            docs = claude.docs(docsFeedback);
        }
        implement = injectFault(implement, options.fault());

        Stage codebase = Stage.of("codebase", codebaseAgent(scenario));
        Stage req = Stage.of("requirements", requirements)
                .withExitGate(textFeedback.listening(Gates.sections("## Ambiguities", "## Assumptions", "## Acceptance criteria")))
                .withMaxAttempts(attempts).withFallback(requirementsFallback);
        Stage des = Stage.of("design", design, "requirements", "codebase")
                .withExitGate(textFeedback.listening(Gates.sections("## Tasks", "## Risks")))
                .withExitGate(textFeedback.listening(Gates.taskGraph()))
                .withMaxAttempts(attempts).withFallback(designFallback)
                .withApproval();
        Stage impl = Stage.of("implement", implement, "design", "codebase")
                .withExitGate(implementFeedback.listening(Gates.policy(List.of(MAIN))))
                .withExitGate(implementFeedback.listening(Gates.compiles()))
                .withMaxAttempts(attempts).withFallback(implementFallback);
        Stage tst = Stage.of("tests", tests, "design", "codebase")
                .withExitGate(testsFeedback.listening(Gates.policy(List.of(TEST))))
                .withMaxAttempts(attempts).withFallback(testsFallback);
        Stage doc = Stage.of("docs", docs, "design", "codebase")
                .withExitGate(docsFeedback.listening(Gates.policy(List.of("docs/"))))
                .withMaxAttempts(attempts).withFallback(docsFallback);
        Stage ver = Stage.of("verify", verifyAgent(), "implement", "tests", "codebase");
        Stage ready = Stage.of("readiness", readinessAgent(), "verify", "docs", "design", "codebase")
                .withEntryGate(Gates.verified());
        Stage rel = Stage.of("release", new ReleaseAgent(releaseDir, options.fault() == Fault.BROKEN_RELEASE), "readiness")
                .withExitGate(Gates.released(releaseDir))
                .withApproval();
        return new Workflow(List.of(codebase, req, des, impl, tst, doc, ver, ready, rel));
    }

    // ---- stage agents that need no model ----

    /** Reads the starting code and reports what a change could touch. */
    private static Agent codebaseAgent(Scenario scenario) {
        return inputs -> {
            Map<String, String> files = scenario.baselineFiles();
            return Bundle.toJson(impactReport(scenario, files), files);
        };
    }

    static String impactReport(Scenario scenario, Map<String, String> files) {
        var report = new StringBuilder("# Codebase analysis\n\n");
        if (files.isEmpty()) {
            return report.append("Starting point: none. New system.\n").toString();
        }
        report.append("Starting point: ").append(String.join(" + ", scenario.baseline())).append("\n\n## Modules and who uses them\n");
        var main = new TreeMap<String, String>();
        files.forEach((path, text) -> {
            if (path.startsWith(MAIN)) {
                main.put(path.substring(path.lastIndexOf('/') + 1, path.length() - ".java".length()), text);
            }
        });
        main.forEach((type, text) -> {
            var users = new ArrayList<String>();
            main.forEach((other, otherText) -> {
                if (!other.equals(type) && Pattern.compile("\\b" + type + "\\b").matcher(otherText).find()) {
                    users.add(other);
                }
            });
            report.append("- ").append(type).append(": ").append(users.isEmpty() ? "no other module" : String.join(", ", users)).append('\n');
        });
        report.append("\n## HTTP routes\n");
        Matcher route = Pattern.compile("(?:path\\.equals|Pattern\\.compile)\\(\"(/[^\"]*)\"").matcher(String.join("\n", main.values()));
        while (route.find()) {
            report.append("- ").append(route.group(1)).append('\n');
        }
        report.append("\n## Persistence\n");
        main.forEach((type, text) -> {
            if (text.contains(".jsonl")) {
                report.append("- ").append(type).append(" writes an append-only journal; format changes must stay readable\n");
            }
        });
        report.append("\n## Tests\n");
        files.forEach((path, text) -> {
            if (path.startsWith(TEST)) {
                report.append("- ").append(path.substring(path.lastIndexOf('/') + 1)).append(": ")
                        .append(text.split("@Test\\b", -1).length - 1).append(" tests\n");
            }
        });
        return report.toString();
    }

    /** Builds baseline + change in a scratch directory, compiles it and runs every test. */
    private static Agent verifyAgent() {
        return inputs -> {
            var composed = new TreeMap<>(Gates.baseline(inputs));
            composed.putAll(Bundle.files(inputs.upstream().get("implement")));
            composed.putAll(Bundle.files(inputs.upstream().get("tests")));
            String summary = Build.compileAndTest(composed);
            return Bundle.toJson(summary, composed);
        };
    }

    /** Collects what a person needs to decide on release. Fails if the final file set breaks policy. */
    private static Agent readinessAgent() {
        return inputs -> {
            Map<String, String> baseline = Gates.baseline(inputs);
            var files = new TreeMap<>(Bundle.files(inputs.upstream().get("verify")));
            files.putAll(Bundle.files(inputs.upstream().get("docs")));
            var problems = new ArrayList<String>();
            files.forEach((path, content) -> problems.addAll(Policy.scan(path, content)));
            if (!problems.isEmpty()) {
                throw new IllegalStateException("policy: " + String.join("; ", problems));
            }
            if (!files.containsKey("docs/openapi.yaml")) {
                throw new IllegalStateException("release needs docs/openapi.yaml");
            }
            var report = new StringBuilder("# Release readiness\n\n");
            report.append("- Verification: ").append(Bundle.report(inputs.upstream().get("verify"))).append('\n');
            report.append("- Policy: security, compliance and change-control checks passed on all ")
                    .append(files.size()).append(" files\n");
            report.append("- API docs: docs/openapi.yaml present\n\n## Changes against the starting code\n");
            files.forEach((path, content) -> {
                if (!baseline.containsKey(path)) {
                    report.append("- added ").append(path).append('\n');
                } else if (!baseline.get(path).equals(content)) {
                    report.append("- changed ").append(path).append('\n');
                }
            });
            report.append("\n## Risks from the design\n").append(section(inputs.upstream().get("design"), "## Risks"));
            report.append("\n## Rollback\nThe previous release is kept next to the new one and restored automatically if "
                    + "the post-release smoke test fails.\n");
            return Bundle.toJson(report.toString(), files);
        };
    }

    private static String section(String markdown, String heading) {
        int start = markdown.indexOf(heading);
        if (start < 0) {
            return "(none listed)\n";
        }
        int end = markdown.indexOf("\n## ", start + heading.length());
        return markdown.substring(start + heading.length(), end < 0 ? markdown.length() : end).strip() + "\n";
    }

    // ---- fault injection, to show retry, fallback and rollback ----

    private static Agent injectFault(Agent real, Fault fault) {
        if (fault == Fault.NONE || fault == Fault.BROKEN_RELEASE) {
            return real;
        }
        var calls = new AtomicInteger();
        return inputs -> {
            int call = calls.incrementAndGet();
            if (fault == Fault.FLAKY && call == 1) {
                throw new IOException("simulated model timeout");
            }
            String output = real.execute(inputs);
            return switch (fault) {
                case SECRET -> call == 1 ? with(output, "Config.java",
                        "package demo.shortener;\n\nfinal class Config {\n    static final String API_KEY = \"sk-ant-api03-NOTAREALKEY0000\";\n}\n") : output;
                case BAD_CODE -> with(output, "Broken.java", "package demo.shortener;\n\nfinal class Broken {\n    int x = ;\n}\n");
                default -> output;
            };
        };
    }

    private static String with(String bundle, String file, String content) {
        var files = new TreeMap<>(Bundle.files(bundle));
        files.put(MAIN + file, content);
        return Bundle.toJson(files);
    }

    /** Builds the prompts for live mode. Kept apart so replay mode never needs the SDK. */
    static final class ClaudeAgents {
        private static final String SYSTEM = "You are one stage of an automated software delivery pipeline. "
                + "Your output is checked by automated gates and then reviewed by a person. "
                + "Follow the requested output format exactly and add no commentary.";

        private final AnthropicClient client;
        private final String model;

        ClaudeAgents(AnthropicClient client, String model) {
            this.client = client;
            this.model = model;
        }

        Agent requirements(Feedback feedback) {
            return agent(feedback, false, inputs -> """
                    Turn this request into an engineering problem. Output markdown with these sections, in this order: \
                    '# Requirements: <title>', '## Problem', '## Ambiguities' (everything unclear in the request), \
                    '## Assumptions' (the interpretation you propose; a person will approve it), \
                    '## Acceptance criteria' (numbered AC1, AC2, ... each testable).

                    Context about the system:
                    %s

                    Request:
                    %s""".formatted(CONTRACT, inputs.requirement()));
        }

        Agent design(Feedback feedback) {
            return agent(feedback, false, inputs -> """
                    Produce a design from the approved requirements and the codebase analysis. Markdown sections: \
                    '# Design: <title>', '## Impacted modules' (say what changes and what does not), '## API', \
                    '## Key decisions', '## Tasks', '## Risks'. Under '## Tasks' list one line per task exactly as \
                    '- T1: <text> (depends: none)' or '- T3: <text> (depends: T1, T2)'; dependencies must refer to \
                    earlier tasks.

                    %s

                    Requirements:
                    %s

                    Codebase analysis:
                    %s""".formatted(CONTRACT, inputs.upstream().get("requirements"),
                    Bundle.report(inputs.upstream().get("codebase"))));
        }

        Agent implement(Feedback feedback) {
            return agent(feedback, true, inputs -> """
                    Implement the design. Return only files that are new or changed, each with its complete \
                    contents, all under %s. Do not remove existing behaviour that the design does not change. \
                    Production quality: validate input, handle errors, no secrets, no new dependencies.

                    %s

                    Design:
                    %s

                    Existing source files:
                    %s""".formatted(MAIN, CONTRACT, inputs.upstream().get("design"), render(Gates.baseline(inputs), "src/main/")));
        }

        Agent tests(Feedback feedback) {
            return agent(feedback, true, inputs -> """
                    Write JUnit 5 tests for the design. Return complete test files, all under %s. Tests may use \
                    only the fixed entry points and the HTTP API, never internal classes. Keep every existing test \
                    that the design does not change; never delete or weaken a test.

                    %s

                    Design:
                    %s

                    Existing source files, for reference:
                    %s

                    Existing tests:
                    %s""".formatted(TEST, CONTRACT, inputs.upstream().get("design"),
                    render(Gates.baseline(inputs), "src/main/"), render(Gates.baseline(inputs), "src/test/")));
        }

        Agent docs(Feedback feedback) {
            return agent(feedback, true, inputs -> """
                    Update the API documentation for the design. Return docs/openapi.yaml (OpenAPI 3.0, complete) \
                    and optionally docs/README.md. Every file must be under docs/.

                    Design:
                    %s

                    Existing documentation:
                    %s""".formatted(inputs.upstream().get("design"), render(Gates.baseline(inputs), "docs/")));
        }

        private Agent agent(Feedback feedback, boolean files, Function<Stage.Inputs, String> prompt) {
            return new ClaudeAgent(client, model, SYSTEM, prompt, files, feedback);
        }

        private static String render(Map<String, String> files, String prefix) {
            var out = new StringBuilder();
            files.forEach((path, content) -> {
                if (path.startsWith(prefix)) {
                    out.append("=== ").append(path).append(" ===\n").append(content).append('\n');
                }
            });
            return out.length() == 0 ? "(none)" : out.toString();
        }
    }
}
