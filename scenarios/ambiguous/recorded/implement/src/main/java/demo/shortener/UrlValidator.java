package demo.shortener;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
            requirePublicAddresses(uri.getHost());
            // ASCII form, so the value is always safe to put in a Location header.
            return uri.toASCIIString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("url is not a valid URI");
        }
    }

    /**
     * Checks the host as written (names and numeric forms). What a name resolves to is checked by
     * {@link #requirePublicAddresses}.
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

    /** Looks up every address a host name maps to. */
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final ExecutorService LOOKUPS = Executors.newFixedThreadPool(8, task -> {
        Thread thread = new Thread(task, "dns-lookup");
        thread.setDaemon(true);
        return thread;
    });

    /** The system resolver with a time limit, so a slow or hostile name server cannot hold a request thread. */
    private static final Resolver SYSTEM = host -> {
        Future<InetAddress[]> lookup = LOOKUPS.submit(() -> InetAddress.getAllByName(host));
        try {
            return lookup.get(3, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof UnknownHostException u ? u : new UnknownHostException(host);
        } catch (TimeoutException | InterruptedException e) {
            lookup.cancel(true);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new UnknownHostException(host);
        }
    };

    private static volatile Resolver resolver = SYSTEM;

    /** For tests, which must not depend on real DNS. */
    static void useResolver(Resolver replacement) {
        resolver = replacement == null ? SYSTEM : replacement;
    }

    /**
     * Resolves the host and refuses it if any address is not publicly routable. A name that cannot be
     * resolved is refused too. This checks the answer at creation time only: DNS can change later, so a
     * redirect target is never trusted by the server itself, which only sends a Location header.
     */
    private static void requirePublicAddresses(String host) {
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host.startsWith("[") ? host.substring(1, host.length() - 1) : host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("url host could not be resolved");
        }
        if (addresses.length == 0) {
            throw new IllegalArgumentException("url host could not be resolved");
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new IllegalArgumentException("url must not point to a local or private host");
            }
        }
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int a = raw[0] & 0xff;
            int b = raw[1] & 0xff;
            return !(a == 0 || a >= 240 || (a == 100 && b >= 64 && b < 128) || (a == 198 && (b == 18 || b == 19))
                    || (a == 192 && b == 0 && (raw[2] & 0xff) == 0));
        }
        // IPv6: unique-local fc00::/7, which Java does not call site-local; documentation 2001:db8::/32.
        return (raw[0] & 0xfe) != 0xfc && !((raw[0] & 0xff) == 0x20 && raw[1] == 0x01 && raw[2] == 0x0d && (raw[3] & 0xff) == 0xb8);
    }
}
