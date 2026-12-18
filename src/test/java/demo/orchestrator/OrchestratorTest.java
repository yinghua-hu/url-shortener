package demo.orchestrator;

import demo.orchestrator.EventLog.Type;
import demo.orchestrator.Orchestrator.Outcome;
import demo.orchestrator.RunState.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrchestratorTest {
    @TempDir
    Path dir;

    private RunState state;
    private EventLog log;
    private Orchestrator engine;
    private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        restart();
    }

    private void restart() {
        state = new RunState(dir);
        log = new EventLog(dir, Clock.systemUTC());
        engine = new Orchestrator(state, log);
    }

    private Stage.Agent agent(String name) {
        return new Stage.Agent() {
            @Override
            public String execute(Stage.Inputs inputs) {
                calls.add(name);
                return name + ":" + inputs.requirement() + inputs.upstream().values();
            }

            @Override
            public void rollback(Stage.Inputs inputs) {
                calls.add("undo " + name);
            }
        };
    }

    private static Stage.Agent failing() {
        return inputs -> {
            throw new IllegalStateException("boom");
        };
    }

    private Status status(String id) {
        return state.stage(id).status();
    }

    private long count(Type type) {
        return log.read().stream().filter(e -> e.type() == type).count();
    }

    @Test
    void runsBranchesInParallelAndSynchronizes() {
        var barrier = new CyclicBarrier(2);
        Stage.Agent meet = inputs -> {
            barrier.await(5, TimeUnit.SECONDS); // fails unless both branches run at once
            return "ok";
        };
        var workflow = new Workflow(List.of(
                Stage.of("design", agent("design")),
                Stage.of("code", meet, "design"),
                Stage.of("docs", meet, "design"),
                Stage.of("release", agent("release"), "code", "docs")));

        assertEquals(Outcome.COMPLETED, engine.run(workflow, "r"));
        assertEquals("release:[ok, ok]", state.stage("release").output());
    }

    @Test
    void retriesUntilExitGatePasses() {
        var tries = new AtomicInteger();
        var workflow = new Workflow(List.of(
                Stage.of("code", inputs -> tries.incrementAndGet() < 3 ? "bad" : "good")
                        .withExitGate((in, out) -> out.equals("good") ? Optional.empty() : Optional.of("tests fail"))
                        .withMaxAttempts(3)));

        assertEquals(Outcome.COMPLETED, engine.run(workflow, "r"));
        assertEquals(3, tries.get());
        assertEquals(2, Metrics.from(log.read()).retries());
    }

    @Test
    void usesFallbackAfterAttemptsAreExhausted() {
        var workflow = new Workflow(List.of(
                Stage.of("code", failing()).withMaxAttempts(2).withFallback(agent("template"))));

        assertEquals(Outcome.COMPLETED, engine.run(workflow, "r"));
        var metrics = Metrics.from(log.read());
        assertEquals(1, metrics.fallbacks());
        assertEquals(1, metrics.retries());
    }

    @Test
    void failureRollsBackAndStopsDownstream() {
        var workflow = new Workflow(List.of(
                Stage.of("design", agent("design")),
                Stage.of("code", agent("code"), "design"),
                Stage.of("test", failing(), "code"),
                Stage.of("release", agent("release"), "test")));

        assertEquals(Outcome.FAILED, engine.run(workflow, "r"));
        assertEquals(List.of("design", "code", "undo code", "undo design"), calls);
        assertEquals(Status.ROLLED_BACK, status("design"));
        assertEquals(Status.FAILED, status("test"));
    }

    @Test
    void throwingGateFailsClosed() {
        var workflow = new Workflow(List.of(Stage.of("code", agent("code")).withEntryGate((in, out) -> {
            throw new IllegalStateException("scanner down");
        })));

        assertEquals(Outcome.FAILED, engine.run(workflow, "r"));
        assertTrue(calls.isEmpty());
    }

    @Test
    void approvalPausesThenResumesAfterRestart() {
        var workflow = new Workflow(List.of(
                Stage.of("design", agent("design")),
                Stage.of("release", agent("release"), "design").withApproval()));

        assertEquals(Outcome.PAUSED_FOR_APPROVAL, engine.run(workflow, "r"));
        assertEquals(List.of("design"), calls);

        restart();
        engine.approve("release", "alice");
        assertEquals(Outcome.COMPLETED, engine.run(workflow, "r"));
        assertEquals(List.of("design", "release"), calls);
    }

    @Test
    void changedInputsReplanAndInvalidateApproval() {
        var workflow = new Workflow(List.of(
                Stage.of("design", agent("design")),
                Stage.of("release", agent("release"), "design").withApproval()));
        engine.run(workflow, "v1");
        engine.approve("release", "alice");
        engine.run(workflow, "v1");
        calls.clear();

        assertEquals(Outcome.PAUSED_FOR_APPROVAL, engine.run(workflow, "v2"));
        assertEquals(List.of("design"), calls);
    }

    @Test
    void unchangedUpstreamOutputSkipsDownstream() {
        var workflow = new Workflow(List.of(
                Stage.of("requirements", inputs -> "same spec"),
                Stage.of("code", agent("code"), "requirements")));
        engine.run(workflow, "v1");
        engine.run(workflow, "v1 reworded");

        assertEquals(List.of("code"), calls);
        assertEquals(1, count(Type.STAGE_REUSED));
    }

    @Test
    void safeStopStartsNothingNew() {
        var workflow = new Workflow(List.of(
                Stage.of("design", inputs -> {
                    engine.requestStop("alice");
                    return "d";
                }),
                Stage.of("code", agent("code"), "design")));

        assertEquals(Outcome.STOPPED, engine.run(workflow, "r"));
        assertTrue(calls.isEmpty());
        assertEquals(Status.SUCCEEDED, status("design"));
    }

    @Test
    void rejectsCyclesAndUnknownDependencies() {
        assertThrows(IllegalArgumentException.class, () -> new Workflow(List.of(
                Stage.of("a", agent("a"), "b"), Stage.of("b", agent("b"), "a"))));
        assertThrows(IllegalArgumentException.class, () -> new Workflow(List.of(
                Stage.of("a", agent("a"), "missing"))));
    }

    @Test
    void auditLogDetectsTampering() throws IOException {
        engine.run(new Workflow(List.of(Stage.of("design", agent("design")))), "original");
        assertTrue(log.verify());

        Path file = dir.resolve("events.jsonl");
        Files.writeString(file, Files.readString(file).replace("original", "edited"));
        assertFalse(log.verify());
    }
}
