package demo.sdlc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Guardrails applied to every file an agent produces, before anything is built or released.
 * This is a static check that catches common mistakes and obvious misuse. It is not a sandbox:
 * code that passes still has to be reviewed, and it is only run in a separate, stripped-down JVM.
 */
final class Policy {
    private static final int MAX_FILES = 40;
    private static final int MAX_FILE_CHARS = 200_000;

    // Security: secrets.
    private static final List<Pattern> SECRETS = List.of(
            Pattern.compile("sk-ant-[A-Za-z0-9_-]{8,}"),
            Pattern.compile("AKIA[0-9A-Z]{16}"),
            Pattern.compile("gh[pousr]_[A-Za-z0-9]{20,}"),
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
            Pattern.compile("(?i)(password|secret|api[_-]?key|token)\\s*[:=]\\s*\"[^\"\\s]{8,}\""));

    // Security: capabilities generated code has no reason to use.
    private static final List<Pattern> FORBIDDEN_CODE = List.of(
            Pattern.compile("\\bRuntime\\.getRuntime\\b"),
            Pattern.compile("\\bProcessBuilder\\b"),
            Pattern.compile("\\bsetAccessible\\b"),
            Pattern.compile("\\bjava\\.lang\\.reflect\\b"),
            Pattern.compile("\\bClass\\.forName\\b"),
            Pattern.compile("\\bClassLoader\\b"),
            Pattern.compile("\\bSystem\\.exit\\b"),
            Pattern.compile("\\bSystem\\.getenv\\b"));

    // Change control: no new dependencies. Imports must come from these packages.
    private static final List<String> ALLOWED_IMPORTS = List.of(
            "java.", "javax.", "com.sun.net.httpserver.", "com.fasterxml.jackson.", "org.junit.", "demo.shortener.");
    private static final Pattern IMPORT = Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([\\w.]+)");
    private static final Pattern TEST = Pattern.compile("@Test\\b");

    private Policy() {
    }

    /**
     * @param baseline        files that exist before this change
     * @param change          files the agent produced
     * @param allowedPrefixes the only places this stage may write
     * @return one message per violation; empty if the change is acceptable
     */
    static List<String> violations(Map<String, String> baseline, Map<String, String> change,
                                   List<String> allowedPrefixes) {
        var problems = new ArrayList<String>();
        if (change.isEmpty()) {
            problems.add("change is empty");
        }
        if (change.size() > MAX_FILES) {
            problems.add("too many files: " + change.size());
        }
        for (var entry : change.entrySet()) {
            String path = entry.getKey();
            String content = entry.getValue();
            if (path.contains("..") || path.startsWith("/") || path.contains("\\") || path.contains(":")
                    || allowedPrefixes.stream().noneMatch(path::startsWith)) {
                problems.add("path not allowed for this stage: " + path);
                continue;
            }
            if (content.length() > MAX_FILE_CHARS) {
                problems.add("file too large: " + path);
            }
            problems.addAll(scan(path, content));
            String before = baseline.get(path);
            if (before != null && path.endsWith(".java") && count(content) < count(before)) {
                problems.add("change control: " + path + " has fewer tests than before (" + count(content)
                        + " < " + count(before) + ")");
            }
        }
        return problems;
    }

    /** Content checks only, for files that were already accepted once. */
    static List<String> scan(String path, String content) {
        var problems = new ArrayList<String>();
        for (Pattern secret : SECRETS) {
            if (secret.matcher(content).find()) {
                problems.add("security: possible secret in " + path);
                break;
            }
        }
        if (path.endsWith(".java")) {
            for (Pattern forbidden : FORBIDDEN_CODE) {
                if (forbidden.matcher(content).find()) {
                    problems.add("security: " + path + " uses forbidden API " + forbidden.pattern());
                }
            }
            Matcher imports = IMPORT.matcher(content);
            while (imports.find()) {
                String name = imports.group(1);
                if (ALLOWED_IMPORTS.stream().noneMatch(name::startsWith)) {
                    problems.add("change control: " + path + " imports " + name + " (new dependency)");
                }
            }
            if (content.contains("HttpServer.create(")
                    && !(content.contains("127.0.0.1") || content.contains("getLoopbackAddress"))) {
                problems.add("compliance: " + path + " must bind the HTTP server to the loopback interface");
            }
        }
        return problems;
    }

    private static int count(String javaSource) {
        int count = 0;
        Matcher matcher = TEST.matcher(javaSource);
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
