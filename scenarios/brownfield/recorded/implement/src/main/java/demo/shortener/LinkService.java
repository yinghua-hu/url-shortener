package demo.shortener;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Creation and resolution rules, independent of HTTP. */
final class LinkService {
    static final class AliasTaken extends RuntimeException {
        AliasTaken() {
            super("alias is already in use");
        }
    }

    private static final String ALPHABET = "23456789abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z0-9_-]{3,32}");

    /** Paths the server routes itself; a link with one of these codes would be unreachable. */
    private static final Set<String> RESERVED = Set.of("api", "health", "swagger");
    private static final long MAX_TTL_SECONDS = 10L * 365 * 24 * 3600;

    private final LinkStore store;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    LinkService(LinkStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    Link create(String url, String alias, Long ttlSeconds) {
        String target = UrlValidator.validate(url);
        if (ttlSeconds != null && (ttlSeconds < 1 || ttlSeconds > MAX_TTL_SECONDS)) {
            throw new IllegalArgumentException("ttlSeconds must be between 1 and " + MAX_TTL_SECONDS);
        }
        long now = clock.millis();
        long expiresAt = ttlSeconds == null ? 0 : now + ttlSeconds * 1000;
        if (alias != null) {
            if (!ALIAS.matcher(alias).matches()) {
                throw new IllegalArgumentException("alias must be 3 to 32 letters, digits, '-' or '_'");
            }
            if (RESERVED.contains(alias)) {
                throw new IllegalArgumentException("alias is reserved");
            }
            Link link = new Link(alias, target, now, 0, 0, expiresAt);
            if (!store.create(link)) {
                throw new AliasTaken();
            }
            return link;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            Link link = new Link(randomCode(), target, now, 0, 0, expiresAt);
            if (store.create(link)) {
                return link;
            }
        }
        throw new IllegalStateException("could not allocate a code");
    }

    Optional<Link> find(String code) {
        return store.find(code);
    }

    void recordClick(String code) {
        store.recordClick(code, clock.millis());
    }

    private String randomCode() {
        var code = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }
}
