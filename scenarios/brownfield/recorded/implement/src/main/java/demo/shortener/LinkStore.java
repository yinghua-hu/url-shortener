package demo.shortener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** In-memory index over an append-only journal that is replayed on startup. */
public final class LinkStore {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path journal;
    private final Map<String, Link> links = new HashMap<>();

    public LinkStore(Path directory) {
        this.journal = directory.resolve("links.jsonl");
        try {
            Files.createDirectories(directory);
            if (Files.exists(journal)) {
                replay();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Stores the link unless the code is taken. */
    public synchronized boolean create(Link link) {
        if (links.containsKey(link.code())) {
            return false;
        }
        append(Map.of("type", "create", "code", link.code(), "url", link.url(), "at", link.createdAt(),
                "expiresAt", link.expiresAt()));
        links.put(link.code(), link);
        return true;
    }

    public synchronized Optional<Link> find(String code) {
        return Optional.ofNullable(links.get(code));
    }

    public synchronized void recordClick(String code, long at) {
        append(Map.of("type", "click", "code", code, "at", at));
        links.computeIfPresent(code, (key, link) -> link.clicked(at));
    }

    private void replay() throws IOException {
        String content = Files.readString(journal);
        // A crash can leave a partial last line; drop it so later appends start cleanly.
        String complete = content.substring(0, content.lastIndexOf('\n') + 1);
        if (complete.length() != content.length()) {
            Files.writeString(journal, complete);
        }
        for (String line : complete.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode entry = JSON.readTree(line);
            String code = entry.get("code").asText();
            long at = entry.get("at").asLong();
            if (entry.get("type").asText().equals("create")) {
                // Entries written before expiry existed have no expiresAt: they never expire.
                long expiresAt = entry.path("expiresAt").asLong(0);
                links.put(code, new Link(code, entry.get("url").asText(), at, 0, 0, expiresAt));
            } else {
                links.computeIfPresent(code, (key, link) -> link.clicked(at));
            }
        }
    }

    private void append(Map<String, Object> entry) {
        try {
            Files.writeString(journal, JSON.writeValueAsString(entry) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
