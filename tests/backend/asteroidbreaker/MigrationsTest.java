package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Migrations run in a private schema of the test database, so they never touch the tables the other tests use. */
class MigrationsTest {
    /** The schema the first releases created at startup (CREATE TABLE IF NOT EXISTS, no schema_version table). */
    private static final List<String> RELEASED_SCHEMA = List.of(
        "CREATE TABLE IF NOT EXISTS users (id TEXT PRIMARY KEY, username TEXT NOT NULL UNIQUE, salt TEXT NOT NULL, password_hash TEXT NOT NULL, created_at BIGINT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS sessions (token_hash TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE, expires_at BIGINT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS saves (user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, payload TEXT NOT NULL, revision INTEGER NOT NULL, updated_at BIGINT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS player_stats (user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, wins INTEGER NOT NULL DEFAULT 0, losses INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS matches (id TEXT PRIMARY KEY, winner_id TEXT NOT NULL REFERENCES users(id), loser_id TEXT NOT NULL REFERENCES users(id), duration_seconds INTEGER NOT NULL, created_at BIGINT NOT NULL, ranked INTEGER NOT NULL DEFAULT 0, winner_rating_delta INTEGER NOT NULL DEFAULT 0, loser_rating_delta INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS pvp_ratings (user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, rating INTEGER NOT NULL DEFAULT 1000, season_key TEXT NOT NULL, season_rating INTEGER NOT NULL DEFAULT 1000, updated_at BIGINT NOT NULL)");

    private final Settings.DbUrl database = Settings.parseDatabaseUrl(System.getenv("DATABASE_URL"));
    private final List<String> schemas = new ArrayList<>();

    private record Db(JdbcTemplate jdbc, TransactionTemplate tx, String schema) {}

