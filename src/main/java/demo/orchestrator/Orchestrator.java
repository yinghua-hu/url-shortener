package demo.orchestrator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import demo.orchestrator.EventLog.Type;
import demo.orchestrator.RunState.StageState;
import demo.orchestrator.RunState.Status;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;

/**
 * Runs a workflow graph. Stages start as soon as their dependencies succeed, so independent
 * branches run in parallel and a stage with several dependencies is the synchronization point.
 *
 * <p>Running again with the same state re-plans: a stage is reused if its inputs are unchanged
 * and rerun if they differ. One run at a time per state directory.
 */
public final class Orchestrator {
    public enum Outcome { COMPLETED, PAUSED_FOR_APPROVAL, FAILED, STOPPED }

    private static final String ENGINE = "orchestrator";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final RunState state;
    private final EventLog log;
    private volatile boolean stopRequested;

    public Orchestrator(RunState state, EventLog log) {
        this.state = state;
        this.log = log;
    }

    /** Safe stop: stages already running finish, nothing new starts. Permanent for this instance. */
    public void requestStop(String actor) {
        stopRequested = true;
        log.append("-", Type.STOP_REQUESTED, "-", actor, "");
    }

    /** Approves the inputs a stage is currently waiting on. New inputs need a new approval. */
    public void approve(String stageId, String approver) {
        StageState waiting = state.stage(stageId);
        if (waiting == null || waiting.status() != Status.AWAITING_APPROVAL) {
            throw new IllegalStateException(stageId + " is not awaiting approval");
        }
        state.recordApproval(stageId, waiting.inputHash());
        log.append("-", Type.APPROVED, stageId, approver, "inputs " + waiting.inputHash());
    }

    private record Result(Stage stage, Stage.Inputs inputs, Stage.Agent agent, boolean succeeded) {
    }

