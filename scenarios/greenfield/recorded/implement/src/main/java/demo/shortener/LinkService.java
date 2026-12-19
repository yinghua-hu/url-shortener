package demo.shortener;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Optional;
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

    private final LinkStore store;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    LinkService(LinkStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    Link create(String url, String alias) {
        String target = UrlValidator.validate(url);
        if (alias != null) {
            if (!ALIAS.matcher(alias).matches()) {
                throw new IllegalArgumentException("alias must be 3 to 32 letters, digits, '-' or '_'");
            }
            if (alias.equals("swagger")) {
                throw new IllegalArgumentException("alias is reserved");
            }
            Link link = new Link(alias, target, clock.millis(), 0, 0);
            if (!store.create(link)) {
                throw new AliasTaken();
            }
            return link;
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            Link link = new Link(randomCode(), target, clock.millis(), 0, 0);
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
