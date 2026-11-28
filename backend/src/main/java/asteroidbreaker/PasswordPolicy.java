package asteroidbreaker;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Rules for a new password: 15 to 128 characters and nothing else about its shape (no composition rules), but not
 * a common, context-specific or breached password. {@link #check} returns the reason to show, or null.
 */
@Component
class PasswordPolicy {
    private static final Logger log = LoggerFactory.getLogger(PasswordPolicy.class);
    static final int MIN_LENGTH = 15;
    static final int MAX_LENGTH = 128;
    private static final Duration BREACH_TIMEOUT = Duration.ofMillis(1500);
    private static final HexFormat HEX = HexFormat.of().withUpperCase();
    private static final String[] GAME_NAMES = {"asteroidbreaker", "spaceminingmission", "miningmission"};

    private final boolean breachCheck;
    private final String breachUrl;
    private final Duration timeout;
    private final HttpClient http;
    private final Set<String> common = loadCommon();

    @Autowired
    PasswordPolicy(Settings settings) {
        this(settings.breachCheck(), settings.breachUrl(), BREACH_TIMEOUT);
    }

    PasswordPolicy(boolean breachCheck, String breachUrl, Duration timeout) {
        this.breachCheck = breachCheck;
        this.breachUrl = breachUrl;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** The reason this password is refused for this username, or null when it is acceptable. */
    String check(String password, String username) {
        int length = password.codePointCount(0, password.length());
        if (length < MIN_LENGTH) return "Password must be at least " + MIN_LENGTH + " characters.";
        if (length > MAX_LENGTH) return "Password must be at most " + MAX_LENGTH + " characters.";
        if (containsContext(password, username)) return "Password must not contain your username or the name of the game.";
        if (isCommon(password)) return "That password is too common. Choose a longer, less predictable one.";
        if (isBreached(password)) return "That password appears in a known data breach. Choose a different one.";
        return null;
    }

    // context

    private static boolean containsContext(String password, String username) {
        String normalized = normalize(password);
        String name = normalize(username);
        if (name.length() >= 3 && normalized.contains(name)) return true;
        for (String game : GAME_NAMES) if (normalized.contains(game)) return true;
        return false;
    }

    // common

    /** Lower case letters and digits only, so "P@ssw0rd" style punctuation and spacing do not hide a known password. */
    static String normalize(String value) {
        StringBuilder out = new StringBuilder();
        value.toLowerCase(Locale.ROOT).codePoints().filter(Character::isLetterOrDigit).forEach(out::appendCodePoint);
        return out.toString();
    }

    boolean isCommon(String password) {
        String n = normalize(password);
        // a password of only symbols or emoji has nothing left after normalizing; judge it as typed
        if (n.isEmpty()) n = password.toLowerCase(Locale.ROOT);
        if (common.contains(n)) return true;
        // a known word followed only by digits: "football2024567890"
        String base = n.replaceAll("[0-9]+$", "");
        if (!base.isEmpty() && common.contains(base)) return true;
        if (isSequence(n)) return true;
        String unit = repeatedUnit(n);
        // "aaaa...", "abcabc...", or a known password written twice
        return unit != null && (unit.length() <= 4 || common.contains(unit) || common.contains(unit.replaceAll("[0-9]+$", "")));
    }

    /** The shortest unit the text is made of two or more times, or null. */
    private static String repeatedUnit(String n) {
        for (int size = 1; size <= n.length() / 2; size++) {
            if (n.length() % size != 0) continue;
            String unit = n.substring(0, size);
            if (unit.repeat(n.length() / size).equals(n)) return unit;
        }
        return null;
    }

    /** 123456789012345 or abcdefghijklmno, going up or down, wrapping 9 to 0. */
    private static boolean isSequence(String n) {
        if (n.length() < 6) return false;
        for (int step : new int[] {1, -1}) {
            boolean all = true;
            for (int i = 1; i < n.length() && all; i++) {
                char a = n.charAt(i - 1);
                char b = n.charAt(i);
                boolean digits = Character.isDigit(a) && Character.isDigit(b);
                all = digits ? (b - a + 10) % 10 == (step + 10) % 10 : b - a == step;
            }
            if (all) return true;
        }
        return false;
    }

    private static Set<String> loadCommon() {
        Set<String> words = new HashSet<>();
        try (InputStream in = PasswordPolicy.class.getResourceAsStream("/common-passwords.txt")) {
            if (in == null) throw new IllegalStateException("common-passwords.txt is missing.");
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String word = normalize(line);
                if (!word.isEmpty() && !line.startsWith("#")) words.add(word);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return Set.copyOf(words);
    }

    // breached: Have I Been Pwned range API. Only the first 5 hex characters of the SHA-1 leave this server.

    boolean isBreached(String password) {
        if (!breachCheck) return false;
        String sha1;
        try {
            sha1 = HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(Crypto.utf8(password)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String prefix = sha1.substring(0, 5);
        String suffix = sha1.substring(5);
        Exception last = null;
        // one retry; the check is a nicety, so a failing service must never stop anyone from registering
        for (int attempt = 0; attempt < 2; attempt++) {
            CompletableFuture<HttpResponse<String>> pending = null;
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(breachUrl + prefix))
                    .timeout(timeout)
                    .header("Add-Padding", "true")
                    .header("User-Agent", "asteroid-breaker-backend")
                    .GET()
                    .build();
                pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                HttpResponse<String> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                if (response.statusCode() != 200) throw new IOException("status " + response.statusCode());
                return contains(response.body(), suffix);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                last = e;
                break;
            } catch (ExecutionException | TimeoutException | IOException | RuntimeException e) {
                last = e;
                if (pending != null) pending.cancel(true);
            }
        }
        // no password, hash or prefix in the log, only the kind of failure
        log.warn("Breached-password check unavailable ({}); the password is allowed.", last == null ? "unknown" : last.getClass().getSimpleName());
        return false;
    }

    /** Lines are SUFFIX:COUNT; padding entries have a count of 0 and are not real. */
    private static boolean contains(String body, String suffix) {
        for (String line : body.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon != suffix.length() || !line.regionMatches(true, 0, suffix, 0, colon)) continue;
            try {
                if (Long.parseLong(line.substring(colon + 1).trim()) > 0) return true;
            } catch (NumberFormatException e) {
                // a malformed line is not a match
            }
        }
        return false;
    }
}
