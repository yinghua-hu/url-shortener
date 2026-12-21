package demo.sdlc;

import demo.orchestrator.Stage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyTest {
    private static final List<String> MAIN = List.of(Sdlc.MAIN);

    private static List<String> check(Map<String, String> baseline, Map<String, String> change) {
        return Policy.violations(baseline, change, MAIN);
    }

    private static Map<String, String> one(String name, String content) {
        return Map.of(Sdlc.MAIN + name, content);
    }

    @Test
    void acceptsOrdinaryCode() {
        assertEquals(List.of(), check(Map.of(), one("A.java", "package demo.shortener;\nimport java.util.List;\nclass A {}")));
    }

    @Test
    void rejectsSecrets() {
        for (String secret : List.of("sk-ant-api03-abcdefghij", "AKIAABCDEFGHIJKLMNOP",
                "String password = \"hunter2hunter2\";", "-----BEGIN RSA PRIVATE KEY-----")) {
            var problems = check(Map.of(), one("A.java", "class A { String s = \"" + secret.replace("\"", "'") + "\"; } // " + secret));
            assertTrue(problems.stream().anyMatch(p -> p.contains("secret")), secret + " -> " + problems);
        }
    }

    @Test
    void rejectsForbiddenApisAndNewDependencies() {
        var problems = check(Map.of(), one("A.java",
                "import org.apache.commons.lang3.StringUtils;\nclass A { void f() { Runtime.getRuntime().exec(\"x\"); } }"));
        assertTrue(problems.stream().anyMatch(p -> p.contains("forbidden API")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("new dependency")), problems.toString());
    }

    @Test
    void rejectsWritesOutsideTheStagesArea() {
        for (String path : List.of("pom.xml", "../outside/A.java", "/etc/passwd", Sdlc.TEST + "T.java", "src\\main\\A.java")) {
            assertEquals(1, check(Map.of(), Map.of(path, "x")).size(), path);
        }
    }

    @Test
    void rejectsServerThatListensOnAllInterfaces() {
        var problems = check(Map.of(), one("S.java", "class S { void f() { HttpServer.create(new InetSocketAddress(80), 0); } }"));
        assertTrue(problems.stream().anyMatch(p -> p.contains("loopback")), problems.toString());
    }

    @Test
    void rejectsWeakeningExistingTests() {
        String before = "class T { @Test void a() {} @Test void b() {} }";
        var problems = Policy.violations(Map.of(Sdlc.TEST + "T.java", before),
                Map.of(Sdlc.TEST + "T.java", "class T { @Test void a() {} }"), List.of(Sdlc.TEST));
        assertTrue(problems.stream().anyMatch(p -> p.contains("fewer tests")), problems.toString());
    }

    @Test
    void rejectsForbiddenApisHiddenByEscapesCommentsOrSpacing() {
        for (String code : List.of(
                "class A { void f() { \\u0052untime.getRuntime(); } }",
                "class A { void f() { Runtime /* x */ . getRuntime(); } }",
                "class A { void f() { Runtime\n  .getRuntime(); } }",
                "class A { void f() { java.lang.invoke.MethodHandles.lookup(); } }",
                "class A { void f() { System.setProperty(\"a\", \"b\"); } }")) {
            assertTrue(check(Map.of(), one("A.java", code)).stream().anyMatch(p -> p.startsWith("security")), code);
        }
    }

    @Test
    void rejectsOutboundNetworkCallsInMainCodeButNotInTests() {
        String client = "import java.net.http.HttpClient;\nclass A { Object c = HttpClient.newHttpClient(); }";
        assertTrue(check(Map.of(), one("A.java", client)).stream().anyMatch(p -> p.contains("outbound")));
        assertTrue(check(Map.of(), one("S.java", "class S { Object s = new java.net.Socket(); }")).stream()
                .anyMatch(p -> p.contains("outbound")));
        assertEquals(List.of(), Policy.violations(Map.of(), Map.of(Sdlc.TEST + "T.java", client), List.of(Sdlc.TEST)));
    }

    @Test
    void loopbackBindMustBeTheAddressPassedToTheServer() {
        // A mention of the address elsewhere (a comment) must not satisfy the check.
        String sneaky = "class S { // 127.0.0.1\n void f() { HttpServer.create(new InetSocketAddress(port), 0); } }";
        assertTrue(check(Map.of(), one("S.java", sneaky)).stream().anyMatch(p -> p.contains("loopback")));
        String wildcard = "class S { void f() { HttpServer.create(new InetSocketAddress(\"0.0.0.0\", 80), 0); } }";
        assertTrue(check(Map.of(), one("S.java", wildcard)).stream().anyMatch(p -> p.contains("loopback")));
        for (String ok : List.of("new InetSocketAddress(\"127.0.0.1\", port)",
                "new InetSocketAddress(InetAddress.getLoopbackAddress(), port)")) {
            assertEquals(List.of(), check(Map.of(), one("S.java",
                    "class S { void f() { HttpServer.create(" + ok + ", 0); } }")));
        }
    }

    @Test
    void rejectsMoreKindsOfSecret() {
        for (String secret : List.of("xoxb-1234567890-abcdef", "AIza" + "A".repeat(35),
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc_def-ghi")) {
            assertTrue(check(Map.of(), one("A.java", "// " + secret)).stream().anyMatch(p -> p.contains("secret")), secret);
        }
    }

    @Test
    void emptyChangeIsRejected() {
        assertEquals(List.of("change is empty"), check(Map.of(), Map.of()));
    }

    @Test
    void taskGraphMustDependOnEarlierTasksOnly() {
        Stage.Gate gate = Gates.taskGraph();
        var inputs = new Stage.Inputs("design", "", Map.of());
        assertEquals(Optional.empty(), gate.violation(inputs, "- T1: a (depends: none)\n- T2: b (depends: T1)\n"));
        assertTrue(gate.violation(inputs, "- T1: a (depends: T2)\n- T2: b (depends: none)\n").isPresent());
        assertTrue(gate.violation(inputs, "- T1: only one (depends: none)\n").isPresent());
    }

    @Test
    void bundleRefusesToWriteOutsideItsDirectory(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        assertThrows(IllegalArgumentException.class, () -> Bundle.write(Map.of("../escape.txt", "x"), dir));
    }
}
