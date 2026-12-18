package demo.orchestrator;

import demo.orchestrator.EventLog.Event;

import java.util.HashMap;
import java.util.List;

/**
 * Reliability metrics derived from the audit log, so they can be recomputed and checked.
 *
 * @param stageSuccessRate   succeeded / (succeeded + failed) stage executions
 * @param meanRecoveryMillis mean time from a stage's first failed attempt to its next success
 * @param meanRunMillis      mean end-to-end latency of finished runs, excluding approval waits
 */
public record Metrics(double stageSuccessRate, long retries, long fallbacks, long rollbacks,
                      double meanRecoveryMillis, double meanRunMillis) {

    public static Metrics from(List<Event> events) {
        long succeeded = 0;
        long failed = 0;
        long retries = 0;
        long fallbacks = 0;
        long rollbacks = 0;
        var failingSince = new HashMap<String, Long>();
        var runStarts = new HashMap<String, Long>();
        var recoveries = new java.util.ArrayList<Long>();
        var runs = new java.util.ArrayList<Long>();
        var lastAttemptFailed = new java.util.HashSet<String>();

        for (Event e : events) {
            String key = e.runId() + "/" + e.stageId();
            switch (e.type()) {
                case RUN_STARTED -> runStarts.put(e.runId(), e.at());
                case RUN_FINISHED -> runs.add(e.at() - runStarts.get(e.runId()));
                case ATTEMPT_FAILED -> {
                    failingSince.putIfAbsent(e.stageId(), e.at());
                    // A second or later failure means the previous one was retried.
                    if (!lastAttemptFailed.add(key) && !e.detail().startsWith("fallback")) {
                        retries++;
                    }
                }
                case FALLBACK_STARTED -> fallbacks++;
                case STAGE_SUCCEEDED -> {
                    succeeded++;
                    if (lastAttemptFailed.remove(key) && e.detail().startsWith("attempt")) {
                        retries++;
                    }
                    Long since = failingSince.remove(e.stageId());
                    if (since != null) {
                        recoveries.add(e.at() - since);
                    }
                }
                case STAGE_FAILED -> failed++;
                case ROLLED_BACK -> rollbacks++;
                default -> { }
            }
        }
        long total = succeeded + failed;
        return new Metrics(total == 0 ? 1.0 : (double) succeeded / total, retries, fallbacks, rollbacks,
                mean(recoveries), mean(runs));
    }

    private static double mean(List<Long> values) {
        return values.stream().mapToLong(Long::longValue).average().orElse(0);
    }
}
