package asteroidbreaker;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** A fixed window per key, in memory. Used per client address and per account. */
final class RateLimiter {
    private static final int MAX_KEYS = 20_000;

    private final int limit;
    private final long windowMillis;
    private final LongSupplier clock;
    private final Map<String, long[]> windows = new HashMap<>();
    private long nextSweep;

    RateLimiter(int limit, long windowMillis) {
        this(limit, windowMillis, System::currentTimeMillis);
    }

    RateLimiter(int limit, long windowMillis, LongSupplier clock) {
        this.limit = limit;
        this.windowMillis = windowMillis;
        this.clock = clock;
    }

    /** Counts one attempt for the key; false once the key has used up its window. */
    synchronized boolean allow(String key) {
        if (blocked(key)) return false;
        record(key);
        return true;
    }

    /** True when the key has used up its window; counts nothing. */
    synchronized boolean blocked(String key) {
        long now = clock.getAsLong();
        sweep(now);
        long[] window = windows.get(key);
        return window != null && window[1] > now && window[0] >= limit;
    }

    /** Whole seconds until the key's window ends, at least 1: the value for a Retry-After header. */
    synchronized int retryAfterSeconds(String key) {
        long[] window = windows.get(key);
        long left = window == null ? 0 : window[1] - clock.getAsLong();
        return (int) Math.max(1, (left + 999) / 1000);
    }

    /** Counts one event (such as a failed sign-in) for the key. */
    synchronized void record(String key) {
        long now = clock.getAsLong();
        sweep(now);
        long[] window = windows.get(key);
        if (window == null || window[1] <= now) {
            if (windows.size() >= MAX_KEYS) makeRoom(now);
            windows.put(key, new long[] {1, now + windowMillis});
        } else {
            window[0]++;
        }
    }

    synchronized int size() {
        return windows.size();
    }

    synchronized void reset(String key) {
        windows.remove(key);
    }

    /**
     * Forgets every key whose window has ended. It runs from blocked and record (so only when a request reaches this
     * limiter, with no timer and no database query) and at most once per window length, so a key is gone by the first
     * sweep after its window ends: within two window lengths of its last use while requests keep arriving, otherwise
     * at the next request or when the server restarts.
     */
    private void sweep(long now) {
        if (now < nextSweep) return;
        nextSweep = now + windowMillis;
        windows.values().removeIf(window -> window[1] <= now);
    }

    /** Bounds the memory an attacker can use with made-up keys: expired windows go first, then everything. */
    private void makeRoom(long now) {
        windows.values().removeIf(window -> window[1] <= now);
        if (windows.size() >= MAX_KEYS) windows.clear();
    }
}
