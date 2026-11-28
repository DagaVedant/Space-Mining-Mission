package asteroidbreaker;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Request counts, error count and latency percentiles per interval, written to the log as one summary line. */
@Component
class Metrics {
    private static final Logger log = LoggerFactory.getLogger(Metrics.class);
    /** Latencies kept per interval; past this a random sample is kept, which is enough for a p99. */
    private static final int MAX_SAMPLES = 10_000;

    record Summary(long requests, long ok, long clientErrors, long serverErrors, long errors, double p99Millis, double maxMillis, int sockets) {}

    private final long intervalSeconds;
    private final Random random = new Random();
    private ScheduledExecutorService timer;
    private volatile IntSupplier sockets = () -> 0;

    // guarded by this
    private long requests;
    private long ok;
    private long clientErrors;
    private long serverErrors;
    private long errors;
    private long maxNanos;
    private long[] samples = new long[256];
    private int sampleCount;

    Metrics(Settings settings) {
        this.intervalSeconds = settings.summarySeconds();
    }

    void watchSockets(IntSupplier open) {
        this.sockets = open;
    }

    synchronized void request(int status, long nanos) {
        requests++;
        if (status >= 500) serverErrors++;
        else if (status >= 400) clientErrors++;
        else ok++;
        maxNanos = Math.max(maxNanos, nanos);
        if (sampleCount < MAX_SAMPLES) {
            if (sampleCount == samples.length) samples = Arrays.copyOf(samples, Math.min(MAX_SAMPLES, samples.length * 2));
            samples[sampleCount++] = nanos;
        } else {
            // reservoir sampling: every request of the interval is equally likely to be in the sample
            long slot = (long) (random.nextDouble() * requests);
            if (slot < MAX_SAMPLES) samples[(int) slot] = nanos;
        }
    }

    /** An unexpected failure, such as an unhandled exception or an unreachable database. */
    synchronized void error() {
        errors++;
    }

    /** The summary of everything since the last call, which starts a new interval. */
    synchronized Summary drain() {
        long[] sorted = Arrays.copyOf(samples, sampleCount);
        Arrays.sort(sorted);
        double p99 = sorted.length == 0 ? 0 : sorted[(sorted.length * 99 + 99) / 100 - 1] / 1e6;
        Summary summary = new Summary(requests, ok, clientErrors, serverErrors, errors, p99, maxNanos / 1e6, sockets.getAsInt());
        requests = 0;
        ok = 0;
        clientErrors = 0;
        serverErrors = 0;
        errors = 0;
        maxNanos = 0;
        sampleCount = 0;
        return summary;
    }

    static String format(Summary s, long seconds) {
        return String.format(Locale.ROOT, "summary window=%ds requests=%d ok=%d 4xx=%d 5xx=%d errors=%d p99_ms=%.1f max_ms=%.1f sockets=%d",
            seconds, s.requests(), s.ok(), s.clientErrors(), s.serverErrors(), s.errors(), s.p99Millis(), s.maxMillis(), s.sockets());
    }

    @PostConstruct
    void start() {
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "summary");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleAtFixedRate(() -> {
            try {
                log.info(format(drain(), intervalSeconds));
            } catch (RuntimeException e) {
                // a failed line must not cancel the later ones
                log.warn("Summary failed: {}", e.toString());
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
    }
}
