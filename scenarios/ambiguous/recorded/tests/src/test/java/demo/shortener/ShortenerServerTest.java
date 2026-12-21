package demo.shortener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShortenerServerTest {
    @TempDir
    Path data;

    private final HttpClient client = HttpClient.newHttpClient();
    private ShortenerServer server;

    @BeforeEach
    void start() throws IOException {
        UrlValidator.useResolver(host -> switch (host) {
            case "rebind.example" -> new java.net.InetAddress[] {java.net.InetAddress.getByAddress(new byte[] {10, 0, 0, 5})};
            case "mixed.example" -> new java.net.InetAddress[] {java.net.InetAddress.getByAddress(new byte[] {(byte) 93, (byte) 184, (byte) 216, 34}),
                    java.net.InetAddress.getByAddress(new byte[] {127, 0, 0, 1})};
            case "ula.example" -> new java.net.InetAddress[] {java.net.InetAddress.getByAddress(new byte[] {(byte) 0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1})};
            case "nxdomain.example" -> throw new java.net.UnknownHostException(host);
            default -> new java.net.InetAddress[] {java.net.InetAddress.getByAddress(new byte[] {(byte) 93, (byte) 184, (byte) 216, 34})};
        });
        server = ShortenerServer.start(0, data, new RateLimiter(5, 0.001, Clock.systemUTC()), Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        UrlValidator.useResolver(null);
        server.close();
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) throws IOException {
        return new ObjectMapper().readTree(response.body());
    }

    @Test
    void createsRedirectsAndCounts() throws Exception {
        var created = send("POST", "/api/links", "{\"url\":\"https://example.com/a?b=1\"}");
        assertEquals(201, created.statusCode());
        String code = json(created).get("code").asText();

        var redirect = send("GET", "/" + code, null);
        assertEquals(302, redirect.statusCode());
        assertEquals("https://example.com/a?b=1", redirect.headers().firstValue("Location").orElseThrow());

        var stats = json(send("GET", "/api/links/" + code + "/stats", null));
        assertEquals(1, stats.get("clicks").asLong());
        assertTrue(stats.get("lastAccessedAt").asLong() > 0);
    }

    @Test
    void linksAndCountsSurviveRestartEvenAfterAPartialWrite() throws Exception {
        send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"keep\"}");
        send("GET", "/keep", null);
        stop();
        Files.writeString(data.resolve("links.jsonl"), "{\"type\":\"cre", StandardOpenOption.APPEND);
        start();

        assertEquals(1, json(send("GET", "/api/links/keep/stats", null)).get("clicks").asLong());
        assertEquals(201, send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"next\"}").statusCode());
        stop();
        start();
        assertEquals(302, send("GET", "/next", null).statusCode());
    }

    @Test
    void rejectsBadInput() throws Exception {
        assertEquals(400, send("POST", "/api/links", "{\"url\":\"javascript:alert(1)\"}").statusCode());
        assertEquals(400, send("POST", "/api/links", "not json").statusCode());
        assertEquals(404, send("GET", "/missing", null).statusCode());
        send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"mine\"}");
        assertEquals(409, send("POST", "/api/links", "{\"url\":\"https://example.org\",\"alias\":\"mine\"}").statusCode());
    }

    @Test
    void expiredLinksReturnGoneButKeepStats() throws Exception {
        send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"brief\",\"ttlSeconds\":1}");
        assertEquals(302, send("GET", "/brief", null).statusCode());
        Thread.sleep(1100);
        assertEquals(410, send("GET", "/brief", null).statusCode());
        assertEquals(1, json(send("GET", "/api/links/brief/stats", null)).get("clicks").asLong());
    }

    @Test
    void rejectsReservedAliasAndBadLifetime() throws Exception {
        assertEquals(400, send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"health\"}").statusCode());
        assertEquals(400, send("POST", "/api/links", "{\"url\":\"https://example.com\",\"ttlSeconds\":0}").statusCode());
        assertEquals(400, send("POST", "/api/links", "{\"url\":\"https://example.com\",\"ttlSeconds\":\"soon\"}").statusCode());
    }

    @Test
    void readsJournalsWrittenBeforeExpiryExisted() throws Exception {
        stop();
        Files.writeString(data.resolve("links.jsonl"),
                "{\"type\":\"create\",\"code\":\"old\",\"url\":\"https://example.com\",\"at\":1}\n");
        start();
        assertEquals(302, send("GET", "/old", null).statusCode());
    }

    @Test
    void rejectsLocalAndDeceptiveDestinations() throws Exception {
        String[] unsafe = {"http://localhost/x", "http://127.0.0.1", "http://127.1", "http://2130706433",
                "http://10.0.0.5", "http://192.168.1.1", "http://169.254.169.254/latest/meta-data",
                "http://[::1]/", "http://printer.local", "https://bank.example@evil.example/"};
        for (String url : unsafe) {
            stop();
            start(); // fresh rate limiter
            assertEquals(400, send("POST", "/api/links", "{\"url\":\"" + url + "\"}").statusCode(), url);
        }
        assertEquals(201, send("POST", "/api/links", "{\"url\":\"http://93.184.216.34/\"}").statusCode());
    }

    @Test
    void redirectsDoNotLeakTheReferrer() throws Exception {
        send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"quiet\"}");
        assertEquals("no-referrer", send("GET", "/quiet", null).headers().firstValue("Referrer-Policy").orElseThrow());
    }

    @Test
    void servesSwaggerUiAndReservesItsPath() throws Exception {
        var page = send("GET", "/swagger", null);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("SwaggerUIBundle"));
        assertEquals(400, send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"swagger\"}").statusCode());
    }

    @Test
    void limitsCreateRate() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertEquals(201, send("POST", "/api/links", "{\"url\":\"https://example.com\"}").statusCode());
        }
        var limited = send("POST", "/api/links", "{\"url\":\"https://example.com\"}");
        assertEquals(429, limited.statusCode());
        assertTrue(limited.headers().firstValue("Retry-After").isPresent());
    }

    @Test
    void apiAnswersCannotBeCachedOrRendered() throws Exception {
        var created = send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":\"cachetest\"}");
        for (var response : java.util.List.of(created, send("GET", "/api/links/cachetest/stats", null),
                send("GET", "/nope-nope", null))) {
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(response.headers().firstValue("Content-Security-Policy").orElseThrow().contains("default-src 'none'"));
        }
    }

    @Test
    void refusesNonStringFieldsInsteadOfCoercingThem() throws Exception {
        assertEquals(400, send("POST", "/api/links", "{\"url\":123}").statusCode());
        assertEquals(400, send("POST", "/api/links", "{\"url\":[\"https://example.com\"]}").statusCode());
        assertEquals(400, send("POST", "/api/links", "{\"url\":\"https://example.com\",\"alias\":12345}").statusCode());
        assertEquals(400, send("POST", "/api/links", "[]").statusCode());
    }

    @Test
    void rejectsNamesThatResolveToPrivateAddresses() throws Exception {
        for (String host : new String[] {"rebind.example", "mixed.example", "ula.example", "nxdomain.example"}) {
            stop();
            start(); // fresh rate limiter
            assertEquals(400, send("POST", "/api/links", "{\"url\":\"https://" + host + "/x\"}").statusCode(), host);
        }
        assertEquals(201, send("POST", "/api/links", "{\"url\":\"https://public.example/x\"}").statusCode());
    }

    @Test
    void classifiesAddresses() throws Exception {
        for (String ip : new String[] {"0.0.0.0", "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1", "169.254.169.254",
                "100.64.0.1", "198.18.0.1", "224.0.0.1", "255.255.255.255", "::1", "fe80::1", "fc00::1", "fd12::1",
                "::ffff:10.0.0.1", "2001:db8::1"}) {
            assertEquals(false, UrlValidator.isPublic(java.net.InetAddress.getByName(ip)), ip);
        }
        for (String ip : new String[] {"93.184.216.34", "8.8.8.8", "172.32.0.1", "2606:2800:220:1::1"}) {
            assertEquals(true, UrlValidator.isPublic(java.net.InetAddress.getByName(ip)), ip);
        }
    }
}
