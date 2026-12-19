package demo.sdlc;

import demo.orchestrator.EventLog;
import demo.orchestrator.EventLog.Type;
import demo.orchestrator.Metrics;
import demo.orchestrator.Orchestrator;
import demo.orchestrator.Orchestrator.Outcome;
import demo.orchestrator.RunState;
import demo.orchestrator.RunState.Status;
import demo.sdlc.Sdlc.Fault;
import demo.sdlc.Sdlc.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the real workflow in replay mode: real gates, real compilation, real tests of the generated code. */
class SdlcScenariosTest {
    private static final Path SCENARIOS = Path.of("scenarios");

    @TempDir
    Path dir;

    private RunState state;
    private EventLog log;

    /** Runs the workflow, approving whatever waits for approval, until it ends. */
    private Outcome drive(String scenarioName, Fault fault, String amendment, boolean approve) {
        var scenario = Scenario.load(SCENARIOS, scenarioName);
        String requirement = scenario.requirement() + (amendment.isEmpty() ? "" : Sdlc.AMENDMENT + amendment);
        Outcome outcome = null;
        for (int round = 0; round < 5; round++) {
            state = new RunState(dir);
            log = new EventLog(dir, Clock.systemUTC());
            var engine = new Orchestrator(state, log);
            var workflow = Sdlc.build(scenario, new Sdlc.Options(Mode.REPLAY, fault, "unused", null), dir.resolve("release"));
            outcome = engine.run(workflow, requirement);
            if (outcome != Outcome.PAUSED_FOR_APPROVAL || !approve) {
                return outcome;
            }
            for (var stage : workflow.stages()) {
                var s = state.stage(stage.id());
                if (s != null && s.status() == Status.AWAITING_APPROVAL) {
                    engine.approve(stage.id(), "alice");
                }
            }
        }
        return outcome;
    }

    private long count(Type type) {
        return log.read().stream().filter(e -> e.type() == type).count();
    }

    private long started(String stageId) {
        return log.read().stream().filter(e -> e.type() == Type.STAGE_STARTED && e.stageId().equals(stageId)).count();
    }

    private String release(String file) throws Exception {
        return Files.readString(dir.resolve("release/src/main/java/demo/shortener/" + file));
    }

    @Test
    void greenfieldBuildsTestsAndReleasesAfterTwoApprovals() throws Exception {
        assertEquals(Outcome.PAUSED_FOR_APPROVAL, drive("greenfield", Fault.NONE, "", false));
        assertEquals(Status.AWAITING_APPROVAL, state.stage("design").status());
        assertEquals(2, count(Type.STAGE_SUCCEEDED)); // codebase and requirements only

        assertEquals(Outcome.COMPLETED, drive("greenfield", Fault.NONE, "", true));
        assertEquals(2, count(Type.APPROVED));
        assertTrue(log.verify());
        assertTrue(Bundle.report(state.stage("verify").output()).contains("5 tests passed"));
        assertTrue(Files.exists(dir.resolve("release/docs/openapi.yaml")));
    }

    @Test
    void brownfieldChangesOnlyWhatTheDesignImpacts() throws Exception {
        assertEquals(Outcome.COMPLETED, drive("brownfield", Fault.NONE, "", true));

        String analysis = Bundle.report(state.stage("codebase").output());
        assertTrue(analysis.contains("LinkStore: LinkService"), analysis);
        assertTrue(analysis.contains("/health"), analysis);

        String readiness = Bundle.report(state.stage("readiness").output());
        assertTrue(readiness.contains("changed src/main/java/demo/shortener/LinkService.java"), readiness);
        assertFalse(readiness.contains("RateLimiter"), readiness);
        assertTrue(Bundle.report(state.stage("verify").output()).contains("8 tests passed"));
        assertTrue(release("Link.java").contains("expiresAt"));
    }

    @Test
    void ambiguousRequestStopsForApprovalOfTheInterpretation() throws Exception {
        assertEquals(Outcome.PAUSED_FOR_APPROVAL, drive("ambiguous", Fault.NONE, "", false));
        String requirements = state.stage("requirements").output();
        assertTrue(requirements.contains("## Ambiguities") && requirements.contains("approve"), requirements);

        assertEquals(Outcome.COMPLETED, drive("ambiguous", Fault.NONE, "", true));
        assertTrue(Bundle.report(state.stage("verify").output()).contains("10 tests passed"));
        assertTrue(release("UrlValidator.java").contains("isLocal"));
    }

