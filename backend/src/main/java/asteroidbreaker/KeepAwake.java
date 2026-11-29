package asteroidbreaker;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Stops Render's free plan from putting the server to sleep (it does after 15 minutes without inbound traffic) by
 * requesting the server's own public /api/live every two minutes. Render sets RENDER_EXTERNAL_URL itself; without it
 * (a local run) nothing happens. KEEP_AWAKE=off turns it off. /api/live does not touch the database.
 *
 * <p>It cannot wake a server that is already asleep. Staying up all month uses about 744 of the 750 free instance
 * hours a Render workspace has, so a second free web service in the same workspace would run both out.
 */
@Component
class KeepAwake {
    static final long INTERVAL_SECONDS = 120;
    private static final Logger log = LoggerFactory.getLogger(KeepAwake.class);

    private final URI target;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private ScheduledExecutorService timer;

    KeepAwake(Environment env) {
        this.target = target(env.getProperty("RENDER_EXTERNAL_URL", ""), env.getProperty("KEEP_AWAKE", "on"));
    }

    /** The address to request, or null when there is nothing to keep awake or it is switched off. */
    static URI target(String externalUrl, String enabled) {
        String url = externalUrl.trim().replaceAll("/+$", "");
        if (url.isEmpty() || enabled.trim().equalsIgnoreCase("off")) return null;
        return URI.create(url + "/api/live");
    }

    @PostConstruct
    void start() {
        if (target == null) return;
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "keep-awake");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(this::ping, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
        log.info("Keeping the server awake: requesting {} every {} s.", target, INTERVAL_SECONDS);
    }

    /** One request; true when it was answered with 200. A failure is logged and the next run tries again. */
    boolean ping() {
        try {
            HttpRequest request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(10)).GET().build();
            int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status != 200) log.warn("Keep-awake request answered {}.", status);
            return status == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Keep-awake request failed: {}", e.getClass().getSimpleName());
        }
        return false;
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
    }
}
