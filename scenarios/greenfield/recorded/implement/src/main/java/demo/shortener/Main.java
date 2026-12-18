package demo.shortener;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws IOException {
        int port = 8080;
        Path data = Path.of("data");
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[i + 1]);
                case "--data" -> data = Path.of(args[i + 1]);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        Clock clock = Clock.systemUTC();
        var server = ShortenerServer.start(port, data, new RateLimiter(20, 5, clock), clock);
        System.out.println("Listening on port " + server.port());
    }
}
