package demo.shortener;

import java.net.URI;
import java.net.URISyntaxException;

/** Decides which URLs may be shortened. */
final class UrlValidator {
    private static final int MAX_LENGTH = 2048;

    private UrlValidator() {
    }

    static String validate(String url) {
        if (url == null || url.isBlank() || url.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("url must be 1 to " + MAX_LENGTH + " characters");
        }
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null) {
                throw new IllegalArgumentException("url must be an absolute http or https URL");
            }
            // ASCII form, so the value is always safe to put in a Location header.
            return uri.toASCIIString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("url is not a valid URI");
        }
    }
}
