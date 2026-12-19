package demo.shortener;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Serves Swagger UI and the OpenAPI document. The document is docs/openapi.yaml, which the build puts on
 * the classpath. Swagger UI itself is loaded by the browser from a CDN, pinned by version and hash.
 */
final class ApiDocs {
    private static final String CDN = "https://unpkg.com/swagger-ui-dist@5.17.14/";

    private static final String PAGE = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <title>URL shortener API</title>
              <link rel="stylesheet" href="%1$sswagger-ui.css" crossorigin="anonymous"
                    integrity="sha384-wxLW6kwyHktdDGr6Pv1zgm/VGJh99lfUbzSn6HNHBENZlCN7W602k9VkGdxuFvPn">
            </head>
            <body>
              <div id="ui">Loading Swagger UI needs internet access. The document is at <a href="/openapi.yaml">/openapi.yaml</a>.</div>
              <script src="%1$sswagger-ui-bundle.js" crossorigin="anonymous"
                      integrity="sha384-wmyclcVGX/WhUkdkATwhaK1X1JtiNrr2EoYJ+diV3vj4v6OC5yCeSu+yW13SYJep"></script>
              <script>SwaggerUIBundle({url: "/openapi.yaml", dom_id: "#ui", validatorUrl: null});</script>
            </body>
            </html>
            """.formatted(CDN);

    private ApiDocs() {
    }

    static boolean matches(String path) {
        return path.equals("/swagger") || path.equals("/openapi.yaml");
    }

    static void send(HttpExchange exchange, String path) throws IOException {
        if (path.equals("/swagger")) {
            write(exchange, 200, "text/html; charset=utf-8", PAGE.getBytes(StandardCharsets.UTF_8));
            return;
        }
        try (InputStream document = ApiDocs.class.getResourceAsStream("/openapi.yaml")) {
            if (document == null) {
                write(exchange, 404, "text/plain; charset=utf-8",
                        "no API document in this build".getBytes(StandardCharsets.UTF_8));
            } else {
                write(exchange, 200, "application/yaml", document.readAllBytes());
            }
        }
    }

    private static void write(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
