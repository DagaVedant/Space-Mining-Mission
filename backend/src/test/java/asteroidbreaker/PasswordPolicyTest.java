package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

/** The password rules, and the breached-password check against a local stand-in for the range API (no network). */
class PasswordPolicyTest {
    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(server -> server.stop(0));
    }

    private static String sha1(String password) throws Exception {
        return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-1").digest(password.getBytes(StandardCharsets.UTF_8)));
    }

    /** A server whose handler gets (requested path, attempt number) and answers through the exchange. */
    private String serve(RangeHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/range/", exchange -> {
            try {
                handler.handle(exchange, attempts.incrementAndGet());
            } catch (java.io.IOException e) {
                throw e;
            } catch (Exception e) {
                throw new java.io.IOException(e);
            } finally {
                exchange.close();
            }
        });
        // several threads, so a handler that hangs does not hold up the retry
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        servers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/range/";
    }

    interface RangeHandler {
        void handle(com.sun.net.httpserver.HttpExchange exchange, int attempt) throws Exception;
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static PasswordPolicy off() {
        return new PasswordPolicy(false, "http://127.0.0.1:9/range/", Duration.ofMillis(500));
    }

    // length, no composition rules

    @Test
    void lengthIsTheOnlyRuleOnShape() {
        PasswordPolicy policy = off();
        assertEquals("Password must be at least 15 characters.", policy.check("a".repeat(14), "someone"));
        assertEquals("Password must be at most 128 characters.", policy.check("a".repeat(129), "someone"));
        // 15 and 128 characters are fine, with no digit, capital or symbol required
        assertNull(policy.check("orbitalmuffinzx", "someone"));
        String longest = "qzxvjkwpmtnrlhgfdsc".repeat(6) + "qzxvjkwpmtnrlh";
        assertEquals(128, longest.length());
        assertNull(policy.check(longest, "someone"));
        assertNull(policy.check("correct horse battery staple, with spaces", "someone"));
        assertNull(policy.check("ÄÖÜ日本語の長いパスフレーズです", "someone"));
        // length counts characters, not UTF-16 units: 14 emoji is too short even though they take 28 units
        assertEquals("Password must be at least 15 characters.", policy.check("\uD83D\uDE80".repeat(14), "someone"));
        // symbols and emoji count as characters too: sixteen different ones are a fine password, a repeated pair is not
        StringBuilder emoji = new StringBuilder();
        for (int i = 0; i < 16; i++) emoji.appendCodePoint(0x1F300 + i * 37);
        assertNull(policy.check(emoji.toString(), "someone"));
        assertTrue(policy.check("\uD83D\uDE80\uD83E\uDE90".repeat(8), "someone").contains("too common"));
        assertTrue(policy.check("!".repeat(20), "someone").contains("too common"));
    }

    // common and context

    @Test
    void commonPasswordsAreRefusedHoweverTheyAreDressedUp() {
        PasswordPolicy policy = off();
        for (String password : new String[] {
            "passwordpassword", "Password-Password-1", "PASSWORD1234567890", "passw0rd passw0rd passw0rd",
            "1234567890123456", "123456789012345678", "9876543210987654321", "abcdefghijklmnop", "qwertyuiopasdfghjkl",
            "aaaaaaaaaaaaaaaa", "abababababababab", "1234123412341234", "iloveyouiloveyou", "football123456789",
            "correcthorsebatterystaple", "The quick brown fox jumps over the lazy dog"}) {
            String reason = policy.check(password, "someone");
            assertNotNull(reason, password);
            assertTrue(reason.contains("too common"), password + ": " + reason);
        }
    }

    @Test
    void ordinaryPassphrasesAreNotCaughtByTheCommonList() {
        PasswordPolicy policy = off();
        for (String password : new String[] {
            "space-rocks-safe-2026", "orbital muffin zebra", "my cat Pixel eats 3 sardines", "Xk9-plum-river-ladder-7",
            "tr0ub4dor&3-horse-staple", "blue elephants dance on tuesdays"}) {
            assertNull(policy.check(password, "someone"), password);
        }
    }

    @Test
    void theUsernameAndTheGameNameAreRefused() {
        PasswordPolicy policy = off();
        String reason = "Password must not contain your username or the name of the game.";
        assertEquals(reason, policy.check("zebra-lantern-" + "pilot_77", "pilot_77"));
        assertEquals(reason, policy.check("ZEBRA-LANTERN-Pilot77!", "pilot_77"));
        assertEquals(reason, policy.check("I love Asteroid Breaker so much", "someone"));
        assertEquals(reason, policy.check("asteroid_breaker_2026_xyz", "someone"));
        assertEquals(reason, policy.check("my-space-mining-mission-pw", "someone"));
        // a very short username is not a context word
        assertNull(policy.check("zebra-lantern-ab-quartz", "ab"));
    }

    // breached: k-anonymity range API

    @Test
    void onlyTheFirstFiveHexCharactersOfTheHashAreSent() throws Exception {
        String password = "a-secret-never-to-leave-the-server";
        String hash = sha1(password);
        List<String> requested = new CopyOnWriteArrayList<>();
        List<String> headers = new CopyOnWriteArrayList<>();
        String url = serve((exchange, attempt) -> {
            requested.add(exchange.getRequestURI().toString());
            headers.add(String.valueOf(exchange.getRequestHeaders().getFirst("Add-Padding")));
            headers.add(exchange.getRequestHeaders().toString());
            reply(exchange, 200, "0018A45C4D1DEF81644B54AB7F969B88D65:3\r\n" + hash.substring(5) + ":42\r\n00D4F6E8FA6EECAD2A3AA415EEC418D38EC:2\r\n");
        });
        PasswordPolicy policy = new PasswordPolicy(true, url, Duration.ofSeconds(2));
        String reason = policy.check(password, "someone");
        assertEquals("That password appears in a known data breach. Choose a different one.", reason);
        assertEquals(List.of("/range/" + hash.substring(0, 5)), requested);
        assertEquals("true", headers.get(0));
        // nothing but the prefix of the hash appears anywhere in the request
        for (String header : headers) {
            assertFalse(header.contains(password), header);
            assertFalse(header.contains(hash.substring(5)), header);
        }
        assertEquals(5, requested.get(0).substring("/range/".length()).length());
    }

    @Test
    void aPasswordNotInTheRangeAndPaddingEntriesAreAccepted() throws Exception {
        String password = "a-fresh-passphrase-nobody-leaked";
        String hash = sha1(password);
        // the suffix is present with a count of 0: that is a padding entry, not a breach
        String url = serve((exchange, attempt) -> reply(exchange, 200,
            "0018A45C4D1DEF81644B54AB7F969B88D65:3\r\n" + hash.substring(5) + ":0\r\n"));
        PasswordPolicy policy = new PasswordPolicy(true, url, Duration.ofSeconds(2));
        assertNull(policy.check(password, "someone"));
        assertFalse(policy.isBreached(password));
    }

    @Test
    void oneRetryThenItFailsOpenAndLogsWithoutSecrets() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PasswordPolicy.class);
        var lines = new ListAppender<ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        AtomicInteger attempts = new AtomicInteger();
        String url = serve((exchange, attempt) -> {
            attempts.set(attempt);
            reply(exchange, 503, "down");
        });
        String password = "another-passphrase-for-the-outage";
        try {
            PasswordPolicy policy = new PasswordPolicy(true, url, Duration.ofSeconds(2));
            assertNull(policy.check(password, "someone"), "fail open");
            assertEquals(2, attempts.get(), "the request and exactly one retry");
        } finally {
            logger.detachAppender(lines);
        }
        assertEquals(1, lines.list.size());
        String message = lines.list.get(0).getFormattedMessage();
        assertTrue(message.contains("unavailable") && message.contains("allowed"), message);
        assertFalse(message.contains(password) || message.contains(sha1(password).substring(0, 5)), message);
    }

    @Test
    void aFailureOnTheFirstAttemptIsRetriedAndTheSecondAnswerCounts() throws Exception {
        String password = "yet-another-long-passphrase-xyz";
        String hash = sha1(password);
        String url = serve((exchange, attempt) -> {
            if (attempt == 1) reply(exchange, 500, "oops");
            else reply(exchange, 200, hash.substring(5) + ":9\r\n");
        });
        assertTrue(new PasswordPolicy(true, url, Duration.ofSeconds(2)).isBreached(password));
    }

    @Test
    void aSlowServiceIsGivenUpOnQuicklyAndAllowsThePassword() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        String url = serve((exchange, attempt) -> {
            attempts.set(attempt);
            Thread.sleep(3000);
            reply(exchange, 200, "");
        });
        PasswordPolicy policy = new PasswordPolicy(true, url, Duration.ofMillis(400));
        long started = System.nanoTime();
        assertFalse(policy.isBreached("a-passphrase-while-the-service-hangs"));
        long millis = (System.nanoTime() - started) / 1_000_000;
        assertTrue(millis < 2500, millis + " ms");
        assertEquals(2, attempts.get());
    }

    @Test
    void anUnreachableServiceFailsOpen() {
        // nothing listens on port 9
        PasswordPolicy policy = new PasswordPolicy(true, "http://127.0.0.1:9/range/", Duration.ofMillis(500));
        assertFalse(policy.isBreached("a-passphrase-while-nothing-listens"));
    }

    @Test
    void theCheckCanBeSwitchedOffAndThenNeverCallsOut() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String url = serve((exchange, attempt) -> {
            calls.incrementAndGet();
            reply(exchange, 200, "");
        });
        PasswordPolicy policy = new PasswordPolicy(false, url, Duration.ofSeconds(1));
        assertNull(policy.check("a-passphrase-with-the-check-off", "someone"));
        assertEquals(0, calls.get());
    }

    @Test
    void theSwitchIsAnEnvironmentVariable() {
        // Settings.from reads DATABASE_URL from the real environment, which the tests have
        assertTrue(Settings.from(new MockEnvironment()).breachCheck(), "on by default");
        for (String off : new String[] {"off", "OFF", "false", "0"}) {
            assertFalse(Settings.from(new MockEnvironment().withProperty("BREACH_CHECK", off)).breachCheck(), off);
        }
        assertTrue(Settings.from(new MockEnvironment().withProperty("BREACH_CHECK", "on")).breachCheck());
        assertEquals("http://localhost:1/range/", Settings.from(new MockEnvironment().withProperty("BREACH_CHECK_URL", "http://localhost:1/range")).breachUrl());
        assertEquals("https://api.pwnedpasswords.com/range/", Settings.from(new MockEnvironment()).breachUrl());
    }
}