    private Db newSchema() {
        String schema = "mig_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        schemas.add(schema);
        String url = database.jdbcUrl() + (database.jdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, database.user(), database.password());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // the schema is made through a connection that is not tied to it
        new JdbcTemplate(new DriverManagerDataSource(database.jdbcUrl(), database.user(), database.password()))
            .execute("CREATE SCHEMA " + schema);
        return new Db(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)), schema);
    }

    @AfterEach
    void dropSchemas() {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(database.jdbcUrl(), database.user(), database.password()));
        for (String schema : schemas) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private static List<Map<String, Object>> rows(Db db, String sql) {
        return db.jdbc().queryForList(sql);
    }

    private static List<Map<String, Object>> structure(Db db) {
        return db.jdbc().queryForList(
            "SELECT table_name, column_name, data_type, is_nullable, column_default FROM information_schema.columns "
                + "WHERE table_schema = ? AND table_name <> 'schema_version' ORDER BY table_name, column_name", db.schema());
    }

    private static List<String> indexes(Db db) {
        return db.jdbc().queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = ? ORDER BY indexname", String.class, db.schema());
    }

    @Test
    void aDatabaseMadeByTheReleasedCodeIsUpgradedWithoutLosingAnything() {
        Db db = newSchema();
        for (String statement : RELEASED_SCHEMA) db.jdbc().execute(statement);
        assertEquals(0, db.jdbc().queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = 'schema_version'", Integer.class, db.schema()));

        // data as the released code wrote it
        String saltOne = Crypto.randomHex(16);
        String saltTwo = Crypto.randomHex(16);
        String hashOne = Crypto.hashLegacyPassword("an-old-password-one", saltOne);
        String hashTwo = Crypto.hashLegacyPassword("an-old-password-two", saltTwo);
        db.jdbc().update("INSERT INTO users VALUES ('u1', 'alice', ?, ?, 1000), ('u2', 'bob', ?, ?, 2000)", saltOne, hashOne, saltTwo, hashTwo);
        db.jdbc().update("INSERT INTO sessions VALUES ('t1', 'u1', 9999999999999), ('t2', 'u2', 1)");
        db.jdbc().update("INSERT INTO saves VALUES ('u1', '{\"v\":4}', 3, 5000)");
        db.jdbc().update("INSERT INTO player_stats VALUES ('u1', 4, 2), ('u2', 2, 4)");
        db.jdbc().update("INSERT INTO matches VALUES ('m1', 'u1', 'u2', 61, 7000, 1, 16, -16), ('m2', 'u2', 'u1', 30, 8000, 0, 0, 0)");
        db.jdbc().update("INSERT INTO pvp_ratings VALUES ('u1', 1016, '2026-S4', 1016, 7000), ('u2', 984, '2026-S4', 984, 7000)");
        List<String> untouched = List.of("sessions", "saves");
        Map<String, List<Map<String, Object>>> before = new java.util.LinkedHashMap<>();
        for (String table : untouched) before.put(table, rows(db, "SELECT * FROM " + table + " ORDER BY 1, 2"));
        List<Map<String, Object>> usersBefore = rows(db, "SELECT id, username, salt, password_hash, created_at FROM users ORDER BY id");
        assertEquals(2, usersBefore.size());

        assertEquals(4, Migrations.run(db.jdbc(), db.tx()));

        // recorded in order, once
        List<Map<String, Object>> versions = rows(db, "SELECT version, name, applied_at FROM schema_version ORDER BY version");
        assertEquals(List.of(1, 2, 3, 4), versions.stream().map(row -> row.get("version")).toList());
        assertEquals(List.of("initial schema", "account security columns", "indexes", "remove PvP data"),
            versions.stream().map(row -> row.get("name")).toList());
        assertTrue(versions.stream().allMatch(row -> (Long) row.get("applied_at") > 0));

        // account and save data is preserved byte for byte
        assertEquals(usersBefore, rows(db, "SELECT id, username, salt, password_hash, created_at FROM users ORDER BY id"));
        for (String table : untouched) assertEquals(before.get(table), rows(db, "SELECT * FROM " + table + " ORDER BY 1, 2"), table);

        // new columns have safe values for the old accounts
        List<Map<String, Object>> accounts = rows(db, "SELECT username, must_change_password, recovery_hash FROM users ORDER BY username");
        assertEquals(2, accounts.size());
        for (Map<String, Object> account : accounts) {
            assertEquals(false, account.get("must_change_password"));
            assertEquals(null, account.get("recovery_hash"));
        }

        // legacy PvP data is removed and the account-session index remains
        assertTrue(indexes(db).contains("sessions_user_id"), indexes(db).toString());
        assertFalse(indexes(db).contains("pvp_ratings_leaderboard"));
        assertFalse(indexes(db).contains("matches_winner_id"));
        assertFalse(indexes(db).contains("matches_loser_id"));
        for (String table : List.of("player_stats", "matches", "pvp_ratings")) {
            assertEquals(0, db.jdbc().queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = ?",
                Integer.class, db.schema(), table), table);
        }
        Map<String, Object> alice = db.jdbc().queryForMap("SELECT salt, password_hash FROM users WHERE username = 'alice'");
        assertTrue(Crypto.verifyPassword("an-old-password-one", (String) alice.get("salt"), (String) alice.get("password_hash")));
        assertFalse(Crypto.verifyPassword("an-old-password-two", (String) alice.get("salt"), (String) alice.get("password_hash")));

        // once-only: a second start changes nothing
        List<Map<String, Object>> recorded = rows(db, "SELECT * FROM schema_version ORDER BY version");
        assertEquals(0, Migrations.run(db.jdbc(), db.tx()));
        assertEquals(recorded, rows(db, "SELECT * FROM schema_version ORDER BY version"));
        for (String table : untouched) assertEquals(before.get(table), rows(db, "SELECT * FROM " + table + " ORDER BY 1, 2"), table);

        // the upgraded database has exactly the structure of a brand new one
        Db fresh = newSchema();
        assertEquals(4, Migrations.run(fresh.jdbc(), fresh.tx()));
        assertEquals(structure(fresh), structure(db));
        assertEquals(indexes(fresh), indexes(db));
    }

    @Test
    void twoInstancesStartingTogetherApplyEachMigrationOnce() throws Exception {
        Db db = newSchema();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CyclicBarrier together = new CyclicBarrier(4);
            List<Future<Integer>> runs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                runs.add(pool.submit(() -> {
                    together.await();
                    return Migrations.run(db.jdbc(), db.tx());
                }));
            }
            int applied = 0;
            for (Future<Integer> run : runs) applied += run.get(60, TimeUnit.SECONDS);
            assertEquals(4, applied, "four migrations, applied once between four instances");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(4, db.jdbc().queryForObject("SELECT COUNT(*) FROM schema_version", Integer.class));
    }

    @Test
    void aFailingMigrationIsRolledBackNotRecordedAndRetriedNextTime() {
        Db db = newSchema();
        Migrations.Migration one = new Migrations.Migration(1, "first", List.of("CREATE TABLE t1 (id INTEGER)"));
        Migrations.Migration broken = new Migrations.Migration(2, "broken", List.of("CREATE TABLE t2 (id INTEGER)", "SELECT * FROM table_that_does_not_exist"));
        assertThrows(RuntimeException.class, () -> Migrations.run(db.jdbc(), db.tx(), List.of(one, broken)));
        assertEquals(List.of(1), db.jdbc().queryForList("SELECT version FROM schema_version ORDER BY version", Integer.class));
        assertEquals(0, db.jdbc().queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = 't2'", Integer.class, db.schema()), "t2 was rolled back");

        Migrations.Migration fixed = new Migrations.Migration(2, "fixed", List.of("CREATE TABLE t2 (id INTEGER)"));
        assertEquals(1, Migrations.run(db.jdbc(), db.tx(), List.of(one, fixed)));
        assertEquals(List.of(1, 2), db.jdbc().queryForList("SELECT version FROM schema_version ORDER BY version", Integer.class));
    }

    @Test
    void theShippedMigrationsAreNumberedInOrderFromOne() {
        for (int i = 0; i < Migrations.ALL.size(); i++) assertEquals(i + 1, Migrations.ALL.get(i).version());
        assertTrue(Migrations.ALL.stream().allMatch(migration -> !migration.statements().isEmpty()));
    }
}
