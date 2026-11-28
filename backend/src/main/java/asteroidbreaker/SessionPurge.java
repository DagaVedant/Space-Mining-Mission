package asteroidbreaker;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Deletes sessions whose expiry time has passed. An expired session is already refused by every route; this only
 * stops the table growing by one row per sign-in for ever. It runs a minute after start-up and then every hour,
 * and a failure (such as the database being down) is logged and tried again at the next run.
 */
@Component
class SessionPurge {
    static final long FIRST_RUN_SECONDS = 60;
    static final long INTERVAL_SECONDS = 3600;
    private static final Logger log = LoggerFactory.getLogger(SessionPurge.class);

    private final Store store;
    private ScheduledExecutorService timer;

    SessionPurge(Store store) {
        this.store = store;
    }

    @PostConstruct
    void start() {
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "session-purge");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(this::runQuietly, FIRST_RUN_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** One pass; returns how many sessions were deleted. */
    int purgeOnce() {
        int removed = store.purgeExpiredSessions(System.currentTimeMillis());
        if (removed > 0) log.info("Deleted {} expired sessions.", removed);
        return removed;
    }

    private void runQuietly() {
        try {
            purgeOnce();
        } catch (RuntimeException e) {
            log.warn("Could not delete expired sessions: {}", e.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
    }
}
