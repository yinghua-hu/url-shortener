package demo.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Append-only audit trail. Each entry hashes the previous one, so editing or removing
 * an earlier line is detectable. Cutting off the newest lines is not.
 */
public final class EventLog {
    public enum Type {
        RUN_STARTED, STAGE_STARTED, STAGE_SUCCEEDED, STAGE_REUSED, ATTEMPT_FAILED, FALLBACK_STARTED,
        STAGE_FAILED, APPROVAL_REQUESTED, APPROVED, ROLLED_BACK, ROLLBACK_FAILED, STOP_REQUESTED, RUN_FINISHED
    }

    public record Event(long at, String runId, Type type, String stageId, String actor,
                        String detail, String previousHash, String hash) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;
    private final Clock clock;
    private String lastHash;

    public EventLog(Path directory, Clock clock) {
        this.file = directory.resolve("events.jsonl");
        this.clock = clock;
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var existing = read();
        this.lastHash = existing.isEmpty() ? "" : existing.get(existing.size() - 1).hash();
    }

    public synchronized void append(String runId, Type type, String stageId, String actor, String detail) {
        long at = clock.millis();
        String hash = hashOf(at, runId, type, stageId, actor, detail, lastHash);
        var event = new Event(at, runId, type, stageId, actor, detail, lastHash, hash);
        try {
            Files.writeString(file, JSON.writeValueAsString(event) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        lastHash = hash;
    }

    public synchronized List<Event> read() {
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            var events = new ArrayList<Event>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                events.add(JSON.readValue(line, Event.class));
            }
            return events;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** True if every entry matches its hash and links to the one before. */
    public boolean verify() {
        String previous = "";
        for (Event e : read()) {
            String expected = hashOf(e.at(), e.runId(), e.type(), e.stageId(), e.actor(), e.detail(), previous);
            if (!previous.equals(e.previousHash()) || !expected.equals(e.hash())) {
                return false;
            }
            previous = e.hash();
        }
        return true;
    }

    private static String hashOf(Object... fields) {
        try {
            return sha256(JSON.writeValueAsString(fields));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String sha256(String text) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