    public Outcome run(Workflow workflow, String requirement) {
        String runId = UUID.randomUUID().toString();
        log.append(runId, Type.RUN_STARTED, "-", ENGINE, requirement);

        var pending = new ArrayList<>(workflow.stages());
        var done = new HashSet<String>();
        var executed = new ArrayList<Result>();
        boolean failed = false;
        boolean paused = false;
        int running = 0;

        var pool = Executors.newCachedThreadPool();
        try {
            var completions = new ExecutorCompletionService<Result>(pool);
            while (true) {
                boolean progressed = true;
                while (progressed && !failed && !stopRequested) {
                    progressed = false;
                    for (Stage stage : List.copyOf(pending)) {
                        if (!done.containsAll(stage.dependsOn())) {
                            continue;
                        }
                        pending.remove(stage);
                        progressed = true;
                        Stage.Inputs inputs = inputsFor(stage, requirement);
                        String hash = hash(inputs);
                        StageState previous = state.stage(stage.id());
                        if (previous != null && previous.status() == Status.SUCCEEDED
                                && previous.inputHash().equals(hash)) {
                            log.append(runId, Type.STAGE_REUSED, stage.id(), ENGINE, "inputs unchanged");
                            done.add(stage.id());
                        } else if (stage.requiresApproval() && !state.isApproved(stage.id(), hash)) {
                            state.put(stage.id(), new StageState(Status.AWAITING_APPROVAL, hash, null));
                            log.append(runId, Type.APPROVAL_REQUESTED, stage.id(), ENGINE, "inputs " + hash);
                            paused = true;
                        } else {
                            completions.submit(() -> execute(runId, stage, inputs, hash));
                            running++;
                        }
                    }
                }
                if (running == 0) {
                    break;
                }
                Result result = completions.take().get();
                running--;
                if (result.succeeded()) {
                    done.add(result.stage().id());
                    executed.add(result);
                } else {
                    failed = true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopRequested = true;
        } catch (ExecutionException e) {
            throw new IllegalStateException("Engine error", e.getCause());
        } finally {
            pool.shutdown();
        }

        if (failed) {
            rollback(runId, executed);
        }
        Outcome outcome = failed ? Outcome.FAILED
                : stopRequested ? Outcome.STOPPED
                : paused ? Outcome.PAUSED_FOR_APPROVAL
                : Outcome.COMPLETED;
        log.append(runId, Type.RUN_FINISHED, "-", ENGINE, outcome.name());
        return outcome;
    }

    private Result execute(String runId, Stage stage, Stage.Inputs inputs, String hash) {
        log.append(runId, Type.STAGE_STARTED, stage.id(), ENGINE, "inputs " + hash);
        String rejection = violation(stage.entryGates(), inputs, "");
        if (rejection == null) {
            for (int attempt = 1; attempt <= stage.maxAttempts() && !(attempt > 1 && stopRequested); attempt++) {
                if (attempt(runId, stage, stage.agent(), inputs, hash, "attempt " + attempt)) {
                    return new Result(stage, inputs, stage.agent(), true);
                }
            }
            if (stage.fallback() != null && !stopRequested) {
                log.append(runId, Type.FALLBACK_STARTED, stage.id(), ENGINE, "");
                if (attempt(runId, stage, stage.fallback(), inputs, hash, "fallback")) {
                    return new Result(stage, inputs, stage.fallback(), true);
                }
            }
            rejection = "no attempt succeeded";
        } else {
            rejection = "entry gate: " + rejection;
        }
        state.put(stage.id(), new StageState(Status.FAILED, hash, null));
        log.append(runId, Type.STAGE_FAILED, stage.id(), ENGINE, rejection);
        return new Result(stage, inputs, stage.agent(), false);
    }

    private boolean attempt(String runId, Stage stage, Stage.Agent agent, Stage.Inputs inputs,
                            String hash, String label) {
        String problem;
        try {
            String output = agent.execute(inputs);
            problem = violation(stage.exitGates(), inputs, output);
            if (problem == null) {
                state.put(stage.id(), new StageState(Status.SUCCEEDED, hash, output));
                log.append(runId, Type.STAGE_SUCCEEDED, stage.id(), ENGINE, label);
                return true;
            }
            problem = "exit gate: " + problem;
        } catch (Exception e) {
            problem = e.toString();
        }
        log.append(runId, Type.ATTEMPT_FAILED, stage.id(), ENGINE, label + ": " + problem);
        if (undo(runId, stage, agent, inputs)) {
            log.append(runId, Type.ROLLED_BACK, stage.id(), ENGINE, "undid failed " + label);
        }
        return false;
    }

    /** Undoes, newest first, the stages that ran in this run. Reused results are kept. */
    private void rollback(String runId, List<Result> executed) {
        var newestFirst = new ArrayList<>(executed);
        Collections.reverse(newestFirst);
        for (Result result : newestFirst) {
            if (undo(runId, result.stage(), result.agent(), result.inputs())) {
                StageState previous = state.stage(result.stage().id());
                state.put(result.stage().id(), new StageState(Status.ROLLED_BACK, previous.inputHash(), null));
                log.append(runId, Type.ROLLED_BACK, result.stage().id(), ENGINE, "");
            }
        }
    }

    private boolean undo(String runId, Stage stage, Stage.Agent agent, Stage.Inputs inputs) {
        try {
            agent.rollback(inputs);
            return true;
        } catch (Exception e) {
            log.append(runId, Type.ROLLBACK_FAILED, stage.id(), ENGINE, e.toString());
            return false;
        }
    }

    /** A gate that throws counts as a rejection: fail closed. */
    private static String violation(List<Stage.Gate> gates, Stage.Inputs inputs, String output) {
        for (Stage.Gate gate : gates) {
            try {
                var violation = gate.violation(inputs, output);
                if (violation.isPresent()) {
                    return violation.get();
                }
            } catch (RuntimeException e) {
                return "gate error: " + e;
            }
        }
        return null;
    }

    private Stage.Inputs inputsFor(Stage stage, String requirement) {
        var upstream = new TreeMap<String, String>();
        for (String dependency : stage.dependsOn()) {
            upstream.put(dependency, state.stage(dependency).output());
        }
        return new Stage.Inputs(stage.id(), stage.dependsOn().isEmpty() ? requirement : "",
                Collections.unmodifiableMap(upstream));
    }

    private static String hash(Stage.Inputs inputs) {
        try {
            return EventLog.sha256(JSON.writeValueAsString(inputs));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
