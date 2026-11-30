package asteroidbreaker;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.core.env.Environment;

/** Everything the service reads from its environment. */
record Settings(
    boolean render,
    DbUrl database,
    Set<String> allowedOrigins,
    long sessionTtlMillis,
    boolean breachCheck,
    String breachUrl,
    int trustedProxies,
    int authPerMinute,
    int healthPerMinute,
    int savesPerMinute,
    int badTokensPerMinute,
    int maxSockets,
    int maxSocketsPerClient,
    int maxSocketsPerAccount,
    int summarySeconds) {

    record DbUrl(String jdbcUrl, String user, String password) {}

    static Settings from(Environment env) {
        boolean render = !env.getProperty("RENDER", "").isEmpty();
        // read raw: Environment would try to resolve a "${" inside a password
        String url = System.getenv("DATABASE_URL");
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(render
                ? "DATABASE_URL must be set on Render."
                : "DATABASE_URL must be set, for example postgres://user:pass@localhost:5432/db.");
        }
        Set<String> origins = Arrays.stream(env.getProperty("ALLOWED_ORIGINS", "http://localhost:5173").split(","))
            .map(String::trim)
            .filter(origin -> !origin.isEmpty())
            .collect(Collectors.toUnmodifiableSet());

        // same fallbacks as Number(value) || 30 clamped to 1..90
        double days = 30;
        try {
            double parsed = Double.parseDouble(env.getProperty("SESSION_TTL_DAYS", "").trim());
            if (parsed != 0 && !Double.isNaN(parsed)) days = parsed;
        } catch (NumberFormatException ignored) {
            // keep the default
        }
        days = Math.min(90, Math.max(1, days));

        String breachSwitch = env.getProperty("BREACH_CHECK", "on").trim().toLowerCase();
        boolean breachCheck = !(breachSwitch.equals("off") || breachSwitch.equals("false") || breachSwitch.equals("0"));
        String breachUrl = env.getProperty("BREACH_CHECK_URL", "https://api.pwnedpasswords.com/range/").trim();
        if (!breachUrl.endsWith("/")) breachUrl += "/";
        return new Settings(
            render,
            parseDatabaseUrl(url),
            origins,
            (long) (days * 86_400_000),
            breachCheck,
            breachUrl,
            integer(env, "TRUSTED_PROXIES", render ? 1 : 0, 0, 5),
            integer(env, "AUTH_LIMIT_PER_MINUTE", 12, 1, 100_000),
            integer(env, "HEALTH_LIMIT_PER_MINUTE", 60, 1, 100_000),
            integer(env, "SAVE_LIMIT_PER_MINUTE", 120, 1, 100_000),
            integer(env, "BAD_TOKEN_LIMIT_PER_MINUTE", 120, 1, 100_000),
            integer(env, "WS_MAX_SOCKETS", 400, 1, 100_000),
            integer(env, "WS_MAX_SOCKETS_PER_CLIENT", 20, 1, 100_000),
            integer(env, "WS_MAX_SOCKETS_PER_ACCOUNT", 3, 1, 100_000),
            integer(env, "LOG_SUMMARY_SECONDS", 60, 1, 86_400));
    }

    /** A whole number from the environment, or the default when it is missing or not a number; clamped to min..max. */
    private static int integer(Environment env, String name, int fallback, int min, int max) {
        try {
            return Math.min(max, Math.max(min, Integer.parseInt(env.getProperty(name, "").trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** postgres://user:pass@host:port/db?params becomes a JDBC URL; credentials stay out of it. */
    static DbUrl parseDatabaseUrl(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0 || !url.startsWith("postgres")) {
            // the value is never echoed, it contains a password
            throw new IllegalStateException("DATABASE_URL must look like postgres://user:pass@host:port/db");
        }
        String rest = url.substring(scheme + 3);
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash + 1);
        int at = authority.lastIndexOf('@');
        String userInfo = at < 0 ? "" : authority.substring(0, at);
        String hostAndPort = authority.substring(at + 1);
        int colon = userInfo.indexOf(':');
        String user = decode(colon < 0 ? userInfo : userInfo.substring(0, colon));
        String password = colon < 0 ? "" : decode(userInfo.substring(colon + 1));
        return new DbUrl(
            "jdbc:postgresql://" + hostAndPort + "/" + path,
            user.isEmpty() ? null : user,
            password.isEmpty() ? null : password);
    }

    private static String decode(String value) {
        try {
            // a plain '+' is a plus sign here, not a space
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }
}
