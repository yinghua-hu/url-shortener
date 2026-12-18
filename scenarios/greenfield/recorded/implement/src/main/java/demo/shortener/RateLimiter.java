package demo.shortener;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/** Token bucket per client. The number of tracked clients is bounded. */
public final class RateLimiter {
    private static final int MAX_CLIENTS = 10_000;

    private record Bucket(double tokens, long updatedAt) {
    }

    private final int capacity;
    private final double refillPerMilli;
    private final Clock clock;
    private final Map<String, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
            return size() > MAX_CLIENTS;
        }
    };

    public RateLimiter(int capacity, double refillPerSecond, Clock clock) {
        this.capacity = capacity;
        this.refillPerMilli = refillPerSecond / 1000;
        this.clock = clock;
    }

    public synchronized boolean tryAcquire(String client) {
        long now = clock.millis();
        Bucket bucket = buckets.getOrDefault(client, new Bucket(capacity, now));
        double tokens = Math.min(capacity, bucket.tokens() + (now - bucket.updatedAt()) * refillPerMilli);
        boolean allowed = tokens >= 1;
        buckets.put(client, new Bucket(allowed ? tokens - 1 : tokens, now));
        return allowed;
    }
}
