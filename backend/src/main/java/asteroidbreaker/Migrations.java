package asteroidbreaker;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ordered, once-only schema changes, recorded in the schema_version table.
 *
 * <p>Rules: a migration is never edited after it shipped, only a new one is added at the end with the next number.
 * Each one runs in its own transaction together with its schema_version row, under an advisory lock, so two
 * instances starting together apply it once. Version 1 is the schema the first releases created with
 * CREATE TABLE IF NOT EXISTS, so a database made by those releases (which has no schema_version table) is adopted
 * without changing or losing anything.
 */
final class Migrations {
    private static final Logger log = LoggerFactory.getLogger(Migrations.class);
    private static final long LOCK = 727274;

    record Migration(int version, String name, List<String> statements) {}

    static final List<Migration> ALL = List.of(
        new Migration(1, "initial schema", List.of(
            """
            CREATE TABLE IF NOT EXISTS users (
              id TEXT PRIMARY KEY,
              username TEXT NOT NULL UNIQUE,
              salt TEXT NOT NULL,
              password_hash TEXT NOT NULL,
              created_at BIGINT NOT NULL
            )""",
            """
            CREATE TABLE IF NOT EXISTS sessions (
              token_hash TEXT PRIMARY KEY,
              user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
              expires_at BIGINT NOT NULL
            )""",
            """
            CREATE TABLE IF NOT EXISTS saves (
              user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
              payload TEXT NOT NULL,
              revision INTEGER NOT NULL,
              updated_at BIGINT NOT NULL
            )""",
            """
            CREATE TABLE IF NOT EXISTS player_stats (
              user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
              wins INTEGER NOT NULL DEFAULT 0,
              losses INTEGER NOT NULL DEFAULT 0
            )""",
            """
            CREATE TABLE IF NOT EXISTS matches (
              id TEXT PRIMARY KEY,
              winner_id TEXT NOT NULL REFERENCES users(id),
              loser_id TEXT NOT NULL REFERENCES users(id),
              duration_seconds INTEGER NOT NULL,
              created_at BIGINT NOT NULL,
              ranked INTEGER NOT NULL DEFAULT 0,
              winner_rating_delta INTEGER NOT NULL DEFAULT 0,
              loser_rating_delta INTEGER NOT NULL DEFAULT 0
            )""",
            """
            CREATE TABLE IF NOT EXISTS pvp_ratings (
              user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
              rating INTEGER NOT NULL DEFAULT 1000,
              season_key TEXT NOT NULL,
              season_rating INTEGER NOT NULL DEFAULT 1000,
              updated_at BIGINT NOT NULL
            )""")),
        // must_change_password: set by the owner's script after a compromise (scripts/force-password-change.sql);
        // recovery_hash: SHA-256 of the one-time recovery code, null when the account has none
        new Migration(2, "account security columns", List.of(
            "ALTER TABLE users ADD COLUMN IF NOT EXISTS must_change_password BOOLEAN NOT NULL DEFAULT FALSE",
            "ALTER TABLE users ADD COLUMN IF NOT EXISTS recovery_hash TEXT")),
        // leaderboard: WHERE season_key = ? ORDER BY season_rating DESC, updated_at ASC LIMIT 20
        // indexes for lookups and legacy match history
        new Migration(3, "indexes", List.of(
            "CREATE INDEX IF NOT EXISTS pvp_ratings_leaderboard ON pvp_ratings (season_key, season_rating DESC, updated_at ASC)",
            "CREATE INDEX IF NOT EXISTS sessions_user_id ON sessions (user_id)",
            "CREATE INDEX IF NOT EXISTS matches_winner_id ON matches (winner_id)",
            "CREATE INDEX IF NOT EXISTS matches_loser_id ON matches (loser_id)")),
        new Migration(4, "remove PvP data", List.of(
            "DROP TABLE IF EXISTS matches",
            "DROP TABLE IF EXISTS pvp_ratings",
            "DROP TABLE IF EXISTS player_stats")));

    static {
        for (int i = 0; i < ALL.size(); i++) {
            if (ALL.get(i).version() != i + 1) throw new IllegalStateException("Migrations must be numbered in order.");
        }
    }

    private Migrations() {}

    /** Applies every migration the database has not seen yet; returns how many it applied. */
    static int run(JdbcTemplate jdbc, TransactionTemplate tx) {
        return run(jdbc, tx, ALL);
    }

    /** The same, for a given list: used by the tests to check what happens when a migration fails. */
    static int run(JdbcTemplate jdbc, TransactionTemplate tx, List<Migration> migrations) {
        tx.executeWithoutResult(status -> {
            jdbc.execute("SELECT pg_advisory_xact_lock(" + LOCK + ")");
            jdbc.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at BIGINT NOT NULL)");
        });
        int applied = 0;
        for (Migration migration : migrations) {
            Boolean ran = tx.execute(status -> {
                jdbc.execute("SELECT pg_advisory_xact_lock(" + LOCK + ")");
                // checked under the lock: another instance may have applied it while this one waited
                Integer done = jdbc.queryForObject("SELECT COUNT(*) FROM schema_version WHERE version = ?", Integer.class, migration.version());
                if (done != null && done > 0) return false;
                for (String statement : migration.statements()) jdbc.execute(statement);
                jdbc.update("INSERT INTO schema_version (version, name, applied_at) VALUES (?, ?, ?)",
                    migration.version(), migration.name(), System.currentTimeMillis());
                return true;
            });
            if (Boolean.TRUE.equals(ran)) {
                applied++;
                log.info("Applied migration {}: {}", migration.version(), migration.name());
            }
        }
        Integer newest = jdbc.queryForObject("SELECT COALESCE(MAX(version), 0) FROM schema_version", Integer.class);
        if (newest != null && newest > migrations.size()) {
            log.warn("The database is at schema version {}, newer than this build knows ({}).", newest, migrations.size());
        }
        return applied;
    }
}
