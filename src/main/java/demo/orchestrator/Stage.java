package demo.orchestrator;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One node of the workflow graph.
 *
 * @param fallback         tried once after all attempts of {@code agent} fail; may be null
 * @param requiresApproval a human must approve these exact inputs before the stage runs
 */
public record Stage(
        String id,
        List<String> dependsOn,
        Agent agent,
        List<Gate> entryGates,
        List<Gate> exitGates,
        int maxAttempts,
        Agent fallback,
        boolean requiresApproval) {

    public Stage {
        dependsOn = List.copyOf(dependsOn);
        entryGates = List.copyOf(entryGates);
        exitGates = List.copyOf(exitGates);
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1: " + id);
        }
    }

    public static Stage of(String id, Agent agent, String... dependsOn) {
        return new Stage(id, List.of(dependsOn), agent, List.of(), List.of(), 1, null, false);
    }

    public Stage withEntryGate(Gate gate) {
        return new Stage(id, dependsOn, agent, append(entryGates, gate), exitGates, maxAttempts, fallback, requiresApproval);
    }

    public Stage withExitGate(Gate gate) {
        return new Stage(id, dependsOn, agent, entryGates, append(exitGates, gate), maxAttempts, fallback, requiresApproval);
    }

    public Stage withMaxAttempts(int attempts) {
        return new Stage(id, dependsOn, agent, entryGates, exitGates, attempts, fallback, requiresApproval);
    }

    public Stage withFallback(Agent other) {
        return new Stage(id, dependsOn, agent, entryGates, exitGates, maxAttempts, other, requiresApproval);
    }

    public Stage withApproval() {
        return new Stage(id, dependsOn, agent, entryGates, exitGates, maxAttempts, fallback, true);
    }

    private static List<Gate> append(List<Gate> gates, Gate gate) {
        var copy = new java.util.ArrayList<>(gates);
        copy.add(gate);
        return copy;
    }

    /** Does the work of a stage. Implementations may be LLM-backed or deterministic. */
    @FunctionalInterface
    public interface Agent {
        String execute(Inputs inputs) throws Exception;

        /** Undoes side effects. Called after a failed attempt and when a run is rolled back. */
        default void rollback(Inputs inputs) throws Exception {
        }
    }

    /** A check that returns the reason for rejection, or empty to pass. */
    @FunctionalInterface
    public interface Gate {
        Optional<String> violation(Inputs inputs, String output);
    }

    /**
     * Everything a stage may see. Root stages get the requirement; others get only their
     * dependencies' outputs, so the input hash captures exactly what can change the result.
     *
     * @param requirement empty for non-root stages
     */
    public record Inputs(String stageId, String requirement, Map<String, String> upstream) {
    }
}
