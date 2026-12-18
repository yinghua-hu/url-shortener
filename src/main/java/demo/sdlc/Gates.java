package demo.sdlc;

import demo.orchestrator.Stage.Gate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Entry and exit gates for the SDLC stages. Each returns the reason for rejecting, or empty. */
final class Gates {
    private static final Pattern TASK = Pattern.compile("(?m)^- (T\\d+): .*\\(depends: ([^)]*)\\)\\s*$");

    private Gates() {
    }

    /** The document must contain each heading. */
    static Gate sections(String... headings) {
        return (inputs, output) -> {
            for (String heading : headings) {
                if (!output.contains(heading)) {
                    return Optional.of("missing section '" + heading + "'");
                }
            }
            return Optional.empty();
        };
    }

    /** Tasks must be listed as {@code - T1: text (depends: none | T0, T1)} and depend only on earlier tasks. */
    static Gate taskGraph() {
        return (inputs, output) -> {
            Matcher matcher = TASK.matcher(output);
            var defined = new HashSet<String>();
            while (matcher.find()) {
                for (String dependency : matcher.group(2).split(",")) {
                    String name = dependency.strip();
                    if (!name.equals("none") && !defined.contains(name)) {
                        return Optional.of(matcher.group(1) + " depends on " + name + ", which is not an earlier task");
                    }
                }
                defined.add(matcher.group(1));
            }
            return defined.size() < 2 ? Optional.of("fewer than two tasks listed") : Optional.empty();
        };
    }

    /**
     * Policy check of an agent's files against the baseline carried by the codebase stage.
     * Covers paths, secrets, forbidden APIs, new dependencies and weakened tests.
     */
    static Gate policy(List<String> allowedPrefixes) {
        return (inputs, output) -> {
            try {
                var problems = Policy.violations(baseline(inputs), Bundle.files(output), allowedPrefixes);
                return problems.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", problems));
            } catch (IllegalArgumentException e) {
                return Optional.of(e.getMessage());
            }
        };
    }

    /** Baseline plus the change must compile. */
    static Gate compiles() {
        return (inputs, output) -> {
            try {
                var merged = new TreeMap<>(baseline(inputs));
                merged.putAll(Bundle.files(output));
                Build.checkCompiles(merged);
                return Optional.empty();
            } catch (Exception e) {
                return Optional.of(e.getMessage());
            }
        };
    }

    /** Release may only start from a build whose tests passed. */
    static Gate verified() {
        return (inputs, output) -> Bundle.report(inputs.upstream().getOrDefault("verify", "")).contains("tests passed")
                ? Optional.empty() : Optional.of("no passing test run in the verify output");
    }

    /** The released files on disk must pass the same policy and start and serve requests. */
    static Gate released(Path releaseDir) {
        return (inputs, output) -> {
            Map<String, String> files = Bundle.read(releaseDir);
            var problems = new ArrayList<String>();
            files.forEach((path, content) -> problems.addAll(Policy.scan(path, content)));
            if (!problems.isEmpty()) {
                return Optional.of(String.join("; ", problems));
            }
            try {
                Build.smoke(files);
                return Optional.empty();
            } catch (Exception e) {
                return Optional.of(e.getMessage());
            }
        };
    }

    static Map<String, String> baseline(demo.orchestrator.Stage.Inputs inputs) {
        return Bundle.files(inputs.upstream().get("codebase"));
    }
}
