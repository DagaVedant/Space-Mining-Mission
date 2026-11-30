package asteroidbreaker;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
class Config {
    // A new connection gets about 9 s overall: the free Neon database suspends after 5 idle minutes and takes several
    // seconds to wake, and a request that waits for that is better than one that fails. A real outage still fails
    // after the same 9 s, not later. A query that is still running after 5 s is cancelled
    // (spring.jdbc.template.query-timeout); the socket timeout is the backstop above it.
    static final int POOL_TIMEOUT_MS = 9000;
    static final int CONNECT_TIMEOUT_SECONDS = 8;
    static final int SOCKET_TIMEOUT_SECONDS = 10;

    @Bean
    Settings settings(Environment env) {
        return Settings.from(env);
    }

    @Bean(destroyMethod = "close")
    HikariDataSource dataSource(Settings settings) {
        Settings.DbUrl db = settings.database();
        HikariConfig config = new HikariConfig();
        config.setPoolName("postgres");
        config.setJdbcUrl(db.jdbcUrl());
        config.setUsername(db.user());
        config.setPassword(db.password());
        config.setMaximumPoolSize(5);
        config.setConnectionTimeout(POOL_TIMEOUT_MS);
        config.setValidationTimeout(1500);
        // the pool starts even when the database is down: Store retries the migrations with backoff
        config.setInitializationFailTimeout(-1);
        // defaults for the driver; a parameter in DATABASE_URL wins
        config.addDataSourceProperty("connectTimeout", String.valueOf(CONNECT_TIMEOUT_SECONDS));
        config.addDataSourceProperty("loginTimeout", String.valueOf(CONNECT_TIMEOUT_SECONDS));
        config.addDataSourceProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT_SECONDS));
        config.addDataSourceProperty("tcpKeepAlive", "true");
        // the server stays up all month (KeepAwake), the free database must not: close idle connections, before the
        // pool's own keepalive query would reach them, so that it can scale to zero
        config.setMinimumIdle(0);
        config.setIdleTimeout(60_000);
        return new HikariDataSource(config);
    }

}
