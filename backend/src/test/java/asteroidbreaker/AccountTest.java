package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Accounts, passwords, recovery, deletion, limits, headers, logging and database outages against a real server. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"ALLOWED_ORIGINS=http://localhost:5173", "BREACH_CHECK=off", "AUTH_LIMIT_PER_MINUTE=1000", "LOG_SUMMARY_SECONDS=1"})
class AccountTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String PASSWORD = "space-rocks-safe-2026";

    @LocalServerPort
    int port;

    @Autowired
    Store store;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    HikariDataSource dataSource;

    @Autowired
    Settings settings;

    record Reply(int status, String text, HttpHeaders headers) {
        JsonNode json() throws Exception {
            return JSON.readTree(text);
        }

        String error() throws Exception {
            return json().get("error").asText();
        }

        String code() throws Exception {
            return json().path("code").asText(null);
        }
    }

    private Reply call(String method, String path, String token, Object body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        request.method(method, body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body(), response.headers());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private Reply register(String username, String password) throws Exception {
        return call("POST", "/api/auth/register", null, Map.of("username", username, "password", password, "accepted", true));
    }

    private Reply login(String username, String password) throws Exception {
        return call("POST", "/api/auth/login", null, Map.of("username", username, "password", password));
    }

    private int count(String table, String column, String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, id);
    }

    // item 4, 6: password rules

    @Test
    void newPasswordsFollowTheRulesAndNothingElse() throws Exception {
        String name = "rules_" + suffix();

        Reply noTerms = call("POST", "/api/auth/register", null, Map.of("username", name, "password", PASSWORD));
        assertEquals(400, noTerms.status());
        assertEquals("terms_required", noTerms.code());
        Reply declined = call("POST", "/api/auth/register", null, Map.of("username", name, "password", PASSWORD, "accepted", false));
        assertEquals(400, declined.status());

        // each refusal names its reason
        String[][] refused = {
            {"tiny-pw-14char", "at least 15"},
            {"x".repeat(129), "at most 128"},
            {"passwordpassword1", "too common"},
            {"1234567890123456", "too common"},
            {"aaaaaaaaaaaaaaaaaaaa", "too common"},
            {"qwerty-qwerty-qwerty", "too common"},
            {name + "-zebra-lantern", "username"},
            {"my-Asteroid-Breaker-pass", "name of the game"},
        };
        for (String[] attempt : refused) {
            Reply reply = register(name, attempt[0]);
            assertEquals(400, reply.status(), attempt[0]);
            assertEquals("weak_password", reply.code(), attempt[0]);
            assertTrue(reply.error().contains(attempt[1]), reply.error());
        }
        // nothing was created by the refused attempts
        assertEquals(0, count("users", "username", name));

        // exactly 15 characters, all lower case letters: no composition rule applies
        Reply ok = register(name, "orbitalmuffinzx");
        assertEquals(200, ok.status());
        assertTrue(ok.json().get("token").asText().length() > 20);
        assertEquals(name, ok.json().get("user").get("username").asText());
        assertTrue(Pattern.matches("[A-Z2-9]{5}(-[A-Z2-9]{5}){3}", ok.json().get("recoveryCode").asText()));
        assertEquals(409, register(name, "orbitalmuffinzx").status());

        assertEquals(200, login(name, "orbitalmuffinzx").status());
        assertNull(login(name, "orbitalmuffinzx").json().get("mustChangePassword"));
        assertEquals(401, login(name, "orbitalmuffinzy").status());
    }

    @Test
    void newHashesAreArgon2idWithAUniqueSaltAndNoPlainTextAnywhere() throws Exception {
        String first = "argon_a_" + suffix();
        String second = "argon_b_" + suffix();
        assertEquals(200, register(first, PASSWORD).status());
        assertEquals(200, register(second, PASSWORD).status());
        String hashOne = jdbc.queryForObject("SELECT password_hash FROM users WHERE username = ?", String.class, first);
        String hashTwo = jdbc.queryForObject("SELECT password_hash FROM users WHERE username = ?", String.class, second);
        assertTrue(hashOne.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"), hashOne);
        assertNotEquals(hashOne, hashTwo);
        assertFalse(hashOne.contains(PASSWORD));
        assertEquals("", jdbc.queryForObject("SELECT salt FROM users WHERE username = ?", String.class, first));
    }

    // item 4: old scrypt hashes keep working and are replaced on the next login

    @Test
    void anOldScryptPasswordStillWorksAndIsRehashedOnLogin() throws Exception {
        String name = "legacy_" + suffix();
        Store.User user = new Store.User(Crypto.randomHex(16), name);
        String salt = Crypto.randomHex(16);
        String old = Crypto.hashLegacyPassword("an-old-ten", salt);
        store.register(user, salt, old, null);
        assertEquals(128, old.length());

        assertEquals(401, login(name, "an-old-eleven").status());
        assertEquals(old, jdbc.queryForObject("SELECT password_hash FROM users WHERE username = ?", String.class, name));

        Reply reply = login(name, "an-old-ten");
        assertEquals(200, reply.status());
        String upgraded = jdbc.queryForObject("SELECT password_hash FROM users WHERE username = ?", String.class, name);
        assertTrue(upgraded.startsWith("$argon2id$"), upgraded);
        assertEquals("", jdbc.queryForObject("SELECT salt FROM users WHERE username = ?", String.class, name));

        // the new hash works, the old password is still the password, a wrong one still fails
        assertEquals(200, login(name, "an-old-ten").status());
        assertEquals(401, login(name, "an-old-eleven").status());
        // an old short password may log in, but a new one has to follow the rules
        Reply changed = call("POST", "/api/auth/password", reply.json().get("token").asText(),
            Map.of("currentPassword", "an-old-ten", "newPassword", "short-and-sweet"));
        assertEquals(200, changed.status());
    }

    @Test
    void anUnknownUsernameCostsTheSameHashAsAWrongPassword() throws Exception {
        String name = "timing_" + suffix();
        assertEquals(200, register(name, PASSWORD).status());
        // warm up the JIT and the memory so the timings below mean something
        for (int i = 0; i < 3; i++) login(name, "wrong-password-" + i);

        long before = Crypto.HASHES.get();
        assertEquals(401, login("nobody_" + suffix(), "wrong-password-xyz").status());
        assertEquals(before + 1, Crypto.HASHES.get(), "unknown user: one hash");
        before = Crypto.HASHES.get();
        assertEquals(401, login(name, "wrong-password-xyz").status());
        assertEquals(before + 1, Crypto.HASHES.get(), "known user: one hash");

        // same error, same body
        Reply unknown = login("nobody_" + suffix(), "wrong-password-xyz");
        Reply wrong = login(name, "wrong-password-xyz");
        assertEquals(unknown.text(), wrong.text());

        // and about the same time: the medians are within a factor of two of each other. Each known account is used
        // once, because ten failures lock an account and a locked answer is fast.
        String[] accounts = new String[9];
        for (int i = 0; i < accounts.length; i++) {
            accounts[i] = "timing_" + i + "_" + suffix();
            assertEquals(200, register(accounts[i], PASSWORD).status());
        }
        long[] unknownTimes = new long[9];
        long[] knownTimes = new long[9];
        for (int i = 0; i < 9; i++) {
            long start = System.nanoTime();
            assertEquals(401, login("nobody_" + suffix(), "wrong-password-xyz").status());
            unknownTimes[i] = System.nanoTime() - start;
            start = System.nanoTime();
            assertEquals(401, login(accounts[i], "wrong-password-xyz").status());
            knownTimes[i] = System.nanoTime() - start;
        }
        java.util.Arrays.sort(unknownTimes);
        java.util.Arrays.sort(knownTimes);
        double ratio = (double) unknownTimes[4] / knownTimes[4];
        System.out.printf("login timing: unknown median %.1f ms, known median %.1f ms, ratio %.2f%n",
            unknownTimes[4] / 1e6, knownTimes[4] / 1e6, ratio);
        assertTrue(ratio > 0.5 && ratio < 2.0, "ratio " + ratio);

        // accounts that still have an old scrypt hash must not stand out either
        String[] legacy = new String[9];
        for (int i = 0; i < legacy.length; i++) {
            legacy[i] = "timingold_" + i + "_" + suffix();
            String salt = Crypto.randomHex(16);
            store.register(new Store.User(Crypto.randomHex(16), legacy[i]), salt, Crypto.hashLegacyPassword("an-old-password", salt), null);
        }
        long[] legacyTimes = new long[9];
        long[] unknownAgain = new long[9];
        for (int i = 0; i < 9; i++) {
            long start = System.nanoTime();
            assertEquals(401, login("nobody_" + suffix(), "wrong-password-xyz").status());
            unknownAgain[i] = System.nanoTime() - start;
            start = System.nanoTime();
            assertEquals(401, login(legacy[i], "wrong-password-xyz").status());
            legacyTimes[i] = System.nanoTime() - start;
        }
        java.util.Arrays.sort(legacyTimes);
        java.util.Arrays.sort(unknownAgain);
        double legacyRatio = (double) unknownAgain[4] / legacyTimes[4];
        System.out.printf("login timing: unknown median %.1f ms, old scrypt account median %.1f ms, ratio %.2f%n",
            unknownAgain[4] / 1e6, legacyTimes[4] / 1e6, legacyRatio);
        assertTrue(legacyRatio > 0.5 && legacyRatio < 2.0, "ratio " + legacyRatio);
    }

    // item 5, 7: change, recover, new code, sign out everywhere

    @Test
    void changingThePasswordSignsEveryOtherSessionOut() throws Exception {
        String name = "change_" + suffix();
        String first = register(name, PASSWORD).json().get("token").asText();
        String second = login(name, PASSWORD).json().get("token").asText();

        Reply wrongCurrent = call("POST", "/api/auth/password", first, Map.of("currentPassword", "not-the-password-1", "newPassword", "a-brand-new-password"));
        assertEquals(403, wrongCurrent.status());
        assertEquals("wrong_password", wrongCurrent.code());
        Reply weak = call("POST", "/api/auth/password", first, Map.of("currentPassword", PASSWORD, "newPassword", "password1234567"));
        assertEquals(400, weak.status());
        assertEquals("weak_password", weak.code());
        assertEquals(400, call("POST", "/api/auth/password", first, Map.of("currentPassword", PASSWORD, "newPassword", PASSWORD)).status());
        assertEquals(401, call("POST", "/api/auth/password", null, Map.of("currentPassword", PASSWORD, "newPassword", "a-brand-new-password")).status());

        Reply changed = call("POST", "/api/auth/password", first, Map.of("currentPassword", PASSWORD, "newPassword", "a-brand-new-password"));
        assertEquals(200, changed.status());
        String fresh = changed.json().get("token").asText();
        assertEquals(401, call("GET", "/api/me", first, null).status());
        assertEquals(401, call("GET", "/api/me", second, null).status());
        assertEquals(200, call("GET", "/api/me", fresh, null).status());
        assertEquals(401, login(name, PASSWORD).status());
        assertEquals(200, login(name, "a-brand-new-password").status());
    }

    @Test
    void logoutAllEndsEverySession() throws Exception {
        String name = "everywhere_" + suffix();
        String first = register(name, PASSWORD).json().get("token").asText();
        String second = login(name, PASSWORD).json().get("token").asText();
        assertEquals(401, call("POST", "/api/auth/logout-all", null, null).status());
        assertEquals(204, call("POST", "/api/auth/logout-all", first, null).status());
        assertEquals(401, call("GET", "/api/me", first, null).status());
        assertEquals(401, call("GET", "/api/me", second, null).status());
        assertEquals(200, login(name, PASSWORD).status());
    }

    @Test
    void aRecoveryCodeResetsThePasswordOnceAndIsReplaced() throws Exception {
        String name = "recover_" + suffix();
        Reply registered = register(name, PASSWORD);
        String token = registered.json().get("token").asText();
        String code = registered.json().get("recoveryCode").asText();

        Reply wrong = call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", "AAAAA-AAAAA-AAAAA-AAAAA", "newPassword", "a-brand-new-password"));
        assertEquals(401, wrong.status());
        assertEquals("invalid_recovery", wrong.code());
        // an unknown user gets the very same answer
        Reply nobody = call("POST", "/api/auth/recover", null, Map.of("username", "nobody_" + suffix(), "recoveryCode", code, "newPassword", "a-brand-new-password"));
        assertEquals(wrong.text(), nobody.text());

        // a weak new password is refused and does not use the code up
        Reply weak = call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", code, "newPassword", "password1234567"));
        assertEquals(400, weak.status());
        assertEquals("weak_password", weak.code());

        // case, dashes and spaces of the code do not matter
        String typed = code.toLowerCase().replace("-", " ");
        Reply recovered = call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", typed, "newPassword", "a-brand-new-password"));
        assertEquals(200, recovered.status());
        String newCode = recovered.json().get("recoveryCode").asText();
        assertNotEquals(code, newCode);
        assertEquals(name, recovered.json().get("user").get("username").asText());
        // every old session is gone, the old password too, and the code cannot be used again
        assertEquals(401, call("GET", "/api/me", token, null).status());
        assertEquals(200, call("GET", "/api/me", recovered.json().get("token").asText(), null).status());
        assertEquals(401, login(name, PASSWORD).status());
        assertEquals(200, login(name, "a-brand-new-password").status());
        Reply again = call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", code, "newPassword", "yet-another-password"));
        assertEquals(401, again.status());

        // the replacement code works
        assertEquals(200, call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", newCode, "newPassword", "yet-another-password")).status());
        assertEquals(200, login(name, "yet-another-password").status());
    }

    @Test
    void theRecoveryCodeIsStoredHashedAndOnlyOneRequestCanUseIt() throws Exception {
        String name = "once_" + suffix();
        String code = register(name, PASSWORD).json().get("recoveryCode").asText();
        String stored = jdbc.queryForObject("SELECT recovery_hash FROM users WHERE username = ?", String.class, name);
        assertNotNull(stored);
        assertFalse(stored.contains(code.replace("-", "")));
        assertEquals(Crypto.recoveryHash(code), stored);

        // the same code in two requests at the same moment: one wins
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            List<java.util.concurrent.Future<Integer>> results = new java.util.ArrayList<>();
            for (String password : List.of("first-winner-password", "second-winner-password")) {
                results.add(pool.submit(() -> {
                    barrier.await();
                    return call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", code, "newPassword", password)).status();
                }));
            }
            List<Integer> statuses = List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS));
            assertEquals(1, statuses.stream().filter(status -> status == 200).count(), statuses.toString());
            assertEquals(1, statuses.stream().filter(status -> status == 401).count(), statuses.toString());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aNewRecoveryCodeNeedsThePasswordAndReplacesTheOldOne() throws Exception {
        String name = "newcode_" + suffix();
        Reply registered = register(name, PASSWORD);
        String token = registered.json().get("token").asText();
        String old = registered.json().get("recoveryCode").asText();

        assertEquals(401, call("POST", "/api/auth/recovery-code", null, Map.of("password", PASSWORD)).status());
        Reply wrong = call("POST", "/api/auth/recovery-code", token, Map.of("password", "not-the-password-1"));
        assertEquals(403, wrong.status());
        assertEquals("wrong_password", wrong.code());
        Reply fresh = call("POST", "/api/auth/recovery-code", token, Map.of("password", PASSWORD));
        assertEquals(200, fresh.status());
        String code = fresh.json().get("recoveryCode").asText();
        assertNotEquals(old, code);

        assertEquals(401, call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", old, "newPassword", "a-brand-new-password")).status());
        assertEquals(200, call("POST", "/api/auth/recover", null, Map.of("username", name, "recoveryCode", code, "newPassword", "a-brand-new-password")).status());
    }

    // item 5: forced change after a compromise

    @Test
    void anAccountMarkedForAPasswordChangeCanOnlyChangeItsPassword() throws Exception {
        String name = "forced_" + suffix();
        Reply registered = register(name, PASSWORD);
        String id = registered.json().get("user").get("id").asText();
        String before = registered.json().get("token").asText();

        // what scripts/force-password-change.sql does for one user
        jdbc.update("UPDATE users SET must_change_password = TRUE, recovery_hash = NULL WHERE username = ?", name);
        jdbc.update("DELETE FROM sessions WHERE user_id = ?", id);

        assertEquals(401, call("GET", "/api/me", before, null).status());
        Reply login = login(name, PASSWORD);
        assertEquals(200, login.status());
        assertTrue(login.json().get("mustChangePassword").asBoolean());
        String token = login.json().get("token").asText();

        for (String path : List.of("/api/me", "/api/save", "/api/pvp/stats", "/api/pvp/leaderboard")) {
            Reply blocked = call("GET", path, token, null);
            assertEquals(403, blocked.status(), path);
            assertEquals("password_change_required", blocked.code(), path);
        }
        assertEquals(403, call("POST", "/api/auth/recovery-code", token, Map.of("password", PASSWORD)).status());
        assertEquals(403, call("DELETE", "/api/account", token, Map.of("password", PASSWORD)).status());

        // the WebSocket answers the same way
        ServerTest.Socket socket = ServerTest.Socket.connect(port);
        try {
            socket.send(Map.of("type", "authenticate", "token", token));
            JsonNode error = socket.await("error");
            assertEquals("password_change_required", error.get("code").asText());
            assertEquals(4003, socket.closeCode.get(10, TimeUnit.SECONDS));
        } finally {
            socket.close(1000, "done");
        }

        // changing the password is allowed, and ends the restriction
        Reply changed = call("POST", "/api/auth/password", token, Map.of("currentPassword", PASSWORD, "newPassword", "a-brand-new-password"));
        assertEquals(200, changed.status());
        String fresh = changed.json().get("token").asText();
        assertEquals(200, call("GET", "/api/me", fresh, null).status());
        Reply again = login(name, "a-brand-new-password");
        assertEquals(200, again.status());
        assertNull(again.json().get("mustChangePassword"));
        // logging out is possible while the change is pending
        jdbc.update("UPDATE users SET must_change_password = TRUE WHERE username = ?", name);
        assertEquals(204, call("POST", "/api/auth/logout", fresh, null).status());
    }

    // item 36: DELETE /api/account

    @Test
    void deletingAnAccountRemovesEveryRowOfTheUserAndKeepsTheOpponentsOwnData() throws Exception {
        String suffix = suffix();
        Reply deleted = register("gone_" + suffix, PASSWORD);
        Reply kept = register("stays_" + suffix, PASSWORD);
        String goneId = deleted.json().get("user").get("id").asText();
        String keptId = kept.json().get("user").get("id").asText();
        String goneToken = deleted.json().get("token").asText();

        Map<String, Object> save = Map.of("v", 4, "money", 1, "lifetime", 1, "sector", 0, "sectorEarned", 0,
            "levels", Map.of(), "won", false, "discoveries", List.of());
        assertEquals(200, call("PUT", "/api/save", goneToken, Map.of("save", save, "revision", 0)).status());
        store.recordMatch(Crypto.randomHex(12), true, goneId, keptId, 5);
        store.recordMatch(Crypto.randomHex(12), false, keptId, goneId, 5);
        store.createSession(new Store.User(goneId, "gone_" + suffix));
        assertEquals(2, count("matches", "winner_id", goneId) + count("matches", "loser_id", goneId));

        ServerTest.Socket socket = ServerTest.Socket.connect(port);
        socket.authenticate(goneToken);

        assertEquals(401, call("DELETE", "/api/account", null, Map.of("password", PASSWORD)).status());
        Reply wrong = call("DELETE", "/api/account", goneToken, Map.of("password", "not-the-password-1"));
        assertEquals(403, wrong.status());
        assertEquals("wrong_password", wrong.code());
        assertEquals(1, count("users", "id", goneId), "a wrong password deletes nothing");
        assertEquals(403, call("DELETE", "/api/account", goneToken, null).status());

        try {
            assertEquals(204, call("DELETE", "/api/account", goneToken, Map.of("password", PASSWORD)).status());
            assertEquals(4004, socket.closeCode.get(10, TimeUnit.SECONDS));
        } finally {
            socket.close(1000, "done");
        }

        for (String table : List.of("users", "sessions", "saves", "player_stats", "pvp_ratings")) {
            String column = table.equals("users") ? "id" : "user_id";
            assertEquals(0, count(table, column, goneId), table);
        }
        assertEquals(0, count("matches", "winner_id", goneId));
        assertEquals(0, count("matches", "loser_id", goneId));
        assertEquals(401, call("GET", "/api/me", goneToken, null).status());
        assertEquals(401, login("gone_" + suffix, PASSWORD).status());
        // the username can be registered again by anyone
        assertEquals(200, register("gone_" + suffix, PASSWORD).status());

        // the opponent still has their account, rating and win and loss counters; only the shared match rows are gone
        assertEquals(1, count("users", "id", keptId));
        assertEquals(1, count("pvp_ratings", "user_id", keptId));
        assertEquals(1, store.stats(keptId).wins());
        assertEquals(1, store.stats(keptId).losses());
        assertEquals(200, call("GET", "/api/pvp/stats", kept.json().get("token").asText(), null).status());
    }

    /** A match insert on its own connection, not committed yet: what Store.recordMatch does just before it commits. */
    private void insertOpenMatch(Connection open, String winnerId, String loserId) throws Exception {
        try (PreparedStatement insert = open.prepareStatement(
            "INSERT INTO matches (id, winner_id, loser_id, duration_seconds, created_at, ranked, winner_rating_delta, loser_rating_delta) VALUES (?, ?, ?, 5, ?, 0, 0, 0)")) {
            insert.setString(1, Crypto.randomHex(12));
            insert.setString(2, winnerId);
            insert.setString(3, loserId);
            insert.setLong(4, System.currentTimeMillis());
            insert.executeUpdate();
        }
    }

    /** Returns once some session is waiting for a lock. */
    private void awaitLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (jdbc.queryForObject("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class) == 0) {
            assertTrue(System.nanoTime() < deadline, "the delete never started waiting for the match");
            Thread.sleep(25);
        }
    }

    @Test
    void deletingAnAccountWaitsForAMatchBeingRecordedInsteadOfFailingOnTheForeignKey() throws Exception {
        String suffix = suffix();
        String goneId = register("race_" + suffix, PASSWORD).json().get("user").get("id").asText();
        String keptId = register("racekept_" + suffix, PASSWORD).json().get("user").get("id").asText();
        try (Connection open = dataSource.getConnection()) {
            open.setAutoCommit(false);
            // a forfeit that is being recorded: its row exists but is not committed, so the delete cannot see it
            insertOpenMatch(open, keptId, goneId);
            CompletableFuture<Void> delete = CompletableFuture.runAsync(() -> store.deleteAccount(goneId));
            awaitLockWait();
            assertFalse(delete.isDone(), "the delete has to wait for the match");
            open.commit();
            delete.get(10, TimeUnit.SECONDS);
        }
        assertEquals(0, count("users", "id", goneId));
        assertEquals(0, count("matches", "loser_id", goneId), "the match that committed meanwhile is deleted with the others");
        assertEquals(1, count("users", "id", keptId));
    }

    @Test
    void deletingAnAccountDoesNotDeadlockWithARankedMatchBeingRecorded() throws Exception {
        String suffix = suffix();
        String goneId = register("lock_" + suffix, PASSWORD).json().get("user").get("id").asText();
        String keptId = register("lockkept_" + suffix, PASSWORD).json().get("user").get("id").asText();
        store.rating(goneId);
        try (Connection open = dataSource.getConnection()) {
            open.setAutoCommit(false);
            // what recordMatch does for a ranked match: the rating row first, then the matches row
            try (PreparedStatement lock = open.prepareStatement("SELECT user_id FROM pvp_ratings WHERE user_id = ? FOR UPDATE")) {
                lock.setString(1, goneId);
                lock.executeQuery().close();
            }
            CompletableFuture<Void> delete = CompletableFuture.runAsync(() -> store.deleteAccount(goneId));
            awaitLockWait();
            insertOpenMatch(open, keptId, goneId);
            open.commit();
            delete.get(10, TimeUnit.SECONDS);
        }
        assertEquals(0, count("users", "id", goneId));
        assertEquals(0, count("matches", "loser_id", goneId));
    }

    // item 9, 14: headers, CORS and WebSocket origins

    @Test
    void securityHeadersCorsAndTheServerBanner() throws Exception {
        Reply health = call("GET", "/api/health", null, null);
        String policy = health.headers().firstValue("permissions-policy").orElse("");
        assertTrue(policy.contains("camera=()") && policy.contains("microphone=()") && policy.contains("geolocation=()"), policy);
        assertFalse(health.headers().firstValue("server").isPresent(), health.headers().map().toString());
        assertFalse(health.headers().firstValue("x-powered-by").isPresent());
        Reply missing = call("GET", "/api/nothing-here", null, null);
        assertFalse(missing.headers().firstValue("server").isPresent());
        assertTrue(missing.headers().firstValue("permissions-policy").isPresent());

        Reply preflight = call("OPTIONS", "/api/account", null, null, "Origin", "http://localhost:5173",
            "Access-Control-Request-Method", "DELETE");
        assertEquals(204, preflight.status());
        String methods = preflight.headers().firstValue("access-control-allow-methods").orElse("");
        assertTrue(List.of(methods.split(", ")).contains("DELETE"), methods);
        assertEquals("http://localhost:5173", preflight.headers().firstValue("access-control-allow-origin").orElse(null));
    }

    @Test
    void theWebSocketOnlyAcceptsAllowedOrigins() throws Exception {
        // a browser page on another site is refused at the handshake
        ExecutionException refused = assertThrows(ExecutionException.class, () -> ServerTest.Socket.connect(port, "https://evil.example"));
        assertEquals(403, ((java.net.http.WebSocketHandshakeException) refused.getCause()).getResponse().statusCode());
        // the configured frontend and local development (any port on localhost) work, and so does a client with no Origin
        for (String origin : new String[] {"http://localhost:5173", "http://localhost:3000", "http://127.0.0.1:5173"}) {
            ServerTest.Socket socket = ServerTest.Socket.connect(port, origin);
            socket.close(1000, "done");
        }
        ServerTest.Socket plain = ServerTest.Socket.connect(port);
        plain.close(1000, "done");
        // look-alikes are not local development
        for (String origin : new String[] {"http://localhost.evil.example", "http://evil.example:5173", "https://localhost:5173"}) {
            ExecutionException lookAlike = assertThrows(ExecutionException.class, () -> ServerTest.Socket.connect(port, origin), origin);
            assertEquals(403, ((java.net.http.WebSocketHandshakeException) lookAlike.getCause()).getResponse().statusCode(), origin);
        }
    }

    // item 76, 77, 78, 80

    @Test
    void liveAnswersWithoutTheDatabase() throws Exception {
        Reply live = call("GET", "/api/live", null, null);
        assertEquals(200, live.status());
        assertTrue(live.json().get("ok").asBoolean());
    }

    @Test
    void aDatabaseOutageAnswers503WithinAFewSecondsAndRecovers() throws Exception {
        String name = "outage_" + suffix();
        String token = register(name, PASSWORD).json().get("token").asText();
        // every pooled connection is taken, so a new request waits for the pool timeout, like it would for a dead database
        List<java.sql.Connection> held = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) held.add(dataSource.getConnection());
        try {
            // the process is up, the database is not
            assertEquals(200, call("GET", "/api/live", null, null).status());
            // the first request waits the full time a new connection gets (about 9 s), no longer
            long started = System.nanoTime();
            Reply first = call("GET", "/api/health", token, null);
            long firstMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(503, first.status());
            assertEquals("db_unavailable", first.code());
            assertEquals("5", first.headers().firstValue("retry-after").orElse(null));
            assertTrue(firstMillis >= Config.POOL_TIMEOUT_MS - 500 && firstMillis < Config.POOL_TIMEOUT_MS + 3000, "/api/health took " + firstMillis + " ms");
            System.out.println("outage /api/health -> 503 after " + firstMillis + " ms");
            // a read with a session, and a sign-in (a write path): the same answer
            started = System.nanoTime();
            Reply me = call("GET", "/api/me", token, null);
            assertEquals(503, me.status());
            assertEquals("db_unavailable", me.code());
            assertEquals("5", me.headers().firstValue("retry-after").orElse(null));
            assertEquals(503, login(name, PASSWORD).status());
            long millis = (System.nanoTime() - started) / 1_000_000;
            assertTrue(millis < 2 * (Config.POOL_TIMEOUT_MS + 3000), "two more requests took " + millis + " ms");
            System.out.println("outage /api/me and login -> 503 after " + millis + " ms together");
        } finally {
            for (java.sql.Connection connection : held) connection.close();
        }
        assertEquals(200, call("GET", "/api/health", null, null).status());
        assertEquals(200, call("GET", "/api/me", token, null).status());
    }

    /** Holds every pooled connection, as a database that is still waking up (or down) would. */
    private List<Connection> holdAllConnections() throws Exception {
        List<Connection> held = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) held.add(dataSource.getConnection());
        return held;
    }

    private static void release(List<Connection> held) throws Exception {
        for (Connection connection : held) connection.close();
    }

    @Test
    void aSlowDatabaseWakeIsWaitedForInsteadOfFailingAfterTwoAndAHalfSeconds() throws Exception {
        assertEquals(Config.POOL_TIMEOUT_MS, dataSource.getConnectionTimeout());
        assertTrue(Config.POOL_TIMEOUT_MS >= 8000 && Config.POOL_TIMEOUT_MS <= 10000, "about 8 to 10 s overall");
        String token = register("wake_" + suffix(), PASSWORD).json().get("token").asText();
        List<Connection> held = holdAllConnections();
        CompletableFuture<Reply> pending = CompletableFuture.supplyAsync(() -> {
            try {
                return call("GET", "/api/me", token, null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            // longer than the old 2.5 s wait, shorter than the new one
            Thread.sleep(4000);
            assertFalse(pending.isDone(), "still waiting for a connection");
        } finally {
            release(held);
        }
        assertEquals(200, pending.get(15, TimeUnit.SECONDS).status());
    }

    @Test
    void aSocketThatAuthenticatesWhileTheDatabaseIsDownGetsATryAgainErrorAndAClose() throws Exception {
        String token = register("wsdown_" + suffix(), PASSWORD).json().get("token").asText();
        ServerTest.Socket socket = ServerTest.Socket.connect(port);
        List<Connection> held = holdAllConnections();
        try {
            long started = System.nanoTime();
            socket.send(Map.of("type", "authenticate", "token", token));
            JsonNode error = socket.await("error", 30_000);
            long millis = (System.nanoTime() - started) / 1_000_000;
            assertEquals("db_unavailable", error.get("code").asText());
            assertTrue(error.get("message").asText().contains("Try again"), error.toString());
            // 1013 "try again later"; not the 5 s authentication timeout (4001) and not silence
            assertEquals(1013, socket.closeCode.get(10, TimeUnit.SECONDS));
            assertTrue(millis > 5000, "the answer came after the old authentication timeout: " + millis + " ms");
            System.out.println("socket authentication with the database down -> db_unavailable and close 1013 after " + millis + " ms");
        } finally {
            release(held);
            socket.close(1000, "done");
        }
    }

    @Test
    void aSocketWhoseAuthenticationWaitsForASlowWakeIsNotClosedByTheFiveSecondTimer() throws Exception {
        String token = register("wswake_" + suffix(), PASSWORD).json().get("token").asText();
        ServerTest.Socket socket = ServerTest.Socket.connect(port);
        List<Connection> held = holdAllConnections();
        try {
            socket.send(Map.of("type", "authenticate", "token", token));
            Thread.sleep(6500);
            assertFalse(socket.closeCode.isDone(), "the 5 s timer must not close a socket that is being authenticated");
        } finally {
            release(held);
        }
        try {
            assertEquals("wswake_", socket.await("authenticated", 15_000).get("username").asText().substring(0, 7));
        } finally {
            socket.close(1000, "done");
        }
    }

    // a NUL (Postgres refuses it in text) or another control character cannot be part of any username

    @Test
    void aUsernameWithAControlCharacterIsRefusedLikeAnyOtherWrongCredential() throws Exception {
        // recovery is limited to 10 requests an hour per client, so its case is in LimitsTest
        Reply unknownLogin = login("nobody_" + suffix(), PASSWORD);
        for (String name : List.of("bob\u0000", "a\u0000b", "\u0000", "bob\u0007", "bo\u001fb", "bob\u007f", "bob\u0085")) {
            Reply login = login(name, PASSWORD);
            assertEquals(401, login.status(), "login " + name.length());
            assertEquals(unknownLogin.text(), login.text());
            Reply register = register(name, PASSWORD);
            assertEquals(400, register.status(), "register " + name.length());
            assertEquals("Username must be 3-24 letters, numbers, or underscores.", register.error());
        }
    }

    // usernames that differ only in case

    @Test
    void aNewUsernameThatMatchesAnExistingOneIgnoringCaseIsRefused() throws Exception {
        String name = "MixedCase_" + suffix();
        assertEquals(200, register(name, PASSWORD).status());
        for (String variant : List.of(name.toLowerCase(), name.toUpperCase(), "mIXEDcASE_" + name.substring(10))) {
            Reply taken = register(variant, PASSWORD);
            assertEquals(409, taken.status(), variant);
            assertEquals("That username is already taken.", taken.error());
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE lower(username) = ?", Integer.class, name.toLowerCase()));
        // sign in keeps matching the name exactly
        assertEquals(200, login(name, PASSWORD).status());
        assertEquals(401, login(name.toLowerCase(), PASSWORD).status());

        // two registrations that differ only in case, at the same moment: one of them wins
        String racing = "Racing_" + suffix();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            List<java.util.concurrent.Future<Integer>> results = new java.util.ArrayList<>();
            for (String variant : List.of(racing, racing.toLowerCase())) {
                results.add(pool.submit(() -> {
                    barrier.await();
                    return register(variant, PASSWORD).status();
                }));
            }
            List<Integer> statuses = List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS));
            assertEquals(1, statuses.stream().filter(status -> status == 200).count(), statuses.toString());
            assertEquals(1, statuses.stream().filter(status -> status == 409).count(), statuses.toString());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE lower(username) = ?", Integer.class, racing.toLowerCase()));
    }

    @Test
    void existingUsernamesThatDifferOnlyInCaseKeepWorking() throws Exception {
        String base = "Dupe_" + suffix();
        // what an older release allowed: the rows are written directly, as the database accepts them
        for (String name : List.of(base, base.toLowerCase())) {
            jdbc.update("INSERT INTO users (id, username, salt, password_hash, created_at) VALUES (?, ?, '', ?, ?)",
                Crypto.randomHex(16), name, Crypto.hashPassword(PASSWORD), System.currentTimeMillis());
        }
        Reply upper = login(base, PASSWORD);
        Reply lower = login(base.toLowerCase(), PASSWORD);
        assertEquals(200, upper.status());
        assertEquals(200, lower.status());
        assertNotEquals(upper.json().get("user").get("id").asText(), lower.json().get("user").get("id").asText());
        // a third spelling is new, but still refused: a name of the same letters exists
        assertEquals(409, register(base.toUpperCase(), PASSWORD).status());
    }

    @Test
    void aQueryThatRunsTooLongIsCancelled() {
        long started = System.nanoTime();
        DataAccessException timeout = assertThrows(DataAccessException.class, () -> jdbc.queryForList("SELECT pg_sleep(30)"));
        long millis = (System.nanoTime() - started) / 1_000_000;
        System.out.println("pg_sleep(30) cancelled after " + millis + " ms: " + timeout.getClass().getSimpleName());
        assertTrue(millis >= 4000 && millis < 9000, millis + " ms");
    }

    @Test
    void everyRequestIsLoggedOnceWithoutSecretsAndGetsAnId() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RequestLog.class);
        var lines = new ListAppender<ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        try {
            String path = "/api/health";
            Reply reply = call("GET", path + "?token=hunter2secret", "abcSECRETtoken123", null);
            String id = reply.headers().firstValue("x-request-id").orElse("");
            assertTrue(id.matches("[0-9a-f]{12}"), id);
            assertNotEquals(id, call("GET", path, null, null).headers().firstValue("x-request-id").orElse(""));

            // a hostile path cannot forge a second line
            call("GET", "/api/x%0AFAKE%20status=200", null, null);
            Thread.sleep(500);
            List<ILoggingEvent> events = List.copyOf(lines.list);

            ILoggingEvent mine = events.stream().filter(e -> id.equals(e.getMDCPropertyMap().get("requestId"))).findFirst().orElse(null);
            assertNotNull(mine, events.toString());
            String message = mine.getFormattedMessage();
            assertTrue(Pattern.matches("request method=GET path=/api/health status=200 ms=\\d+\\.\\d", message), message);
            for (ILoggingEvent event : events) {
                String text = event.getFormattedMessage();
                assertFalse(text.contains("hunter2secret") || text.contains("abcSECRETtoken123") || text.contains("Bearer"), text);
                assertFalse(text.contains("\n"), text);
                assertTrue(text.startsWith("request method="), text);
            }
            assertTrue(events.stream().anyMatch(e -> e.getFormattedMessage().contains("path=/api/x%0AFAKE%20status?200 status=404")),
                events.toString());
        } finally {
            logger.detachAppender(lines);
        }
    }

    @Test
    void anUnexpectedErrorIsLoggedWithItsRequestIdAndCounted() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Errors.class);
        var lines = new ListAppender<ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        Metrics metrics = new Metrics(settings);
        try {
            MDC.put(RequestLog.MDC_KEY, "0123456789ab");
            var reply = new Errors(metrics).other(new IllegalStateException("boom"));
            assertEquals(500, reply.getStatusCode().value());
            JsonNode body = JSON.readTree(reply.getBody());
            assertEquals("Internal server error.", body.get("error").asText());
            assertEquals("0123456789ab", body.get("requestId").asText());
            assertFalse(reply.getBody().contains("boom"));
        } finally {
            MDC.remove(RequestLog.MDC_KEY);
            logger.detachAppender(lines);
        }
        ILoggingEvent event = lines.list.get(0);
        assertEquals(Level.ERROR, event.getLevel());
        assertEquals("0123456789ab", event.getMDCPropertyMap().get(RequestLog.MDC_KEY));
        assertNotNull(event.getThrowableProxy());
        assertEquals(1, metrics.drain().errors());
    }

    @Test
    void theSummaryCountsRequestsAndErrorsAndReportsP99() {
        Metrics metrics = new Metrics(settings);
        for (int ms = 1; ms <= 100; ms++) metrics.request(ms % 10 == 0 ? 404 : 200, ms * 1_000_000L);
        metrics.request(500, 250_000_000L);
        metrics.error();
        metrics.error();
        Metrics.Summary summary = metrics.drain();
        assertEquals(101, summary.requests());
        assertEquals(90, summary.ok());
        assertEquals(10, summary.clientErrors());
        assertEquals(1, summary.serverErrors());
        assertEquals(2, summary.errors());
        // 101 samples: the 100th smallest is 100 ms
        assertEquals(100.0, summary.p99Millis(), 0.001);
        assertEquals(250.0, summary.maxMillis(), 0.001);
        assertEquals(0, metrics.drain().requests(), "draining starts a new interval");
        assertEquals("summary window=60s requests=101 ok=90 4xx=10 5xx=1 errors=2 p99_ms=100.0 max_ms=250.0 sockets=0", Metrics.format(summary, 60));
    }

    @Test
    void theSummaryLineIsWrittenToTheLogEveryInterval() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Metrics.class);
        var lines = new ListAppender<ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        try {
            for (int i = 0; i < 3; i++) call("GET", "/api/live", null, null);
            long deadline = System.currentTimeMillis() + 8000;
            boolean seen = false;
            Pattern format = Pattern.compile("summary window=1s requests=\\d+ ok=\\d+ 4xx=\\d+ 5xx=\\d+ errors=\\d+ p99_ms=\\d+\\.\\d max_ms=\\d+\\.\\d sockets=\\d+");
            while (!seen && System.currentTimeMillis() < deadline) {
                Thread.sleep(200);
                for (ILoggingEvent event : List.copyOf(lines.list)) {
                    if (format.matcher(event.getFormattedMessage()).matches() && !event.getFormattedMessage().contains("requests=0 ")) seen = true;
                }
            }
            assertTrue(seen, lines.list.toString());
        } finally {
            logger.detachAppender(lines);
        }
    }
}
