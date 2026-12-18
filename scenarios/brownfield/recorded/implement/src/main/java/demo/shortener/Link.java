package demo.shortener;

/** A stored link. Times are epoch milliseconds; lastAccessedAt is 0 until the first click; expiresAt is 0 for links that never expire. */
public record Link(String code, String url, long createdAt, long clicks, long lastAccessedAt,
                   long expiresAt) {
    Link clicked(long at) {
        return new Link(code, url, createdAt, clicks + 1, at, expiresAt);
    }

    boolean expiredAt(long now) {
        return expiresAt != 0 && now >= expiresAt;
    }
}
