package demo.shortener;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;

/** Decides which URLs may be shortened. */
final class UrlValidator {
    private static final int MAX_LENGTH = 2048;
    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final Pattern IPV4 =
            Pattern.compile(OCTET + "\\." + OCTET + "\\." + OCTET + "\\." + OCTET);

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
            if (uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException("url must not contain user information");
            }
            if (isLocal(uri.getHost())) {
                throw new IllegalArgumentException("url must not point to a local or private host");
            }
            // ASCII form, so the value is always safe to put in a Location header.
            return uri.toASCIIString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("url is not a valid URI");
        }
    }

    /**
     * Checks the written host only; no DNS lookup is made, so a public name that resolves to a
     * private address is still accepted.
     */
    private static boolean isLocal(String host) {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
        }
        if (name.startsWith("[")) {
            // IPv6 literal: loopback, unspecified, link-local, unique-local and IPv4-mapped.
            return name.startsWith("[::") || name.startsWith("[fe8") || name.startsWith("[fe9")
                    || name.startsWith("[fea") || name.startsWith("[feb") || name.startsWith("[fc")
                    || name.startsWith("[fd") || name.startsWith("[0:");
        }
        if (name.equals("localhost") || name.endsWith(".localhost") || name.endsWith(".local")
                || name.endsWith(".internal")) {
            return true;
        }
        // Browsers read numeric forms such as 2130706433, 0x7f.1 or 127.1 as IPv4 addresses.
        String last = name.substring(name.lastIndexOf('.') + 1);
        if (!last.matches("[0-9]+|0x[0-9a-f]*")) {
            return false;
        }
        var match = IPV4.matcher(name);
        if (!match.matches()) {
            return true; // unusual numeric form: refuse rather than guess
        }
        int a = Integer.parseInt(match.group(1));
        int b = Integer.parseInt(match.group(2));
        return a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b >= 64 && b < 128)
                || (a == 169 && b == 254) || (a == 172 && b >= 16 && b < 32) || (a == 192 && b == 168);
    }
}
