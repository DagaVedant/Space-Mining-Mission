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
        long[] window = windows.get(key);
        return window != null && window[1] > clock.getAsLong() && window[0] >= limit;
    }

    /** Counts one event (such as a failed sign-in) for the key. */
    synchronized void record(String key) {
        long now = clock.getAsLong();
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

    /** Bounds the memory an attacker can use with made-up keys: expired windows go first, then everything. */
    private void makeRoom(long now) {
        windows.values().removeIf(window -> window[1] <= now);
        if (windows.size() >= MAX_KEYS) windows.clear();
    }
}
