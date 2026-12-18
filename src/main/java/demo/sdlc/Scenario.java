package demo.sdlc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A requirement plus the code it starts from. The baseline file lists earlier scenarios whose
 * recorded output is applied in order, so brownfield work starts from what greenfield produced.
 */
record Scenario(String name, Path dir, List<String> baseline, Path root) {
    static final List<String> NAMES = List.of("greenfield", "brownfield", "ambiguous");

    static Scenario load(Path root, String name) {
        Path dir = root.resolve(name);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("unknown scenario " + name + "; choose from " + NAMES);
        }
        try {
            Path baseline = dir.resolve("baseline");
            List<String> earlier = Files.exists(baseline)
                    ? Files.readAllLines(baseline).stream().map(String::strip).filter(s -> !s.isEmpty()).toList()
                    : List.of();
            return new Scenario(name, dir, earlier, root);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String requirement() {
        try {
            return Files.readString(dir.resolve("requirement.md")).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Path recorded() {
        return dir.resolve("recorded");
    }

    /** The code, tests and docs this scenario starts from. Empty for greenfield. */
    Map<String, String> baselineFiles() {
        var files = new TreeMap<String, String>();
        for (String earlier : baseline) {
            Path recorded = root.resolve(earlier).resolve("recorded");
            for (String part : List.of("implement", "tests", "docs")) {
                files.putAll(Bundle.read(recorded.resolve(part)));
            }
        }
        return files;
    }
}
