package demo.sdlc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * A set of files as a stage output. Stage outputs are plain strings so the engine can hash and
 * persist them; a bundle is JSON of the form {@code {"report": "...", "files": {path: content}}}.
 * Paths always use '/' and are relative to the project root.
 */
final class Bundle {
    private static final ObjectMapper JSON = new ObjectMapper();

    private Bundle() {
    }

    static String toJson(Map<String, String> files) {
        return toJson("", files);
    }

    static String toJson(String report, Map<String, String> files) {
        ObjectNode node = JSON.createObjectNode();
        if (!report.isEmpty()) {
            node.put("report", report);
        }
        ObjectNode map = node.putObject("files");
        new TreeMap<>(files).forEach(map::put);
        return node.toString();
    }

    static Map<String, String> files(String json) {
        var files = new TreeMap<String, String>();
        try {
            JsonNode node = JSON.readTree(json).path("files");
            node.fields().forEachRemaining(entry -> files.put(entry.getKey(), entry.getValue().asText()));
        } catch (IOException e) {
            throw new IllegalArgumentException("not a bundle: " + e.getMessage());
        }
        return files;
    }

    static String report(String json) {
        try {
            return JSON.readTree(json).path("report").asText("");
        } catch (IOException e) {
            return "";
        }
    }

    static boolean isBundle(String text) {
        return text != null && text.startsWith("{") && text.contains("\"files\"");
    }

    static Map<String, String> read(Path dir) {
        var files = new TreeMap<String, String>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path file : (Iterable<Path>) walk.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))::iterator) {
                files.put(dir.relativize(file).toString().replace('\\', '/'),
                        Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    /** Writes files under dir. Refuses paths that would land outside it. */
    static void write(Map<String, String> files, Path dir) {
        Path root = dir.toAbsolutePath().normalize();
        try {
            for (var entry : files.entrySet()) {
                Path target = root.resolve(entry.getKey()).normalize();
                if (!target.startsWith(root)) {
                    throw new IllegalArgumentException("path escapes the workspace: " + entry.getKey());
                }
                Files.createDirectories(target.getParent());
                Files.writeString(target, entry.getValue(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
