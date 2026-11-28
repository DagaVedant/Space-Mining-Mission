package asteroidbreaker;

import java.util.regex.Pattern;

/**
 * The address a client really connects from, for rate limits and socket caps.
 *
 * <p>X-Forwarded-For is a list: every proxy appends the address it saw, and the client can put anything in front.
 * So only the entries our own proxies added can be believed, and those are at the end. With {@code proxies} trusted
 * proxies in front of the app, the real client is the entry that many places from the right. Without a proxy
 * (local development) the header is ignored entirely, so it cannot be used to dodge a limit.
 */
final class ClientAddress {
    private static final Pattern ADDRESS = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private ClientAddress() {}

    static String resolve(String forwardedFor, String remote, int proxies) {
        if (proxies <= 0 || forwardedFor == null || forwardedFor.isBlank()) return remote;
        String[] entries = forwardedFor.split(",");
        int index = entries.length - proxies;
        // fewer entries than proxies: the request did not come through them, so the header is not theirs
        if (index < 0) return remote;
        String candidate = entries[index].trim();
        return ADDRESS.matcher(candidate).matches() ? candidate : remote;
    }
}
