package asteroidbreaker;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** All SQL. Statements inside a TransactionTemplate callback share its connection. */
@Component
class Store {
    private static final Logger log = LoggerFactory.getLogger(Store.class);

    record User(String id, String username) {}

    record Credentials(User user, String salt, String passwordHash, boolean mustChangePassword, String recoveryHash) {}

    /** Who a session token belongs to, and whether that account has to choose a new password first. */
    record Auth(User user, boolean mustChangePassword) {}

    record SaveRow(String payload, int revision, long updatedAt) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final long sessionTtlMillis;

    Store(JdbcTemplate jdbc, TransactionTemplate tx, Settings settings) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sessionTtlMillis = settings.sessionTtlMillis();
        migrateWithBackoff();
    }

    /** The database may still be waking up (a hosted free tier) or restarting; the migrations are safe to repeat. */
    private void migrateWithBackoff() {
        long delay = 500;
        for (int attempt = 1; ; attempt++) {
            try {
                Migrations.run(jdbc, tx);
                return;
            } catch (DataAccessResourceFailureException | CannotCreateTransactionException e) {
                // 8 tries, about 30 s of waiting: a 0.1 CPU container starts so slowly that its own first connections
                // can time out (seen in the load test), well before a database that is merely waking up gives up
                if (attempt >= 8) throw e;
                log.warn("Database not reachable for the migrations (attempt {} of 8); retrying in {} ms.", attempt, delay);
                sleep(delay);
                delay = Math.min(delay * 2, 8000);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs a read that can safely run twice. A connection that broke at once (a stale one) is retried after a short
     * pause; a wait that already ran into the pool timeout means the database is down, and fails straight away.
     * Writes are never retried: a repeat could be applied twice.
     */
    private <T> T read(Supplier<T> query) {
        long started = System.nanoTime();
        try {
            return query.get();
        } catch (DataAccessResourceFailureException | CannotCreateTransactionException e) {
            if (System.nanoTime() - started > 1_000_000_000L) throw e;
            sleep(250);
            return query.get();
        }
    }

    static String currentSeason() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return now.getYear() + "-S" + ((now.getMonthValue() - 1) / 3 + 1);
    }

    void ping() {
        read(() -> jdbc.queryForObject("SELECT 1", Integer.class));
    }

    // accounts and sessions

    /**
     * Throws DuplicateKeyException when the username exists, also when it differs only in case. Older databases may
     * already hold such pairs (there is no index on the lower-case name), so this only refuses new ones; two
     * registrations of the same name wait for each other on an advisory lock, so they cannot both pass the check.
     */
    void register(User user, String salt, String passwordHash, String recoveryHash) {
        tx.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", "username:" + user.username().toLowerCase(Locale.ROOT));
            if (!jdbc.queryForList("SELECT 1 FROM users WHERE lower(username) = ? LIMIT 1", user.username().toLowerCase(Locale.ROOT)).isEmpty()) {
                throw new DuplicateKeyException("username");
            }
            jdbc.update(
                "INSERT INTO users (id, username, salt, password_hash, created_at, recovery_hash) VALUES (?, ?, ?, ?, ?, ?)",
                user.id(), user.username(), salt, passwordHash, System.currentTimeMillis(), recoveryHash);
        });
    }

    Credentials findCredentials(String username) {
        List<Credentials> rows = read(() -> jdbc.query(
            "SELECT id, username, salt, password_hash, must_change_password, recovery_hash FROM users WHERE username = ?",
            (rs, i) -> new Credentials(new User(rs.getString(1), rs.getString(2)), rs.getString(3), rs.getString(4),
                rs.getBoolean(5), rs.getString(6)),
            username));
        return rows.isEmpty() ? null : rows.get(0);
    }

    String createSession(User user) {
        String token = Crypto.randomToken();
        jdbc.update(
            "INSERT INTO sessions (token_hash, user_id, expires_at) VALUES (?, ?, ?)",
            Crypto.sha256Hex(token), user.id(), System.currentTimeMillis() + sessionTtlMillis);
        return token;
    }

    Auth authForToken(String token) {
        return authForHash(Crypto.sha256Hex(token));
    }

    /** The same lookup by the stored hash of the token, for a socket that kept only the hash. */
    Auth authForHash(String tokenHash) {
        List<Auth> rows = read(() -> jdbc.query(
            """
            SELECT users.id, users.username, users.must_change_password
            FROM sessions JOIN users ON sessions.user_id = users.id
            WHERE sessions.token_hash = ? AND sessions.expires_at > ?""",
            (rs, i) -> new Auth(new User(rs.getString(1), rs.getString(2)), rs.getBoolean(3)),
            tokenHash, System.currentTimeMillis()));
        return rows.isEmpty() ? null : rows.get(0);
    }

    void deleteSession(String token) {
        jdbc.update("DELETE FROM sessions WHERE token_hash = ?", Crypto.sha256Hex(token));
    }

    /** Deletes sessions that expired at or before the given time, in batches so one statement stays short. */
    int purgeExpiredSessions(long now) {
        int total = 0;
        int batch;
        do {
            batch = jdbc.update(
                "DELETE FROM sessions WHERE token_hash IN (SELECT token_hash FROM sessions WHERE expires_at <= ? LIMIT 5000)", now);
            total += batch;
        } while (batch == 5000);
        return total;
    }

    void revokeSessions(String userId) {
        jdbc.update("DELETE FROM sessions WHERE user_id = ?", userId);
    }

    /** Replaces the stored hash (an old scrypt one) unless the password changed in the meantime. */
    void rehash(String userId, String oldHash, String newHash) {
        jdbc.update("UPDATE users SET salt = '', password_hash = ? WHERE id = ? AND password_hash = ?", newHash, userId, oldHash);
    }

    /**
     * Sets a new password, clears the forced change, signs every other device out and returns a new session token.
     * Null when the password was changed by someone else since it was checked.
     */
    String changePassword(User user, String oldHash, String newHash) {
        return tx.execute(status -> {
            int changed = jdbc.update(
                "UPDATE users SET salt = '', password_hash = ?, must_change_password = FALSE WHERE id = ? AND password_hash = ?",
                newHash, user.id(), oldHash);
            if (changed == 0) return null;
            revokeSessions(user.id());
            return createSession(user);
        });
    }

    /**
     * Uses up a recovery code: sets the new password and the next code, signs every device out and returns a new
     * session token. The code is matched in the UPDATE itself, so two requests with the same code cannot both succeed.
     * Null when the code was already used.
     */
    String recover(User user, String usedRecoveryHash, String newHash, String newRecoveryHash) {
        return tx.execute(status -> {
            int changed = jdbc.update(
                "UPDATE users SET salt = '', password_hash = ?, recovery_hash = ?, must_change_password = FALSE WHERE id = ? AND recovery_hash = ?",
                newHash, newRecoveryHash, user.id(), usedRecoveryHash);
            if (changed == 0) return null;
            revokeSessions(user.id());
            return createSession(user);
        });
    }

    void setRecoveryHash(String userId, String recoveryHash) {
        jdbc.update("UPDATE users SET recovery_hash = ? WHERE id = ?", recoveryHash, userId);
    }

    /** Removes the account and its sessions and cloud save, which cascade from the user row. */
    void deleteAccount(String userId) {
        jdbc.update("DELETE FROM users WHERE id = ?", userId);
    }

    // cloud saves: each write is one statement, so two devices saving at once cannot both win

    SaveRow findSave(String userId) {
        List<SaveRow> rows = read(() -> jdbc.query(
            "SELECT payload, revision, updated_at FROM saves WHERE user_id = ?",
            (rs, i) -> new SaveRow(rs.getString(1), rs.getInt(2), rs.getLong(3)),
            userId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The new revision, or null when the write lost against another device. */
    Integer writeSave(String userId, String payload, int revision, long now) {
        List<Integer> written = revision == 0
            ? jdbc.query(
                "INSERT INTO saves (user_id, payload, revision, updated_at) VALUES (?, ?, 1, ?) ON CONFLICT(user_id) DO NOTHING RETURNING revision",
                (rs, i) -> rs.getInt(1), userId, payload, now)
            : jdbc.query(
                "UPDATE saves SET payload = ?, revision = revision + 1, updated_at = ? WHERE user_id = ? AND revision = ? RETURNING revision",
                (rs, i) -> rs.getInt(1), payload, now, userId, revision);
        return written.isEmpty() ? null : written.get(0);
    }

    int currentRevision(String userId) {
        SaveRow row = findSave(userId);
        return row == null ? 0 : row.revision();
    }

}