    @Test
    void changedRequirementReplansAndNeedsApprovalAgainButReusesUnchangedWork() {
        assertEquals(Outcome.COMPLETED, drive("greenfield", Fault.NONE, "", true));

        assertEquals(Outcome.PAUSED_FOR_APPROVAL, drive("greenfield", Fault.NONE, "links must also support QR codes", false));
        assertEquals(Status.AWAITING_APPROVAL, state.stage("design").status());
        assertTrue(state.stage("requirements").output().contains("QR codes"));

        assertEquals(Outcome.COMPLETED, drive("greenfield", Fault.NONE, "links must also support QR codes", true));
        // The design came back the same, so nothing downstream of it was redone.
        assertEquals(2, started("requirements"));
        assertEquals(2, started("design"));
        for (String stage : java.util.List.of("implement", "tests", "docs", "verify", "readiness", "release")) {
            assertEquals(1, started(stage), stage);
        }
    }

    @Test
    void transientAgentFailureIsRetried() {
        assertEquals(Outcome.COMPLETED, drive("greenfield", Fault.FLAKY, "", true));
        var metrics = Metrics.from(log.read());
        assertEquals(1, metrics.retries());
        assertEquals(0, metrics.fallbacks());
    }

    @Test
    void secretInGeneratedCodeIsRejectedAndNeverReleased() throws Exception {
        assertEquals(Outcome.COMPLETED, drive("greenfield", Fault.SECRET, "", true));
        assertTrue(log.read().stream().anyMatch(e -> e.type() == Type.ATTEMPT_FAILED && e.detail().contains("possible secret")));
        assertFalse(Files.exists(dir.resolve("release/src/main/java/demo/shortener/Config.java")));
    }

    @Test
    void uncompilableCodeFallsBackToTheTemplate() {
        assertEquals(Outcome.COMPLETED, drive("greenfield", Fault.BAD_CODE, "", true));
        assertEquals(1, Metrics.from(log.read()).fallbacks());
        assertTrue(log.read().stream().anyMatch(e -> e.type() == Type.ATTEMPT_FAILED && e.detail().contains("compilation failed")));
    }

    @Test
    void failedReleaseSmokeTestRollsEverythingBack() {
        assertEquals(Outcome.FAILED, drive("greenfield", Fault.BROKEN_RELEASE, "", true));
        assertFalse(Files.exists(dir.resolve("release")), "a bad release must not stay in place");
        assertEquals(Status.FAILED, state.stage("release").status());
        // Earlier stages ran in earlier runs, produce no side effects, and stay valid for reuse.
        assertEquals(Status.SUCCEEDED, state.stage("implement").status());
        assertTrue(Metrics.from(log.read()).rollbacks() >= 1);
        assertTrue(log.verify());
    }

    @Test
    void failedReleaseRestoresThePreviousRelease() throws Exception {
        var good = Bundle.toJson(java.util.Map.of("src/main/java/demo/shortener/Main.java", "class Main { /* good */ }"));
        var inputs = new demo.orchestrator.Stage.Inputs("release", "", java.util.Map.of("readiness", good));
        Path release = dir.resolve("rel");

        new ReleaseAgent(release, false).execute(inputs);
        var bad = new ReleaseAgent(release, true);
        bad.execute(inputs);
        assertTrue(Files.readString(release.resolve("src/main/java/demo/shortener/Main.java")).length() < 20);
        bad.rollback(inputs);
        assertTrue(Files.readString(release.resolve("src/main/java/demo/shortener/Main.java")).contains("good"));
    }

    @Test
    void scenarioFilesAreDerivedFromTheirBaselines() {
        var ambiguous = Scenario.load(SCENARIOS, "ambiguous");
        assertEquals(java.util.List.of("greenfield", "brownfield"), ambiguous.baseline());
        assertTrue(ambiguous.baselineFiles().get("src/main/java/demo/shortener/Link.java").contains("expiresAt"));
    }
}
