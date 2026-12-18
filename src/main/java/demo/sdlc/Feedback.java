package demo.sdlc;

import demo.orchestrator.Stage;

import java.util.Optional;

/**
 * Carries a gate's rejection back to the agent that produced the output, so a retry can fix the
 * specific problem instead of repeating the same attempt. One instance per stage.
 */
final class Feedback {
    private volatile String lastRejection = "";

    /** Wraps a gate so that its rejection is remembered. */
    Stage.Gate listening(Stage.Gate gate) {
        return (inputs, output) -> {
            Optional<String> violation = gate.violation(inputs, output);
            violation.ifPresent(reason -> lastRejection = reason);
            return violation;
        };
    }

    /** The most recent rejection, or empty if the last attempt was not rejected. Cleared when read. */
    String take() {
        String reason = lastRejection;
        lastRejection = "";
        return reason;
    }
}
