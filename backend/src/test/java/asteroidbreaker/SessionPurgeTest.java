package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import asteroidbreaker.Store.User;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Privacy retention: expired session rows are deleted, live ones are not. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"ALLOWED_ORIGINS=http://localhost:5173", "BREACH_CHECK=off", "AUTH_LIMIT_PER_MINUTE=1000", "LOG_SUMMARY_SECONDS=1"})
class SessionPurgeTest {
    @Autowired
    Store store;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SessionPurge purge;

    private User newUser() {
        User user = new User(Crypto.randomHex(16), "purge_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
        store.register(user, "", Crypto.hashPassword("a long enough purge test password"), Crypto.recoveryHash("CODE"));
        return user;
    }

    private int sessionsOf(User user) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sessions WHERE user_id = ?", Integer.class, user.id());
        return count == null ? 0 : count;
    }

    @Test
    void expiredSessionsAreDeletedAndLiveOnesStay() {
        User user = newUser();
        String live = store.createSession(user);
        String expired = store.createSession(user);
        String justExpired = store.createSession(user);
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE sessions SET expires_at = ? WHERE token_hash = ?", now - 86_400_000L, Crypto.sha256Hex(expired));
        jdbc.update("UPDATE sessions SET expires_at = ? WHERE token_hash = ?", now - 1, Crypto.sha256Hex(justExpired));
        assertEquals(3, sessionsOf(user));

        assertNotNull(store.authForToken(live));
        assertNull(store.authForToken(expired), "an expired session was already refused");

        assertTrue(purge.purgeOnce() >= 2, "the two expired rows were deleted");
        assertEquals(1, sessionsOf(user));
        assertNotNull(store.authForToken(live), "a live session survives the purge");
        assertEquals(0, purge.purgeOnce(), "nothing is left to delete");
    }

    @Test
    void aLargeBacklogIsDeletedInBatches() {
        User user = newUser();
        long past = System.currentTimeMillis() - 1000;
        jdbc.update(
            "INSERT INTO sessions (token_hash, user_id, expires_at) SELECT md5(random()::text || g::text), ?, ? FROM generate_series(1, 12000) g",
            user.id(), past);
        assertEquals(12000, sessionsOf(user));
        purge.purgeOnce();
        assertEquals(0, sessionsOf(user));
    }
}
