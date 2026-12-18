package demo.sdlc;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import demo.orchestrator.EventLog;
import demo.orchestrator.Metrics;
import demo.orchestrator.Orchestrator;
import demo.orchestrator.RunState;
import demo.sdlc.Sdlc.Fault;
import demo.sdlc.Sdlc.Mode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Command line entry point. See the README for a walk-through. */
public final class Main {
    private static final Path SCENARIOS = Path.of("scenarios");
    private static final Path STATE = Path.of(".orchestrator");
    static final String DEFAULT_MODEL = "claude-opus-5-5";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            usage();
            return;
        }
        String command = args[0];
        String scenarioName = args[1];
        List<String> rest = List.of(args).subList(2, args.length);
        Path dir = STATE.resolve(scenarioName);
        switch (command) {
            case "run" -> run(Scenario.load(SCENARIOS, scenarioName), dir, rest);
            case "approve" -> approve(dir, rest);
            case "stop" -> {
                Files.createDirectories(dir);
                Files.writeString(dir.resolve("STOP"), "stop requested\n");
                System.out.println("Stop requested. A running workflow will finish its current stages and start nothing new.");
            }
            case "status" -> status(dir);
            case "serve" -> serve(dir, rest);
            default -> usage();
        }
    }

    private static void run(Scenario scenario, Path dir, List<String> args) throws Exception {
        Mode mode = flag(args, "--live") ? Mode.LIVE : Mode.REPLAY;
        Fault fault = Fault.valueOf(option(args, "--fault", "none").toUpperCase(Locale.ROOT).replace('-', '_'));
        String model = option(args, "--model", DEFAULT_MODEL);
        String amendment = option(args, "--amend", "");
        if (Files.exists(dir.resolve("STOP"))) {
            throw new IllegalStateException("Remove " + dir.resolve("STOP") + " first: a stop was requested.");
        }

        var state = new RunState(dir);
        var log = new EventLog(dir, Clock.systemUTC());
        if (!log.verify()) {
            throw new IllegalStateException("The audit log in " + dir + " fails verification. Not running.");
        }
        var client = mode == Mode.LIVE ? AnthropicOkHttpClient.fromEnv() : null;
        var workflow = Sdlc.build(scenario, new Sdlc.Options(mode, fault, model, client), dir.resolve("release"));
        var engine = new Orchestrator(state, log);
        watchForStop(dir, engine);

        String requirement = scenario.requirement() + (amendment.isEmpty() ? "" : Sdlc.AMENDMENT + amendment);
        System.out.printf("Scenario %s, %s mode%s%n", scenario.name(), mode.name().toLowerCase(Locale.ROOT),
                fault == Fault.NONE ? "" : ", injected fault: " + fault.name().toLowerCase(Locale.ROOT));
        var outcome = engine.run(workflow, requirement);
        writeArtifacts(workflow, state, dir.resolve("artifacts"));
        System.out.println("Outcome: " + outcome);

        switch (outcome) {
            case PAUSED_FOR_APPROVAL -> {
                for (var stage : workflow.stages()) {
                    var s = state.stage(stage.id());
                    if (s != null && s.status() == RunState.Status.AWAITING_APPROVAL) {
                        System.out.println("Waiting for approval of '" + stage.id() + "'. Review " + reviewHint(stage.id(), dir));
                        System.out.println("  approve:  approve " + scenario.name() + " " + stage.id() + " --by <name>");
                        System.out.println("  then run the same command again to continue.");
                    }
                }
            }
            case FAILED -> {
                System.out.println("Failed and rolled back. What went wrong, from the audit log:");
                var events = log.read();
                String runId = events.get(events.size() - 1).runId();
                events.stream().filter(e -> e.runId().equals(runId)).filter(e -> switch (e.type()) {
                    case ATTEMPT_FAILED, STAGE_FAILED, ROLLBACK_FAILED -> true;
                    default -> false;
                }).forEach(e -> System.out.println("  [" + e.stageId() + "] " + e.type() + ": " + e.detail()));
            }
            case STOPPED -> System.out.println("Stopped. Remove " + dir.resolve("STOP") + " and run again to resume.");
            case COMPLETED -> System.out.println("Released to " + dir.resolve("release")
                    + ". Start it with: serve " + scenario.name());
        }
        printMetrics(log);
    }

    private static String reviewHint(String stageId, Path dir) {
        return switch (stageId) {
            case "design" -> dir.resolve("artifacts/requirements.md") + " (ambiguities and assumptions) and "
                    + dir.resolve("artifacts/codebase.md");
            case "release" -> dir.resolve("artifacts/readiness.md") + " and the files under " + dir.resolve("artifacts/verify");
            default -> dir.resolve("artifacts").toString();
        };
    }

    private static void approve(Path dir, List<String> args) throws IOException {
        if (args.isEmpty()) {
            usage();
            return;
        }
        String stage = args.get(0);
        String by = option(args, "--by", "");
        if (by.isBlank()) {
            throw new IllegalArgumentException("Say who is approving: --by <name>");
        }
        var log = new EventLog(dir, Clock.systemUTC());
        if (!log.verify()) {
            throw new IllegalStateException("The audit log fails verification. Not approving.");
        }
        new Orchestrator(new RunState(dir), log).approve(stage, by);
        System.out.println("Recorded approval of '" + stage + "' by " + by + ". It applies to exactly the inputs shown "
                + "in the artifacts; changed inputs need a new approval.");
    }

    private static void status(Path dir) {
        var state = new RunState(dir);
        var log = new EventLog(dir, Clock.systemUTC());
        System.out.println("Stages:");
        for (String id : List.of("codebase", "requirements", "design", "implement", "tests", "docs", "verify", "readiness", "release")) {
            var s = state.stage(id);
            System.out.printf("  %-13s %s%n", id, s == null ? "-" : s.status());
        }
        System.out.println("Audit log intact: " + log.verify() + " (" + log.read().size() + " events)");
        printMetrics(log);
    }

    private static void printMetrics(EventLog log) {
        Metrics m = Metrics.from(log.read());
        System.out.printf("Metrics: stage success %.0f%%, retries %d, fallbacks %d, rollbacks %d, "
                        + "mean recovery %.0f ms, mean run %.0f ms%n",
                m.stageSuccessRate() * 100, m.retries(), m.fallbacks(), m.rollbacks(), m.meanRecoveryMillis(), m.meanRunMillis());
    }

    private static void serve(Path dir, List<String> args) throws Exception {
        Path release = dir.resolve("release");
        var files = Bundle.read(release);
        if (files.isEmpty()) {
            throw new IllegalStateException("Nothing released yet in " + release);
        }
        int port = Integer.parseInt(option(args, "--port", "8080"));
        System.out.println("Serving the released build on http://127.0.0.1:" + port + " (Ctrl+C to stop)");
        Build.serve(files, port, dir.resolve("data"));
    }

    /** Writes each stage output where a reviewer can read it. Bundles are unpacked into folders. */
    private static void writeArtifacts(demo.orchestrator.Workflow workflow, RunState state, Path dir) throws IOException {
        for (var stage : workflow.stages()) {
            var s = state.stage(stage.id());
            if (s == null || s.output() == null) {
                continue;
            }
            if (Bundle.isBundle(s.output())) {
                Path folder = dir.resolve(stage.id());
                Bundle.deleteTree(folder);
                Bundle.write(Bundle.files(s.output()), folder);
                String report = Bundle.report(s.output());
                if (!report.isEmpty()) {
                    Files.createDirectories(dir);
                    Files.writeString(dir.resolve(stage.id() + ".md"), report, StandardCharsets.UTF_8);
                }
            } else {
                Files.createDirectories(dir);
                Files.writeString(dir.resolve(stage.id() + ".md"), s.output(), StandardCharsets.UTF_8);
            }
        }
    }

    /** Lets another terminal stop a run by creating the STOP file. */
    private static void watchForStop(Path dir, Orchestrator engine) {
        var watcher = new Thread(() -> {
            try {
                while (!Files.exists(dir.resolve("STOP"))) {
                    Thread.sleep(200);
                }
                engine.requestStop("operator");
            } catch (InterruptedException ignored) {
                // process is ending
            }
        });
        watcher.setDaemon(true);
        watcher.start();
    }

    private static boolean flag(List<String> args, String name) {
        return args.contains(name);
    }

    private static String option(List<String> args, String name, String fallback) {
        int at = args.indexOf(name);
        return at >= 0 && at + 1 < args.size() ? args.get(at + 1) : fallback;
    }

    private static void usage() {
        var lines = new ArrayList<String>();
        lines.add("Usage: demo <command> <scenario> [options]");
        lines.add("  scenarios: " + Scenario.NAMES);
        lines.add("  run <scenario> [--live] [--model ID] [--fault flaky|secret|bad-code|broken-release] [--amend TEXT]");
        lines.add("  approve <scenario> <stage> --by <name>");
        lines.add("  status <scenario> | stop <scenario> | serve <scenario> [--port N]");
        lines.forEach(System.out::println);
    }
}
