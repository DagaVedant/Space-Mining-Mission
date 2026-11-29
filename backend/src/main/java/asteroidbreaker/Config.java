package asteroidbreaker;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
class Config {
    // A database outage has to fail in a few seconds, not hang a request. A query that is still running after
    // 5 s is cancelled (spring.jdbc.template.query-timeout); the socket timeout is the backstop above it.
    static final int POOL_TIMEOUT_MS = 2500;
    static final int CONNECT_TIMEOUT_SECONDS = 3;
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

    /** The ws library in the original capped messages at 4096 bytes; Tomcat closes with 1009 above this. */
    @Bean
    ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(4096);
        container.setMaxBinaryMessageBufferSize(4096);
        // the client pings every 2 seconds, so a socket silent for 2 minutes is gone
        container.setMaxSessionIdleTimeout(120_000L);
        return container;
    }
}
