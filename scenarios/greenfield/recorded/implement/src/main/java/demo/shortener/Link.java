package demo.shortener;

/** A stored link. Times are epoch milliseconds; lastAccessedAt is 0 until the first click. */
public record Link(String code, String url, long createdAt, long clicks, long lastAccessedAt) {
    Link clicked(long at) {
        return new Link(code, url, createdAt, clicks + 1, at);
    }
}
