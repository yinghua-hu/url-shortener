package demo.shortener;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** HTTP layer. Listens on the loopback interface only. */
public final class ShortenerServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY = 8192;
    private static final Pattern STATS = Pattern.compile("/api/links/([A-Za-z0-9_-]+)/stats");
    private static final Pattern REDIRECT = Pattern.compile("/([A-Za-z0-9_-]+)");

    private final HttpServer http;
    private final ExecutorService pool = Executors.newFixedThreadPool(16);
    private final LinkService links;
    private final RateLimiter limiter;
    private final Clock clock;

    private ShortenerServer(HttpServer http, LinkService links, RateLimiter limiter, Clock clock) {
        this.http = http;
        this.links = links;
        this.limiter = limiter;
        this.clock = clock;
    }

    public static ShortenerServer start(int port, Path dataDir, RateLimiter limiter, Clock clock) throws IOException {
        var links = new LinkService(new LinkStore(dataDir), clock);
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        var server = new ShortenerServer(http, links, limiter, clock);
        http.createContext("/", server::handle);
        http.setExecutor(server.pool);
        http.start();
        return server;
    }

    public int port() {
        return http.getAddress().getPort();
    }

    @Override
    public void close() {
        http.stop(0);
        pool.shutdown();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                route(exchange);
            } catch (LinkService.AliasTaken e) {
                error(exchange, 409, e.getMessage());
            } catch (IllegalArgumentException e) {
                error(exchange, 400, e.getMessage());
            } catch (RuntimeException e) {
                System.err.println("Request failed: " + e);
                error(exchange, 500, "internal error");
            }
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        var stats = STATS.matcher(path);
        var redirect = REDIRECT.matcher(path);
        if (ApiDocs.matches(path) && method.equals("GET")) {
            ApiDocs.send(exchange, path);
        } else if (path.equals("/health") && method.equals("GET")) {
            send(exchange, 200, Map.of("status", "up"));
        } else if (path.equals("/api/links") && method.equals("POST")) {
            create(exchange);
        } else if (stats.matches() && method.equals("GET")) {
            var link = links.find(stats.group(1));
            if (link.isEmpty()) {
                error(exchange, 404, "unknown code");
            } else {
                send(exchange, 200, view(link.get()));
            }
        } else if (redirect.matches() && method.equals("GET")) {
            var link = links.find(redirect.group(1));
            if (link.isEmpty()) {
                error(exchange, 404, "unknown code");
            } else if (link.get().expiredAt(clock.millis())) {
                error(exchange, 410, "link has expired");
            } else {
                links.recordClick(link.get().code());
                exchange.getResponseHeaders().set("Location", link.get().url());
                exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
                exchange.sendResponseHeaders(302, -1);
            }
        } else {
            error(exchange, 404, "not found");
        }
    }

    private void create(HttpExchange exchange) throws IOException {
        if (!limiter.tryAcquire(exchange.getRemoteAddress().getAddress().getHostAddress())) {
            exchange.getResponseHeaders().set("Retry-After", "1");
            error(exchange, 429, "rate limit exceeded");
            return;
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            error(exchange, 413, "request body too large");
            return;
        }
        JsonNode request;
        try {
            request = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("body must be JSON");
        }
        JsonNode ttl = request.path("ttlSeconds");
        boolean noTtl = ttl.isMissingNode() || ttl.isNull();
        if (!noTtl && !(ttl.isIntegralNumber() && ttl.canConvertToLong())) {
            throw new IllegalArgumentException("ttlSeconds must be a whole number");
        }
        Link link = links.create(text(request, "url"), text(request, "alias"),
                noTtl ? null : ttl.asLong());
        send(exchange, 201, view(link));
    }

    /** A string field, or null when absent. Numbers, objects and arrays are refused, not coerced. */
    private static String text(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(field + " must be a string");
        }
        return value.asText();
    }

    private static Map<String, Object> view(Link link) {
        var view = new LinkedHashMap<String, Object>();
        view.put("code", link.code());
        view.put("url", link.url());
        view.put("shortPath", "/" + link.code());
        view.put("createdAt", link.createdAt());
        view.put("clicks", link.clicks());
        view.put("lastAccessedAt", link.lastAccessedAt());
        view.put("expiresAt", link.expiresAt());
        return view;
    }

    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, Map.of("error", message));
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        // API answers are never cached and can never be rendered or framed as a page.
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
