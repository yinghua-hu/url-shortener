package demo.sdlc;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Real build, test and smoke checks for generated code. Compilation is in process with annotation
 * processing off. Anything that executes generated code runs in a separate JVM with secrets
 * removed from its environment and a time limit.
 */
final class Build {
    private static final Pattern SUCCESSFUL = Pattern.compile("(\\d+) tests successful");
    private static final Pattern FAILED = Pattern.compile("(\\d+) tests failed");
    private static final Pattern SECRET_ENV = Pattern.compile("(?i).*(KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|AUTH|COOKIE|SESSION|ANTHROPIC|AWS_|GITHUB|GH_|NPM_).*");
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(180);

    private Build() {
    }

    /** Compiles the files into a fresh output directory; throws with the compiler messages on failure. */
    static Path compile(Map<String, String> files, boolean includeTests, Path work) throws IOException {
        Bundle.write(files, work);
        List<Path> sources = new ArrayList<>();
        for (String prefix : includeTests ? List.of("src/main/java", "src/test/java") : List.of("src/main/java")) {
            Path root = work.resolve(prefix);
            if (Files.isDirectory(root)) {
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(p -> p.toString().endsWith(".java")).forEach(sources::add);
                }
            }
        }
        if (sources.isEmpty()) {
            throw new IllegalStateException("no Java sources to compile");
        }
        Path out = work.resolve("out");
        Files.createDirectories(out);
        // The service serves its own API document, so it goes on the classpath next to the classes.
        String apiDocument = files.get("docs/openapi.yaml");
        if (apiDocument != null) {
            Files.writeString(out.resolve("openapi.yaml"), apiDocument, StandardCharsets.UTF_8);
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("a JDK is required: no system Java compiler");
        }
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        boolean ok;
        try (var fileManager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var options = List.of("-proc:none", "--release", "17", "-d", out.toString(),
                    "-cp", classpath());
            ok = compiler.getTask(null, fileManager, diagnostics, options, null,
                    fileManager.getJavaFileObjectsFromPaths(sources)).call();
        }
        if (!ok) {
            var errors = new ArrayList<String>();
            for (var d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR && errors.size() < 15) {
                    String file = d.getSource() == null ? "?" : work.relativize(Path.of(d.getSource().toUri())).toString();
                    errors.add(file + ":" + d.getLineNumber() + ": " + d.getMessage(null));
                }
            }
            throw new IllegalStateException("compilation failed:\n" + String.join("\n", errors));
        }
        return out;
    }

    /** Compiles main code only. Used as an exit gate so an agent can be told what to fix. */
    static void checkCompiles(Map<String, String> files) throws IOException {
        Path work = Files.createTempDirectory("sdlc-compile");
        try {
            compile(files, false, work);
        } finally {
            Bundle.deleteTree(work);
        }
    }

    /** Compiles everything and runs all tests in a separate JVM. Returns a one-line summary. */
    static String compileAndTest(Map<String, String> files) throws IOException, InterruptedException {
        Path work = Files.createTempDirectory("sdlc-test");
        try {
            Path out = compile(files, true, work);
            Path log = work.resolve("test-output.txt");
            Process process = java(work, log, List.of("-Xmx512m", "-XX:+ExitOnOutOfMemoryError", "-cp", out + File.pathSeparator + classpath(),
                    "org.junit.platform.console.ConsoleLauncher", "execute", "--scan-classpath", out.toString(),
                    "--disable-banner", "--disable-ansi-colors", "--details=summary", "--fail-if-no-tests"));
            if (!process.waitFor(TEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("tests exceeded " + TEST_TIMEOUT.toSeconds() + "s and were killed");
            }
            String output = Files.readString(log, StandardCharsets.UTF_8);
            int passed = firstNumber(SUCCESSFUL, output);
            int failed = firstNumber(FAILED, output);
            if (process.exitValue() != 0 || failed > 0) {
                List<String> lines = output.lines().toList();
                throw new IllegalStateException("tests failed (" + failed + " failed, " + passed + " passed):\n"
                        + String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size())));
            }
            return passed + " tests passed, 0 failed";
        } finally {
            Bundle.deleteTree(work);
        }
    }

    /** Starts the service from the given files and checks that it really serves traffic. */
    static void smoke(Map<String, String> files) throws Exception {
        Path work = Files.createTempDirectory("sdlc-smoke");
        Process process = null;
        try {
            Path out = compile(files, false, work);
            process = start(out, 0, work.resolve("data"), null);
            var port = new CompletableFuture<Integer>();
            Process running = process;
            Thread reader = new Thread(() -> {
                try (var lines = new BufferedReader(new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = lines.readLine()) != null) {
                        Matcher match = Pattern.compile("Listening on port (\\d+)").matcher(line);
                        if (match.find()) {
                            port.complete(Integer.parseInt(match.group(1)));
                        }
                    }
                } catch (IOException ignored) {
                    // process ended
                }
                port.completeExceptionally(new IllegalStateException("service exited before listening"));
            });
            reader.setDaemon(true);
            reader.start();
            String base = "http://127.0.0.1:" + port.get(20, TimeUnit.SECONDS);

            var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            var health = client.send(request(base + "/health").GET().build(), HttpResponse.BodyHandlers.ofString());
            expect(health.statusCode() == 200, "GET /health returned " + health.statusCode());
            var create = client.send(request(base + "/api/links").POST(HttpRequest.BodyPublishers.ofString(
                    "{\"url\":\"https://example.com/smoke\",\"alias\":\"smoke\"}")).build(), HttpResponse.BodyHandlers.ofString());
            expect(create.statusCode() == 201, "POST /api/links returned " + create.statusCode());
            var redirect = client.send(request(base + "/smoke").GET().build(), HttpResponse.BodyHandlers.ofString());
            expect(redirect.statusCode() == 302
                    && redirect.headers().firstValue("Location").orElse("").equals("https://example.com/smoke"),
                    "GET /smoke returned " + redirect.statusCode());
        } finally {
            if (process != null) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            Bundle.deleteTree(work);
        }
    }

    /** Compiles the files and runs the service in the foreground. */
    static void serve(Map<String, String> files, int port, Path data) throws Exception {
        Path work = Files.createTempDirectory("sdlc-serve");
        try {
            Path out = compile(files, false, work);
            Process process = start(out, port, data, ProcessBuilder.Redirect.INHERIT);
            Runtime.getRuntime().addShutdownHook(new Thread(process::destroyForcibly));
            process.waitFor();
        } finally {
            Bundle.deleteTree(work);
        }
    }

    private static Process start(Path out, int port, Path data, ProcessBuilder.Redirect output) throws IOException {
        var command = new ArrayList<String>();
        command.add(javaBinary());
        command.addAll(List.of("-Xmx256m", "-XX:+ExitOnOutOfMemoryError", "-cp", out + File.pathSeparator + classpath(),
                "demo.shortener.Main", "--port", String.valueOf(port), "--data", data.toString()));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeIf(name -> SECRET_ENV.matcher(name).matches());
        if (output != null) {
            builder.redirectOutput(output);
        }
        return builder.start();
    }

    private static Process java(Path work, Path log, List<String> args) throws IOException {
        var command = new ArrayList<String>();
        command.add(javaBinary());
        command.addAll(args);
        var builder = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().keySet().removeIf(name -> SECRET_ENV.matcher(name).matches());
        return builder.start();
    }

    /**
     * The classpath of this JVM, absolute, with any 'dir/*' entry expanded: the launcher expands it for itself
     * but leaves it unexpanded in the system property, and a child JVM given it would find nothing.
     */
    static String classpath() {
        var entries = new ArrayList<String>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (entry.endsWith("*")) {
                File[] jars = new File(entry.substring(0, entry.length() - 1)).listFiles(
                        (dir, name) -> name.endsWith(".jar") || name.endsWith(".JAR"));
                if (jars != null) {
                    for (File jar : jars) {
                        entries.add(jar.getAbsolutePath());
                    }
                }
            } else if (!entry.isEmpty()) {
                entries.add(new File(entry).getAbsolutePath());
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    private static String javaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
    }

    private static void expect(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("smoke test failed: " + message);
        }
    }

    private static int firstNumber(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }
}
